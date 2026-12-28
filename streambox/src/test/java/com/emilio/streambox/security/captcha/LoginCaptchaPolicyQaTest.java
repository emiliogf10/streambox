package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.emilio.streambox.exception.AccountLockedException;
import com.emilio.streambox.security.ratelimit.LoginAttemptService;
import com.emilio.streambox.security.ratelimit.LoginAttemptService.LoginAttempt;
import com.emilio.streambox.security.ratelimit.RateLimitProperties;
import com.emilio.streambox.support.AdjustableClock;

/**
 * Revisión de QA de {@link LoginCaptchaPolicy}: casos que no cubre
 * {@link LoginCaptchaPolicyTest} (IP conocida frente a las señales por IP y
 * global, qué reinicia un login correcto y el tope de claves en memoria).
 *
 * <p>
 * Mismo montaje que {@link LoginCaptchaPolicyTest}: el
 * {@link LoginAttemptService} real y un reloj controlado. Umbrales: 2 fallos
 * de la cuenta, 3 de la IP y 5 globales, con el bloqueo a los 4.
 * </p>
 */
class LoginCaptchaPolicyQaTest {

    private static final int MAX_FAILURES = 4;
    private static final Duration WINDOW = Duration.ofMinutes(15);
    private static final String HOLDER = "titular@test.com";
    private static final String HOME_IP = "192.0.2.10";

    private final AdjustableClock clock = new AdjustableClock();

    /** Política y contadores con el tope de claves dado. */
    private record Fixture(LoginAttemptService attempts, LoginCaptchaPolicy policy) {

        void fail(String email, String ip) {
            LoginAttempt attempt = attempts.reserveAttempt(email, ip, null);
            policy.recordFailure(ip);
            try {
                attempts.recordFailure(attempt);
            } catch (AccountLockedException expectedOnTheLastOne) {
                // El fallo que agota los intentos lanza el 429: sigue contado.
            }
        }

        void succeed(String email, String ip) {
            attempts.recordSuccess(attempts.reserveAttempt(email, ip, null));
        }
    }

    private Fixture fixture(int maxKeys) {
        RateLimitProperties.Rule rule = new RateLimitProperties.Rule(100, Duration.ofMinutes(1));
        RateLimitProperties rateLimit = new RateLimitProperties(rule, rule, rule, rule, rule, rule, rule, rule, rule,
                new RateLimitProperties.Lockout(MAX_FAILURES, WINDOW, 5, Duration.ofDays(30)), maxKeys);
        LoginAttemptService attempts = new LoginAttemptService(rateLimit, clock);
        CaptchaProperties captcha = new CaptchaProperties(true, "1x00000000000000000000AA",
                "1x0000000000000000000000000000000AA", null, Duration.ofSeconds(3), Duration.ofSeconds(5),
                List.of(), new CaptchaProperties.Login(2, 3, 5, WINDOW));
        return new Fixture(attempts, new LoginCaptchaPolicy(captcha, rateLimit, attempts, clock));
    }

    // ------------------------------------------------------------------
    // IP conocida frente a las señales por IP y global (punto 2 del encargo)
    // ------------------------------------------------------------------

    /**
     * QA-CAP-1 / QA-CAP-8: una IP conocida (el titular ya entró desde ella)
     * <b>sin</b> cookie de dispositivo recibe el reto del «modo ataque» global
     * como cualquier otra: la decisión es la misma para el titular, para otro
     * email y para el titular desde una IP nueva. Solo la cookie de
     * dispositivo libra.
     *
     * <p>
     * Fallaba con la opción descartada (la IP conocida libraba de las señales
     * por IP y global): ahí el titular desde su IP no recibía el reto.
     * </p>
     */
    @Test
    void unaIpConocidaSinCookieRecibeElRetoDelModoAtaqueGlobalYLaCookieLibra() {
        Fixture f = fixture(1000);
        f.succeed(HOLDER, HOME_IP);
        assertThat(f.policy().isRequired(HOLDER, HOME_IP, null)).isFalse();

        // Credential stuffing contra otras cuentas, cada uno desde una IP distinta.
        for (int i = 0; i < 5; i++) {
            f.fail("victima" + i + "@test.com", "10.1." + i + ".1");
        }

        assertThat(f.policy().isRequired(HOLDER, HOME_IP, null))
                .as("IP conocida sin cookie: también recibe el reto").isTrue();
        assertThat(f.policy().isRequired(HOLDER, "192.0.2.99", null))
                .as("el titular desde una IP nueva, igual").isTrue();
        assertThat(f.policy().isRequired("otra@test.com", HOME_IP, null))
                .as("otro email desde la IP del titular, igual").isTrue();
        assertThat(f.policy().isRequired(HOLDER, HOME_IP, "dispositivo-validado"))
                .as("con cookie de dispositivo válida no se le pide").isFalse();
    }

    /**
     * QA-CAP-8: con la señal por IP activa (p. ej. alguien en el mismo CGNAT o
     * red de empresa que prueba otras cuentas), la cuenta conocida en esa IP
     * sin cookie, otro email y un email inexistente reciben la misma decisión:
     * si no, cada sonda (gratis, porque un {@code CAPTCHA_REQUIRED} no cuenta
     * como fallo) diría qué cuentas se usan desde esa red. La cookie de
     * dispositivo sigue librando, y con ella solo cuentan los fallos de su
     * propio contador.
     *
     * <p>
     * Fallaba con la opción descartada: la IP conocida quedaba libre de la
     * señal por IP.
     * </p>
     */
    @Test
    void unaIpConocidaSinCookieRecibeElRetoDeLaSenalPorIpComoCualquierEmail() {
        Fixture f = fixture(1000);
        f.succeed(HOLDER, HOME_IP);
        f.fail("otra1@test.com", HOME_IP);
        f.fail("otra2@test.com", HOME_IP);
        f.fail("otra3@test.com", HOME_IP);

        assertThat(f.policy().isRequired(HOLDER, HOME_IP, null))
                .as("IP conocida sin cookie: recibe el reto").isTrue();
        assertThat(f.policy().isRequired("otra4@test.com", HOME_IP, null))
                .as("otro email de esa IP, igual").isTrue();
        assertThat(f.policy().isRequired("inexistente@test.com", HOME_IP, null))
                .as("un email que no existe, igual").isTrue();

        String device = "dispositivo-validado";
        assertThat(f.policy().isRequired(HOLDER, HOME_IP, device))
                .as("con cookie de dispositivo válida no se le pide").isFalse();
        f.attempts().recordFailure(f.attempts().reserveAttempt(HOLDER, HOME_IP, device));
        f.attempts().recordFailure(f.attempts().reserveAttempt(HOLDER, HOME_IP, device));
        assertThat(f.policy().isRequired(HOLDER, HOME_IP, device))
                .as("sus propios fallos (contador email|dispositivo) sí le ponen el reto").isTrue();
    }

    // ------------------------------------------------------------------
    // Qué reinicia un login correcto (punto 4)
    // ------------------------------------------------------------------

    /**
     * Un login correcto borra la señal de la cuenta (su contador), pero NO las
     * señales por IP ni global. Es lo correcto: si las borrara, un atacante con
     * una cuenta propia podría «limpiar» su IP entrando con ella cada pocos
     * fallos y probar cuentas ajenas sin reto. Falla si alguien añade un
     * {@code reset} de esas señales en el login correcto.
     */
    @Test
    void unLoginCorrectoBorraLaSenalDeLaCuentaPeroNoLaDeLaIpNiLaGlobal() {
        Fixture f = fixture(1000);
        String attackerIp = "10.7.7.7";
        String attackerAccount = "propia@test.com";
        f.fail("ajena1@test.com", attackerIp);
        f.fail("ajena2@test.com", attackerIp);
        f.fail(attackerAccount, attackerIp);
        f.fail(attackerAccount, "10.7.7.8");
        assertThat(f.policy().isRequired(attackerAccount, "10.9.9.9", null))
                .as("la cuenta ya tiene 2 fallos").isTrue();

        f.succeed(attackerAccount, attackerIp);

        assertThat(f.policy().isRequired(attackerAccount, "10.9.9.9", null))
                .as("el acierto borra el contador de la cuenta").isFalse();
        assertThat(f.policy().isRequired("ajena3@test.com", attackerIp, null))
                .as("pero la IP sigue necesitando reto para otras cuentas").isTrue();
    }

    /**
     * Tras un login correcto, el modo ataque global sigue activo para los
     * demás (el acierto de uno no lo desactiva para todos).
     */
    @Test
    void unLoginCorrectoNoDesactivaElModoAtaqueGlobal() {
        Fixture f = fixture(1000);
        for (int i = 0; i < 5; i++) {
            f.fail("victima" + i + "@test.com", "10.2." + i + ".1");
        }
        f.succeed("alguien@test.com", "10.3.0.1");

        assertThat(f.policy().isRequired("otra@test.com", "10.3.0.2", null)).isTrue();
    }

    // ------------------------------------------------------------------
    // Tope de claves en memoria (punto 4)
    // ------------------------------------------------------------------

    /**
     * El contador por IP respeta {@code rate-limit.max-keys}: con el mapa
     * lleno, expulsa la IP con la actividad más antigua, aunque tenga la señal
     * activa. Protege que la memoria no crezca con IPs rotadas y deja escrito
     * el precio (conocido y documentado en {@code SlidingWindowCounter}): con
     * más IPs distintas que el tope en una ventana se olvida la señal de otra.
     * En la práctica, esos fallos ya activan la señal global mucho antes (100
     * frente a 100 000 claves).
     */
    @Test
    void elContadorPorIpRespetaElTopeDeClavesYExpulsaLaMasAntigua() {
        // Señales de la cuenta y global inalcanzables: solo se mira la de la IP (3 fallos).
        RateLimitProperties.Rule rule = new RateLimitProperties.Rule(100, Duration.ofMinutes(1));
        RateLimitProperties rateLimit = new RateLimitProperties(rule, rule, rule, rule, rule, rule, rule, rule, rule,
                new RateLimitProperties.Lockout(MAX_FAILURES, WINDOW, 5, Duration.ofDays(30)), 2);
        LoginAttemptService attempts = new LoginAttemptService(rateLimit, clock);
        CaptchaProperties captcha = new CaptchaProperties(true, "1x00000000000000000000AA",
                "1x0000000000000000000000000000000AA", null, Duration.ofSeconds(3), Duration.ofSeconds(5),
                List.of(), new CaptchaProperties.Login(100, 3, 1_000_000, WINDOW));
        Fixture f = new Fixture(attempts, new LoginCaptchaPolicy(captcha, rateLimit, attempts, clock));

        String noisy = "10.8.8.8";
        f.fail("h@test.com", noisy);
        f.fail("i@test.com", noisy);
        f.fail("j@test.com", noisy);
        assertThat(f.policy().isRequired("k@test.com", noisy, null)).isTrue();

        // Dos IPs nuevas con un fallo cada una: con tope 2, la ruidosa (la más antigua) se expulsa.
        f.fail("l@test.com", "10.9.0.1");
        f.fail("m@test.com", "10.9.0.2");

        assertThat(f.policy().isRequired("k@test.com", noisy, null))
                .as("la IP ruidosa se ha expulsado del mapa (tope 2)").isFalse();
    }
}
