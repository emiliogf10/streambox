package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;

/**
 * Revisión de QA de {@link TurnstileCaptchaVerifier} con el cliente HTTP real
 * (el del JDK, como en producción) contra un servidor local: nunca se llama a
 * Cloudflare.
 *
 * <p>
 * Cubre lo que {@link TurnstileCaptchaVerifierTest} no prueba con el cliente
 * real: que no se siguen redirecciones (la clave secreta no viaja a otra URL),
 * que una respuesta que tarda en llegar <b>a medias</b> (cabeceras rápidas,
 * cuerpo colgado) también se corta, los demás {@code error-codes} de
 * configuración que documenta Cloudflare y qué pasa con el token y la clave
 * secreta si el log de {@code org.springframework.web} está en {@code DEBUG}.
 * Los tests marcados con {@code QA-CAP-n (corregido)} fallaban con el código
 * anterior a la corrección de esa incidencia.
 * </p>
 */
@ExtendWith(OutputCaptureExtension.class)
class TurnstileCaptchaVerifierQaTest {

    private static final String SECRET = "1x0000000000000000000000000000000AA";
    private static final String TOKEN = "token-QA-XXXX.DUMMY.TOKEN.XXXX";
    private static final String IP = "203.0.113.9";

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    private URI start(String path, com.sun.net.httpserver.HttpHandler handler) throws IOException {
        if (server == null) {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.start();
        }
        server.createContext(path, handler);
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path);
    }

    private static TurnstileCaptchaVerifier realVerifier(URI url, Duration read) {
        CaptchaProperties properties = new CaptchaProperties(true, "1x00000000000000000000AA", SECRET, url,
                Duration.ofSeconds(1), read, List.of(), null);
        return new TurnstileCaptchaVerifier(properties, TurnstileCaptchaVerifier.restClientBuilder(properties));
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    // ------------------------------------------------------------------
    // Redirecciones
    // ------------------------------------------------------------------

    /**
     * Un 302 hacia otra URL (que contestaría «válido»): no se sigue, así que
     * la clave secreta nunca llega a ese otro destino, y el resultado no es
     * {@code VALID}.
     */
    @Test
    void unaRedireccionNoSeSigueYNoDaPorBuenoElToken() throws Exception {
        AtomicInteger otherHits = new AtomicInteger();
        URI other = start("/otro", exchange -> {
            otherHits.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            json(exchange, 200, "{\"success\":true}");
        });
        URI siteverify = start("/siteverify", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", other.toString());
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        CaptchaVerdict verdict = realVerifier(siteverify, Duration.ofSeconds(2)).verify(TOKEN, IP,
                CaptchaAction.LOGIN);

        assertThat(otherHits).hasValue(0);
        assertThat(verdict).isEqualTo(CaptchaVerdict.UNAVAILABLE);
    }

    /**
     * QA-CAP-5 (corregido): una respuesta 3xx que trae en el cuerpo un JSON de
     * éxito no es una verificación válida (como dice el Javadoc de
     * {@code restClientBuilder}): se exige un 2xx y cualquier otro estado es
     * {@code UNAVAILABLE}, con un WARN que solo lleva el estado. Con el código
     * anterior daba {@code VALID}, porque {@code RestClient} solo trata como
     * error los 4xx/5xx y lee el cuerpo de un 3xx.
     */
    @Test
    void unaRedireccionConCuerpoDeExitoNoSeDaPorValida(CapturedOutput output) throws Exception {
        URI siteverify = start("/siteverify", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", "https://otro.example/");
            json(exchange, 302, "{\"success\":true}");
        });
        int logStart = output.getOut().length();

        CaptchaVerdict verdict = realVerifier(siteverify, Duration.ofSeconds(2)).verify(TOKEN, IP,
                CaptchaAction.LOGIN);

        assertThat(verdict).isEqualTo(CaptchaVerdict.UNAVAILABLE);
        assertThat(output.getOut().substring(logStart))
                .contains("HTTP 302")
                .doesNotContain(SECRET)
                .doesNotContain(TOKEN);
    }

    // ------------------------------------------------------------------
    // Tiempo de lectura con el cuerpo a medias
    // ------------------------------------------------------------------

    /**
     * Cabeceras al momento y el cuerpo colgado (un byte y nada más): el tiempo
     * de lectura configurado debe cortar también esta espera. Si no, un
     * Cloudflare (o una red) a medias dejaría cada login con reto ocupando un
     * hilo de Tomcat sin límite.
     */
    @Test
    void unCuerpoQueNoTerminaDeLlegarTambienSeCorta() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        URI siteverify = start("/siteverify", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 100);
                OutputStream body = exchange.getResponseBody();
                body.write('{');
                body.flush();
                release.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });

        try {
            CaptchaVerdict verdict = assertTimeoutPreemptively(Duration.ofSeconds(8),
                    () -> realVerifier(siteverify, Duration.ofMillis(500)).verify(TOKEN, IP, CaptchaAction.LOGIN));
            assertThat(verdict).isEqualTo(CaptchaVerdict.UNAVAILABLE);
        } finally {
            release.countDown();
        }
    }

    // ------------------------------------------------------------------
    // error-codes de configuración que no están en la lista
    // ------------------------------------------------------------------

    /**
     * QA-CAP-4 (corregido): {@code invalid-widget-id} e
     * {@code invalid-parsed-secret} son, según la documentación de Cloudflare,
     * fallos de la clave secreta (del servidor), no del token del usuario:
     * {@code UNAVAILABLE} (503 {@code CAPTCHA_UNAVAILABLE}) y un WARN para el
     * administrador con el código, sin la clave ni el token. Con el código
     * anterior daban {@code INVALID} (400 {@code CAPTCHA_INVALID}: el usuario
     * repetía el reto en bucle y nadie recibía el WARN).
     */
    @ParameterizedTest
    @ValueSource(strings = { "invalid-widget-id", "invalid-parsed-secret" })
    void otrosErroresDeConfiguracionSonNoDisponibleYAvisanSinSecretos(String errorCode, CapturedOutput output)
            throws Exception {
        URI siteverify = start("/siteverify", exchange -> {
            exchange.getRequestBody().readAllBytes();
            json(exchange, 200, "{\"success\":false,\"error-codes\":[\"" + errorCode + "\"]}");
        });
        int logStart = output.getOut().length();

        assertThat(realVerifier(siteverify, Duration.ofSeconds(2)).verify(TOKEN, IP, CaptchaAction.LOGIN))
                .isEqualTo(CaptchaVerdict.UNAVAILABLE);
        assertThat(output.getOut().substring(logStart))
                .contains("WARN")
                .contains(errorCode)
                .doesNotContain(SECRET)
                .doesNotContain(TOKEN);
    }

    // ------------------------------------------------------------------
    // Log con DEBUG del cliente HTTP de Spring
    // ------------------------------------------------------------------

    /**
     * QA-CAP-2 (corregido). Con
     * {@code logging.level.org.springframework.web=DEBUG} (lo que alguien
     * activaría para depurar), {@code DefaultRestClient} escribía en DEBUG el
     * cuerpo que enviaba: {@code Writing [{secret=[...], response=[...],
     * remoteip=[...]}]}, es decir, la clave secreta, el token y la IP del
     * usuario. Ahora el formulario viaja como
     * {@code StreamingHttpOutputMessage.Body}, que no pasa por ningún
     * conversor ni se registra, y ninguno de los tres datos llega al log.
     *
     * <p>
     * El test no carga el contexto de Spring, así que no le afecta el refuerzo
     * de {@code application.properties} ({@code DefaultRestClient} a
     * {@code INFO}): prueba el arreglo del código por sí solo. Comprueba
     * también que el DEBUG de {@code DefaultRestClient} estaba de verdad
     * activo, para que no pase en vacío. Fallaba con el código anterior.
     * </p>
     */
    @Test
    void conElLogDeSpringWebEnDebugNoSalenLaClaveSecretaNiElToken(CapturedOutput output) throws Exception {
        URI siteverify = start("/siteverify", exchange -> {
            exchange.getRequestBody().readAllBytes();
            json(exchange, 200, "{\"success\":true}");
        });
        Logger springWeb = (Logger) LoggerFactory.getLogger("org.springframework.web");
        Logger restClient = (Logger) LoggerFactory.getLogger("org.springframework.web.client.DefaultRestClient");
        Level previous = springWeb.getLevel();
        Level previousRestClient = restClient.getLevel();
        springWeb.setLevel(Level.DEBUG);
        // Si un contexto de Spring de otro test dejó el logger concreto a INFO
        // (el refuerzo de application.properties), que herede el DEBUG.
        restClient.setLevel(null);
        try {
            assertThat(restClient.isDebugEnabled()).as("el DEBUG de DefaultRestClient está activo").isTrue();
            int logStart = output.getOut().length();
            assertThat(realVerifier(siteverify, Duration.ofSeconds(2)).verify(TOKEN, IP, CaptchaAction.LOGIN))
                    .isEqualTo(CaptchaVerdict.VALID);
            String log = output.getOut().substring(logStart) + output.getErr();
            assertThat(log)
                    .doesNotContain(SECRET)
                    .doesNotContain(TOKEN)
                    .doesNotContain(IP);
        } finally {
            springWeb.setLevel(previous);
            restClient.setLevel(previousRestClient);
        }
    }
}
