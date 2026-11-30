package com.emilio.streambox.security.captcha;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Configuración de la protección contra bots con Cloudflare Turnstile
 * ({@code streambox.captcha.*}).
 *
 * <p>
 * <b>Por qué hay CAPTCHA.</b> El registro y el login ya tienen límites por IP
 * y por cuenta, pero un bot que rota de IP (una red de equipos infectados, un
 * proxy residencial) los esquiva: puede crear cuentas en masa o probar pares
 * email/contraseña robados de otras webs (<i>credential stuffing</i>), un
 * intento por cuenta y por IP. Turnstile obliga a cada intento a traer un
 * token que solo da el navegador de una persona y que el backend comprueba con
 * Cloudflare ({@code siteverify}) antes de crear la cuenta o de mirar la
 * contraseña.
 * </p>
 *
 * <p>
 * <b>Valores por perfil</b> (ver los {@code application*.properties}):
 * desactivado en {@code dev}, {@code test} y {@code e2e}; activado en
 * {@code prod} salvo que se desactive a propósito con
 * {@code STREAMBOX_CAPTCHA_ENABLED=false} (lo hace {@code docker-compose.yml},
 * cuyo backend no tiene salida a Internet). Activado sin las dos claves, la
 * aplicación <b>no arranca</b>: es mejor un error claro al desplegar que un
 * registro sin protección o, peor, uno que rechaza a todo el mundo.
 * </p>
 *
 * <p>
 * Claves de prueba que publica Cloudflare (para desarrollo; nunca en
 * producción): clave de sitio {@code 1x00000000000000000000AA} (siempre pasa)
 * y claves secretas {@code 1x0000000000000000000000000000000AA} (siempre
 * pasa) y {@code 2x0000000000000000000000000000000AA} (siempre falla).
 * </p>
 *
 * @param enabled          si se exige el CAPTCHA (registro siempre; login
 *                         según {@link Login})
 * @param siteKey          clave de sitio (pública: la usa el widget del
 *                         navegador y sale en {@code GET /api/auth/captcha})
 * @param secretKey        clave secreta (solo para {@code siteverify}; nunca
 *                         sale de la aplicación ni se escribe en el log).
 *                         Variable de entorno {@code STREAMBOX_CAPTCHA_SECRET_KEY}
 * @param verifyUrl        URL de {@code siteverify}. Solo se cambia en los
 *                         tests (un servidor local); debe ser {@code https}
 *                         salvo en {@code localhost}/loopback, para que la
 *                         clave secreta nunca viaje en claro
 * @param connectTimeout   tiempo máximo para conectar con Cloudflare
 * @param readTimeout      tiempo máximo de espera de la respuesta. Cortos a
 *                         propósito (ver {@link #MAX_TIMEOUT}): cada
 *                         verificación ocupa un hilo de Tomcat, y con
 *                         Cloudflare colgado unos tiempos largos dejarían sin
 *                         hilos a toda la aplicación
 * @param allowedHostnames nombres de host que se aceptan en la respuesta de
 *                         {@code siteverify} (el dominio donde se resolvió el
 *                         reto). Vacío = no se comprueba; en producción conviene
 *                         fijarlo (p. ej. {@code streambox.example.com}) para
 *                         rechazar tokens obtenidos con la misma clave de
 *                         sitio en otro dominio. Ver {@link TurnstileCaptchaVerifier}
 * @param login            cuándo el login pasa a exigir el CAPTCHA
 */
@ConfigurationProperties(prefix = "streambox.captcha")
public record CaptchaProperties(
        @DefaultValue("false") boolean enabled,
        String siteKey,
        String secretKey,
        @DefaultValue(CaptchaProperties.DEFAULT_VERIFY_URL) URI verifyUrl,
        @DefaultValue("3s") Duration connectTimeout,
        @DefaultValue("5s") Duration readTimeout,
        List<String> allowedHostnames,
        @DefaultValue Login login) {

    /** Endpoint de verificación de Cloudflare Turnstile. */
    public static final String DEFAULT_VERIFY_URL = "https://challenges.cloudflare.com/turnstile/v0/siteverify";

    /**
     * Tope de los dos tiempos de espera. Con Cloudflare caído, cada intento de
     * login o registro espera como mucho {@code connect + read} antes de
     * responder 503; más de unos segundos por petición agotaría el pool de
     * hilos con muy poco tráfico.
     */
    public static final Duration MAX_TIMEOUT = Duration.ofSeconds(10);

    /**
     * Forma de una clave de sitio: la de Cloudflare son letras, números,
     * guiones y guiones bajos. Se comprueba porque sale al navegador en
     * {@code GET /api/auth/captcha}: un valor mal copiado (con espacios,
     * comillas o un salto de línea) daría un widget roto difícil de depurar.
     */
    private static final Pattern SITE_KEY_FORMAT = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    static final String MISSING_KEYS_MESSAGE =
            "streambox.captcha.enabled=true exige streambox.captcha.site-key y streambox.captcha.secret-key "
                    + "(variables de entorno STREAMBOX_CAPTCHA_SITE_KEY y STREAMBOX_CAPTCHA_SECRET_KEY, de "
                    + "Cloudflare Turnstile). Si de verdad no quieres CAPTCHA en este entorno, desactívalo de "
                    + "forma explícita con STREAMBOX_CAPTCHA_ENABLED=false";

    static final String INVALID_SITE_KEY_MESSAGE =
            "streambox.captcha.site-key (STREAMBOX_CAPTCHA_SITE_KEY) no tiene la forma de una clave de "
                    + "sitio de Turnstile (letras, números, '-' y '_'): revisa que no tenga espacios ni comillas";

    static final String INSECURE_VERIFY_URL_MESSAGE =
            "streambox.captcha.verify-url debe ser https (la petición lleva la clave secreta); solo se "
                    + "admite http con localhost o una IP de loopback (tests)";

    static final String INVALID_TIMEOUT_MESSAGE =
            "streambox.captcha.connect-timeout y streambox.captcha.read-timeout deben ser mayores que 0 y "
                    + "como mucho 10s";

    /**
     * Valida la configuración al arrancar (como {@code JwtProperties}): si
     * falla, la aplicación no arranca y el mensaje dice qué falta.
     */
    public CaptchaProperties {
        siteKey = blankToNull(siteKey);
        secretKey = blankToNull(secretKey);
        if (enabled && (siteKey == null || secretKey == null)) {
            throw new IllegalArgumentException(MISSING_KEYS_MESSAGE);
        }
        if (siteKey != null && !SITE_KEY_FORMAT.matcher(siteKey).matches()) {
            throw new IllegalArgumentException(INVALID_SITE_KEY_MESSAGE);
        }
        if (verifyUrl == null) {
            verifyUrl = URI.create(DEFAULT_VERIFY_URL);
        }
        if (!isSecureOrLoopback(verifyUrl)) {
            throw new IllegalArgumentException(INSECURE_VERIFY_URL_MESSAGE);
        }
        if (!isValidTimeout(connectTimeout) || !isValidTimeout(readTimeout)) {
            throw new IllegalArgumentException(INVALID_TIMEOUT_MESSAGE);
        }
        allowedHostnames = allowedHostnames == null ? List.of()
                : allowedHostnames.stream()
                        .filter(host -> host != null && !host.isBlank())
                        .map(host -> host.trim().toLowerCase(Locale.ROOT))
                        .distinct()
                        .toList();
        if (login == null) {
            login = new Login(Login.DEFAULT_ACCOUNT_FAILURES, Login.DEFAULT_IP_FAILURES,
                    Login.DEFAULT_GLOBAL_FAILURES, Login.DEFAULT_WINDOW);
        }
    }

    /**
     * Sin la clave secreta: un {@code toString()} que acabe en un log (p. ej.
     * un error de arranque de Spring) no debe filtrarla.
     */
    @Override
    public String toString() {
        return "CaptchaProperties[enabled=" + enabled + ", siteKey=" + siteKey
                + ", secretKey=" + (secretKey == null ? "null" : "******")
                + ", verifyUrl=" + verifyUrl + ", connectTimeout=" + connectTimeout
                + ", readTimeout=" + readTimeout + ", allowedHostnames=" + allowedHostnames
                + ", login=" + login + "]";
    }

    /**
     * Las variables vacías ({@code STREAMBOX_CAPTCHA_SITE_KEY=}) y los
     * marcadores sin resolver ({@code ${...}}) cuentan como ausentes.
     */
    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() || trimmed.startsWith("${") ? null : trimmed;
    }

    private static boolean isValidTimeout(Duration timeout) {
        return timeout != null && !timeout.isNegative() && !timeout.isZero()
                && timeout.compareTo(MAX_TIMEOUT) <= 0;
    }

    private static boolean isSecureOrLoopback(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) {
            return false;
        }
        if (scheme.equals("https")) {
            return true;
        }
        return scheme.equals("http")
                && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]"));
    }

    /**
     * Cuándo el login exige el CAPTCHA (ver {@link LoginCaptchaPolicy}).
     *
     * <p>
     * El login no lo pide siempre: la mayoría de la gente acierta a la primera
     * y no debe ver un reto. Se pide cuando hay señales de ataque, cada una con
     * su umbral de fallos dentro de {@code window}:
     * </p>
     *
     * @param accountFailures fallos en el contador de intentos que le toca a ese
     *                        login (el de la cuenta, el de una IP conocida o el
     *                        de una cookie de dispositivo; ver
     *                        {@code LoginAttemptService}) a partir de los que se
     *                        exige: con el valor por defecto (3) y el bloqueo a
     *                        los 5, el 4.º y el 5.º intento llevan CAPTCHA
     * @param ipFailures      logins fallidos desde la misma IP (agrupada como en
     *                        el resto de límites, IPv6 por /64), con cualquier
     *                        email, a partir de los que esa IP lo necesita: es la
     *                        señal contra quien prueba muchas cuentas desde un
     *                        mismo sitio
     * @param globalFailures  logins fallidos en toda la aplicación a partir de
     *                        los que se exige a todos («modo ataque»): es la
     *                        única señal contra el <i>credential stuffing</i>
     *                        con IPs rotadas, que no repite cuenta ni IP
     * @param window          ventana en la que se cuentan los fallos de las
     *                        señales por IP y global (la del contador de la
     *                        cuenta es la del bloqueo)
     */
    public record Login(
            @DefaultValue("3") int accountFailures,
            @DefaultValue("10") int ipFailures,
            @DefaultValue("100") int globalFailures,
            @DefaultValue("15m") Duration window) {

        /* Los mismos valores que los @DefaultValue de arriba (las anotaciones
         * necesitan literales); se usan si falta todo el bloque login. */
        static final int DEFAULT_ACCOUNT_FAILURES = 3;

        static final int DEFAULT_IP_FAILURES = 10;

        static final int DEFAULT_GLOBAL_FAILURES = 100;

        static final Duration DEFAULT_WINDOW = Duration.ofMinutes(15);

        static final String INVALID_LOGIN_MESSAGE =
                "streambox.captcha.login.account-failures, ip-failures y global-failures deben ser mayores "
                        + "que 0, y streambox.captcha.login.window mayor que 0";

        /** Valida los umbrales al arrancar. */
        public Login {
            if (accountFailures <= 0 || ipFailures <= 0 || globalFailures <= 0
                    || window == null || window.isZero() || window.isNegative()) {
                throw new IllegalArgumentException(INVALID_LOGIN_MESSAGE);
            }
        }
    }
}
