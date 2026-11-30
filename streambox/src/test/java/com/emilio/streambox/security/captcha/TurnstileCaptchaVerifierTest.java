package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;

import com.sun.net.httpserver.HttpServer;

/**
 * Pruebas unitarias de {@link TurnstileCaptchaVerifier}.
 *
 * <p>
 * Nunca se llama a Cloudflare: las respuestas de {@code siteverify} las da
 * {@link MockRestServiceServer} y, para comprobar que los tiempos de espera
 * configurados cortan de verdad la conexión, un servidor HTTP local que tarda
 * en contestar. Cubre el contrato del verificador: qué se envía (clave secreta,
 * token e IP), cuándo es válido, que cualquier fallo de Cloudflare es
 * {@link CaptchaVerdict#UNAVAILABLE} (falla cerrado) y que el log nunca lleva
 * el token ni la clave secreta.
 * </p>
 */
@ExtendWith(OutputCaptureExtension.class)
class TurnstileCaptchaVerifierTest {

    private static final String SECRET = "1x0000000000000000000000000000000AA";
    private static final String TOKEN = "token-del-widget-XXXX.DUMMY.TOKEN.XXXX";
    private static final String IP = "203.0.113.7";
    private static final String URL = CaptchaProperties.DEFAULT_VERIFY_URL;

    private static CaptchaProperties properties(List<String> allowedHostnames) {
        return new CaptchaProperties(true, "1x00000000000000000000AA", SECRET, null,
                Duration.ofSeconds(3), Duration.ofSeconds(5), allowedHostnames, null);
    }

    /** Verificador con un servidor simulado enlazado a su cliente. */
    private record Fixture(TurnstileCaptchaVerifier verifier, MockRestServiceServer server) {
    }

    private static Fixture fixture(List<String> allowedHostnames) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        return new Fixture(new TurnstileCaptchaVerifier(properties(allowedHostnames), builder), server);
    }

    private static Fixture fixture() {
        return fixture(List.of());
    }

    // ------------------------------------------------------------------
    // Qué se envía y respuestas válidas
    // ------------------------------------------------------------------

    @Test
    void enviaLaClaveSecretaElTokenYLaIpComoFormularioYAceptaUnExito() {
        Fixture f = fixture();
        MultiValueMap<String, String> expected = new LinkedMultiValueMap<>();
        expected.add("secret", SECRET);
        expected.add("response", TOKEN);
        expected.add("remoteip", IP);
        f.server().expect(requestTo(URL))
                .andExpect(method(HttpMethod.POST))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(content().formData(expected))
                .andRespond(withSuccess(("{\"success\":true,\"error-codes\":[],"
                        + "\"challenge_ts\":\"2026-11-28T10:00:00.000Z\",\"hostname\":\"streambox.test\","
                        + "\"action\":\"login\",\"cdata\":\"\",\"metadata\":{\"interactive\":false}}"),
                        MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.VALID);
        f.server().verify();
    }

    @Test
    void sinIpNoSeEnviaRemoteip() {
        Fixture f = fixture();
        MultiValueMap<String, String> expected = new LinkedMultiValueMap<>();
        expected.add("secret", SECRET);
        expected.add("response", TOKEN);
        f.server().expect(requestTo(URL))
                .andExpect(content().formData(expected))
                .andRespond(withSuccess("{\"success\":true}", MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, null, CaptchaAction.REGISTER)).isEqualTo(CaptchaVerdict.VALID);
        f.server().verify();
    }

    /** Las claves de prueba de Cloudflare no devuelven action: se acepta. */
    @Test
    void unExitoSinActionSeAcepta() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":true,\"hostname\":\"example.com\",\"action\":\"\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.REGISTER)).isEqualTo(CaptchaVerdict.VALID);
    }

    // ------------------------------------------------------------------
    // Tokens rechazados (INVALID)
    // ------------------------------------------------------------------

    @Test
    void successFalseEsInvalido() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":false,\"error-codes\":[\"invalid-input-response\"]}",
                        MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.INVALID);
    }

    /** Caducado o ya usado: Turnstile es de un solo uso y dura 300 s. */
    @Test
    void unTokenCaducadoOYaUsadoEsInvalido() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":false,\"error-codes\":[\"timeout-or-duplicate\"]}",
                        MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.INVALID);
    }

    @Test
    void unTokenDeOtroFormularioEsInvalido() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":true,\"action\":\"register\"}", MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.INVALID);
    }

    @Test
    void conDominiosConfiguradosUnTokenDeOtroDominioEsInvalido() {
        Fixture f = fixture(List.of("StreamBox.Example.com"));
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":true,\"hostname\":\"evil.example\"}",
                        MediaType.APPLICATION_JSON));
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":true}", MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.INVALID);
        // Sin hostname en la respuesta tampoco vale: no se puede comprobar.
        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.INVALID);
        f.server().verify();
    }

    @Test
    void conDominiosConfiguradosSeAceptaElPropioSinDistinguirMayusculas() {
        Fixture f = fixture(List.of("streambox.example.com"));
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":true,\"hostname\":\"StreamBox.Example.COM\"}",
                        MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.VALID);
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "   " })
    void unTokenVacioEsInvalidoSinLlamarACloudflare(String token) {
        Fixture f = fixture();

        assertThat(f.verifier().verify(token, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.INVALID);
        assertThat(f.verifier().verify(null, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.INVALID);
        // Sin ninguna expectativa: cualquier petición haría fallar verify().
        f.server().verify();
    }

    @Test
    void unTokenDeMasDe2048CaracteresEsInvalidoSinLlamarACloudflare() {
        Fixture f = fixture();
        String tooLong = "a".repeat(TurnstileCaptchaVerifier.MAX_TOKEN_LENGTH + 1);

        assertThat(f.verifier().verify(tooLong, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.INVALID);
        f.server().verify();
    }

    @Test
    void unTokenDeExactamente2048CaracteresSeEnvia() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":true}", MediaType.APPLICATION_JSON));

        String longest = "a".repeat(TurnstileCaptchaVerifier.MAX_TOKEN_LENGTH);
        assertThat(f.verifier().verify(longest, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.VALID);
        f.server().verify();
    }

    // ------------------------------------------------------------------
    // Cloudflare no disponible (UNAVAILABLE): falla cerrado
    // ------------------------------------------------------------------

    @Test
    void unErrorDelServidorDeCloudflareEsNoDisponible() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL)).andRespond(withServerError());

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.UNAVAILABLE);
    }

    @Test
    void unEstado4xxDeCloudflareEsNoDisponible() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.UNAVAILABLE);
    }

    @Test
    void unTiempoDeEsperaAgotadoEsNoDisponible() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL)).andRespond(withException(new SocketTimeoutException("Read timed out")));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.UNAVAILABLE);
    }

    @Test
    void unaRespuestaIlegibleEsNoDisponible() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("<html>mantenimiento</html>", MediaType.TEXT_HTML));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.UNAVAILABLE);
    }

    @Test
    void unJsonRotoEsNoDisponible() {
        Fixture f = fixture();
        f.server().expect(requestTo(URL)).andRespond(withSuccess("{\"success\":", MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.UNAVAILABLE);
    }

    /** Clave secreta mal configurada: no es culpa del usuario, no se le pide otro reto. */
    @ParameterizedTest
    @ValueSource(strings = { "invalid-input-secret", "missing-input-secret", "internal-error", "bad-request" })
    void unErrorDeConfiguracionOInternoDeCloudflareEsNoDisponible(String errorCode) {
        Fixture f = fixture();
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":false,\"error-codes\":[\"" + errorCode + "\"]}",
                        MediaType.APPLICATION_JSON));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.UNAVAILABLE);
    }

    // ------------------------------------------------------------------
    // Sin secretos en el log
    // ------------------------------------------------------------------

    @Test
    void elAvisoDeNoDisponibleNoLlevaElTokenNiLaClaveSecreta(CapturedOutput output) {
        Fixture f = fixture();
        // El mensaje de la excepción lleva el token: no debe llegar al log.
        f.server().expect(requestTo(URL)).andRespond(withException(new IOException("fallo con " + TOKEN
                + " y " + SECRET)));

        assertThat(f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN)).isEqualTo(CaptchaVerdict.UNAVAILABLE);
        assertThat(output.getOut() + output.getErr())
                .contains("No se ha podido verificar el CAPTCHA")
                .doesNotContain(TOKEN)
                .doesNotContain(SECRET)
                .doesNotContain("fallo con");
    }

    @Test
    void elAvisoDeClaveSecretaIncorrectaNoLlevaLaClave(CapturedOutput output) {
        Fixture f = fixture();
        f.server().expect(requestTo(URL))
                .andRespond(withSuccess("{\"success\":false,\"error-codes\":[\"invalid-input-secret\"]}",
                        MediaType.APPLICATION_JSON));

        f.verifier().verify(TOKEN, IP, CaptchaAction.LOGIN);
        assertThat(output.getOut() + output.getErr())
                .contains("invalid-input-secret")
                .doesNotContain(TOKEN)
                .doesNotContain(SECRET);
    }

    // ------------------------------------------------------------------
    // Tiempos de espera reales (servidor HTTP local, sin Cloudflare)
    // ------------------------------------------------------------------

    /**
     * Un servidor que acepta la conexión y no contesta: el tiempo de lectura
     * configurado corta la espera (si no, cada login colgaría un hilo de
     * Tomcat mientras Cloudflare no responda).
     */
    @Test
    void elTiempoDeLecturaConfiguradoCortaLaEsperaDeVerdad() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/siteverify", exchange -> {
            try {
                release.await(10, TimeUnit.SECONDS);
                byte[] body = "{\"success\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/siteverify");
            CaptchaProperties slow = new CaptchaProperties(true, "1x00000000000000000000AA", SECRET, url,
                    Duration.ofSeconds(1), Duration.ofMillis(300), List.of(), null);
            TurnstileCaptchaVerifier verifier = new TurnstileCaptchaVerifier(
                    slow, TurnstileCaptchaVerifier.restClientBuilder(slow));

            long start = System.nanoTime();
            CaptchaVerdict verdict = verifier.verify(TOKEN, IP, CaptchaAction.LOGIN);
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

            assertThat(verdict).isEqualTo(CaptchaVerdict.UNAVAILABLE);
            assertThat(elapsedMillis).isLessThan(5_000);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    /** Con un servidor local que sí responde, el cliente real (JDK) funciona de punta a punta. */
    @Test
    void conElClienteRealUnaRespuestaCorrectaEsValida() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        StringBuilder received = new StringBuilder();
        server.createContext("/siteverify", exchange -> {
            received.append(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] body = "{\"success\":true,\"action\":\"register\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/siteverify");
            CaptchaProperties local = new CaptchaProperties(true, "1x00000000000000000000AA", SECRET, url,
                    Duration.ofSeconds(1), Duration.ofSeconds(2), List.of(), null);
            TurnstileCaptchaVerifier verifier = new TurnstileCaptchaVerifier(
                    local, TurnstileCaptchaVerifier.restClientBuilder(local));

            assertThat(verifier.verify(TOKEN, IP, CaptchaAction.REGISTER)).isEqualTo(CaptchaVerdict.VALID);
            assertThat(received.toString())
                    .contains("secret=" + SECRET)
                    .contains("remoteip=" + IP)
                    .contains("response=");
        } finally {
            server.stop(0);
        }
    }
}
