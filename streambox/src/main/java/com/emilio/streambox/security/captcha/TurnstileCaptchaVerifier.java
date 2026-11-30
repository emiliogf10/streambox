package com.emilio.streambox.security.captcha;

import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.StreamingHttpOutputMessage;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Verificador de Cloudflare Turnstile: comprueba cada token con
 * {@code POST https://challenges.cloudflare.com/turnstile/v0/siteverify}.
 *
 * <h2>Qué se envía</h2>
 * <p>
 * Un formulario ({@code application/x-www-form-urlencoded}) con {@code secret}
 * (la clave secreta), {@code response} (el token del navegador) y
 * {@code remoteip} (la IP de {@code getRemoteAddr()}, la misma que usan los
 * límites por IP; nunca {@code X-Forwarded-For} leída a mano). Cloudflare usa
 * la IP como señal extra; si es {@code null} no se envía.
 * </p>
 *
 * <h2>Qué se comprueba</h2>
 * <ul>
 * <li><b>Antes de llamar:</b> token vacío o de más de {@value #MAX_TOKEN_LENGTH}
 * caracteres (el máximo que documenta Cloudflare) = {@link CaptchaVerdict#INVALID}
 * sin gastar una petición a Cloudflare.</li>
 * <li>{@code success} debe ser {@code true}.</li>
 * <li><b>{@code hostname}</b>, si se configuró {@code allowed-hostnames}: debe
 * ser uno de ellos. Cloudflare ya restringe en su panel los dominios donde se
 * puede pintar el widget, pero su documentación recomienda comprobarlo también
 * en el servidor (por si la lista del panel se amplía por error).</li>
 * <li><b>{@code action}</b>: si la respuesta trae uno, debe ser el del
 * formulario ({@code login} o {@code register}). Si no trae ninguno, se
 * acepta: es lo que devuelven las claves de prueba de Cloudflare y, como el
 * widget solo se puede pintar en los dominios de la clave, un token sin
 * {@code action} solo puede salir de un widget nuestro mal configurado. Es
 * defensa en profundidad (que un token del registro no sirva en el login), no
 * la protección principal.</li>
 * <li>No se repite la comprobación de caducidad (300 s) ni de un solo uso:
 * las hace Cloudflare ({@code timeout-or-duplicate}).</li>
 * </ul>
 *
 * <h2>Fallos: siempre cerrado</h2>
 * <p>
 * Tiempo de espera agotado, error de red, cualquier estado que no sea 2xx
 * (4xx, 5xx y también 3xx aunque traiga un cuerpo de éxito: se comprueba con
 * {@code onStatus}, porque {@code RestClient} solo trata como error los 4xx y
 * 5xx), respuesta ilegible o un {@code error-codes} que indica un fallo de
 * nuestra configuración o de Cloudflare ({@code missing-input-secret},
 * {@code invalid-input-secret}, {@code invalid-parsed-secret},
 * {@code invalid-widget-id}, {@code bad-request}, {@code internal-error}) =
 * {@link CaptchaVerdict#UNAVAILABLE}: la petición se rechaza (503) sin crear
 * la cuenta ni mirar la contraseña. Fallar abierto convertiría una caída de
 * Cloudflare (o un ataque que la provoque, p. ej. saturando la salida del
 * servidor) en una ventana sin protección. Se registra un WARN con el motivo,
 * nunca con el token, la clave secreta ni el mensaje de la excepción (que
 * podría incluir datos de la petición).
 * </p>
 *
 * <p>
 * No se reintenta: un reintento alargaría la espera de un hilo de Tomcat y el
 * usuario puede volver a enviar el formulario.
 * </p>
 *
 * <h2>Sin secretos en el log</h2>
 * <p>
 * Con {@code logging.level.org.springframework.web=DEBUG} (lo que alguien
 * activaría para depurar), {@code DefaultRestClient} escribe el
 * {@code toString()} de todo cuerpo que pasa por un conversor
 * ({@code Writing [...]}): un mapa o un {@code String} con el formulario
 * llevaría al log la clave secreta, el token y la IP del usuario. Por eso el
 * formulario se codifica a bytes aquí y se envía como
 * {@link StreamingHttpOutputMessage.Body}, que no pasa por ningún conversor y
 * cuyo {@code toString()} (el de una lambda) no lleva datos. Como refuerzo,
 * {@code application.properties} fija el log de {@code DefaultRestClient} a
 * {@code INFO}, aunque alguien suba a {@code DEBUG} el de
 * {@code org.springframework.web}.
 * </p>
 */
public final class TurnstileCaptchaVerifier implements CaptchaVerifier {

    /** Longitud máxima de un token según la documentación de Cloudflare. */
    public static final int MAX_TOKEN_LENGTH = 2048;

    private static final Logger LOGGER = LoggerFactory.getLogger(TurnstileCaptchaVerifier.class);

    /**
     * Códigos de {@code error-codes} que no son culpa del token sino de la
     * petición del servidor o de Cloudflare: no tiene sentido pedir al usuario
     * otro reto, hay que avisar al administrador (WARN) y responder 503.
     */
    private static final Set<String> SERVER_SIDE_ERRORS = Set.of(
            "missing-input-secret", "invalid-input-secret", "invalid-parsed-secret", "invalid-widget-id",
            "bad-request", "internal-error");

    private final RestClient restClient;

    private final CaptchaProperties properties;

    /**
     * @param properties configuración (clave secreta, URL y dominios admitidos)
     * @param builder    constructor del cliente HTTP, ya con los tiempos de
     *                   espera ({@link #restClientBuilder(CaptchaProperties)});
     *                   los tests le enlazan un {@code MockRestServiceServer}
     */
    public TurnstileCaptchaVerifier(CaptchaProperties properties, RestClient.Builder builder) {
        this.properties = properties;
        this.restClient = builder.build();
    }

    /**
     * Cliente HTTP con los tiempos de espera de la configuración y sin seguir
     * redirecciones (una respuesta 3xx no es una verificación válida y
     * seguirla podría llevar la clave secreta a otra URL).
     *
     * <p>
     * Se usa el {@link HttpClient} del JDK: no hace falta ninguna dependencia
     * nueva y admite tiempo de espera de conexión y de lectura.
     * </p>
     *
     * @param properties configuración con los tiempos de espera
     * @return constructor listo para {@link #TurnstileCaptchaVerifier(CaptchaProperties, RestClient.Builder)}
     */
    public static RestClient.Builder restClientBuilder(CaptchaProperties properties) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(properties.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(properties.readTimeout());
        return RestClient.builder().requestFactory(requestFactory);
    }

    @Override
    public CaptchaVerdict verify(String token, String remoteIp, CaptchaAction action) {
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH) {
            return CaptchaVerdict.INVALID;
        }

        byte[] form = encodeForm(token, remoteIp);

        SiteverifyResponse response;
        try {
            response = restClient.post()
                    .uri(properties.verifyUrl())
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .contentLength(form.length)
                    .accept(MediaType.APPLICATION_JSON)
                    // Cuerpo como StreamingHttpOutputMessage.Body (y no como mapa
                    // ni String): RestClient registra en DEBUG el toString() del
                    // cuerpo que pasa por un conversor, y el de una lambda no
                    // lleva datos. Ver «Sin secretos en el log» en la clase.
                    .body((StreamingHttpOutputMessage.Body) out -> out.write(form))
                    .retrieve()
                    // Cualquier estado que no sea 2xx (también un 3xx, que
                    // RestClient no trata como error y cuyo cuerpo leería).
                    .onStatus(status -> !status.is2xxSuccessful(), (request, res) -> {
                        throw new UnexpectedStatusException(res.getStatusCode().value());
                    })
                    .body(SiteverifyResponse.class);
        } catch (UnexpectedStatusException e) {
            return unavailable("HTTP " + e.status);
        } catch (RestClientResponseException e) {
            // Los 4xx/5xx ya los recoge onStatus; queda como red por si otro
            // manejador de estados del cliente lanzara la excepción estándar.
            // Solo el estado, nunca el cuerpo ni el mensaje.
            return unavailable("HTTP " + e.getStatusCode().value());
        } catch (RestClientException e) {
            // Tiempo de espera, red o cuerpo ilegible. Solo el tipo de la
            // excepción y de su causa: el mensaje puede llevar datos de la petición.
            return unavailable(describe(e));
        }

        if (response == null) {
            return unavailable("respuesta vacía");
        }
        return judge(response, action);
    }

    /** Decide a partir de una respuesta de {@code siteverify} bien formada. */
    private CaptchaVerdict judge(SiteverifyResponse response, CaptchaAction action) {
        List<String> errorCodes = response.errorCodes() == null ? List.of() : response.errorCodes();
        if (!response.success()) {
            if (errorCodes.stream().anyMatch(SERVER_SIDE_ERRORS::contains)) {
                // Clave secreta mal configurada o Cloudflare con problemas: los
                // códigos son de una lista fija de Cloudflare, sin datos del usuario.
                return unavailable("error-codes=" + errorCodes);
            }
            LOGGER.debug("Token de Turnstile rechazado por Cloudflare: error-codes={}", errorCodes);
            return CaptchaVerdict.INVALID;
        }
        if (!properties.allowedHostnames().isEmpty()) {
            String hostname = response.hostname() == null ? "" : response.hostname().toLowerCase(Locale.ROOT);
            if (!properties.allowedHostnames().contains(hostname)) {
                LOGGER.warn("Token de Turnstile válido pero resuelto en un dominio no admitido; se rechaza. "
                        + "Revisa streambox.captcha.allowed-hostnames si es tu propio dominio");
                return CaptchaVerdict.INVALID;
            }
        }
        String responseAction = response.action();
        if (responseAction != null && !responseAction.isBlank() && !responseAction.equals(action.value())) {
            LOGGER.debug("Token de Turnstile resuelto para otro formulario; se rechaza");
            return CaptchaVerdict.INVALID;
        }
        return CaptchaVerdict.VALID;
    }

    private static CaptchaVerdict unavailable(String reason) {
        LOGGER.warn("No se ha podido verificar el CAPTCHA con Cloudflare Turnstile ({}); se rechaza la "
                + "petición (fallo cerrado)", reason);
        return CaptchaVerdict.UNAVAILABLE;
    }

    /**
     * Codifica el formulario de {@code siteverify}
     * ({@code application/x-www-form-urlencoded} en UTF-8, como lo haría
     * {@code FormHttpMessageConverter}).
     *
     * <p>
     * Se devuelven bytes y no un {@code String} ni un mapa a propósito: el
     * resultado solo viaja dentro de la lambda del cuerpo, cuyo
     * {@code toString()} no lo incluye, así que ningún log de Spring puede
     * escribirlo.
     * </p>
     */
    private byte[] encodeForm(String token, String remoteIp) {
        StringBuilder form = new StringBuilder()
                .append("secret=").append(URLEncoder.encode(properties.secretKey(), StandardCharsets.UTF_8))
                .append("&response=").append(URLEncoder.encode(token, StandardCharsets.UTF_8));
        if (remoteIp != null && !remoteIp.isBlank()) {
            form.append("&remoteip=").append(URLEncoder.encode(remoteIp, StandardCharsets.UTF_8));
        }
        return form.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Respuesta de {@code siteverify} con un estado que no es 2xx. Solo guarda
     * el código (sin cuerpo ni cabeceras) y no rellena la traza: no es un
     * error de programación, sino un motivo para responder 503.
     */
    private static final class UnexpectedStatusException extends RestClientException {

        private static final long serialVersionUID = 1L;

        private final int status;

        UnexpectedStatusException(int status) {
            super("Estado HTTP inesperado de siteverify: " + status);
            this.status = status;
        }

        @Override
        public synchronized Throwable fillInStackTrace() {
            return this;
        }
    }

    /** Tipo de la excepción y de su causa raíz, sin mensajes. */
    private static String describe(Throwable exception) {
        Throwable root = exception;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root == exception
                ? exception.getClass().getSimpleName()
                : exception.getClass().getSimpleName() + " causada por " + root.getClass().getSimpleName();
    }

    /**
     * Respuesta de {@code siteverify} (solo los campos que se usan; el resto,
     * como {@code challenge_ts}, {@code cdata} o {@code metadata}, se ignora).
     *
     * @param success    si el token es válido
     * @param errorCodes motivos del rechazo
     * @param hostname   dominio donde se resolvió el reto
     * @param action     {@code action} del widget
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record SiteverifyResponse(
            boolean success,
            @JsonProperty("error-codes") List<String> errorCodes,
            String hostname,
            String action) {
    }
}
