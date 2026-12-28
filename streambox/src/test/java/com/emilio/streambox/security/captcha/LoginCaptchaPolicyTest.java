package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.emilio.streambox.exception.AccountLockedException;
import com.emilio.streambox.security.ratelimit.LoginAttemptService;
import com.emilio.streambox.security.ratelimit.LoginAttemptService.LoginAttempt;
import com.emilio.streambox.security.ratelimit.RateLimitProperties;
import com.emilio.streambox.support.AdjustableClock;

/**
 * Pruebas unitarias de {@link LoginCaptchaPolicy} con el
 * {@link LoginAttemptService} real (los mismos contadores que el bloqueo) y un
 * reloj controlado.
 *
 * <p>
 * Umbrales de la prueba: 2 fallos de la cuenta, 3 de la IP y 5 globales, con
 * el bloqueo a los 4 fallos.
 * </p>
 */
class LoginCaptchaPolicyTest {

    private static final int MAX_FAILURES = 4;
    private static final Duration WINDOW = Duration.ofMinutes(15);
    private static final String DEVICE = "dispositivo-validado";

    private AdjustableClock clock;
    private LoginAttemptService attempts;
    private LoginCaptchaPolicy policy;

    @BeforeEach
    void setUp() {
        clock = new AdjustableClock();
        RateLimitProperties.Rule rule = new RateLimitProperties.Rule(100, Duration.ofMinutes(1));
        RateLimitProperties rateLimit = new RateLimitProperties(rule, rule, rule, rule, rule, rule, rule, rule, rule,
                new RateLimitProperties.Lockout(MAX_FAILURES, WINDOW, 5, Duration.ofDays(30)), 1000);
        attempts = new LoginAttemptService(rateLimit, clock);
        policy = new LoginCaptchaPolicy(enabled(2, 3, 5), rateLimit, attempts, clock);
    }

    private static CaptchaProperties enabled(int account, int ip, int global) {
        return new CaptchaProperties(true, "1x00000000000000000000AA", "1x0000000000000000000000000000000AA",
                null, Duration.ofSeconds(3), Duration.ofSeconds(5), List.of(),
                new CaptchaProperties.Login(account, ip, global, WINDOW));
    }

    /** Un login fallido completo, como lo hace AuthenticationService. */
    private void fail(String email, String ip, String deviceId) {
        LoginAttempt attempt = attempts.reserveAttempt(email, ip, deviceId);
        policy.recordFailure(ip);
        try {
            attempts.recordFailure(attempt);
        } catch (AccountLockedException expectedOnTheLastOne) {
            // El fallo que agota los intentos lanza el 429: sigue contado.
        }
    }

    private void succeed(String email, String ip) {
        attempts.recordSuccess(attempts.reserveAttempt(email, ip, null));
    }

    // ------------------------------------------------------------------
    // Señal de la cuenta
    // ------------------------------------------------------------------

    @Test
    void porDebajoDelUmbralDeLaCuentaNoSePide() {
        assertThat(policy.isRequired("ana@test.com", "10.0.0.1", null)).isFalse();
        fail("ana@test.com", "10.0.0.1", null);
        assertThat(policy.isRequired("ana@test.com", "10.0.0.2", null)).isFalse();
    }

    @Test
    void alLlegarAlUmbralDeLaCuentaSePideDesdeCualquierIpDesconocida() {
        fail("ana@test.com", "10.0.0.1", null);
        fail("ana@test.com", "10.0.0.2", null);

        assertThat(policy.isRequired("ana@test.com", "10.0.0.3", null)).isTrue();
        assertThat(policy.isRequired("ANA@test.com ", "10.0.0.4", null)).isTrue();
        // Otra cuenta, desde una IP sin fallos: no.
        assertThat(policy.isRequired("otra@test.com", "10.0.0.5", null)).isFalse();
    }

    /** Bloqueada: no se pide, para que responda el 429 ACCOUNT_LOCKED de siempre. */
    @Test
    void conLaCuentaBloqueadaNoSePide() {
        for (int i = 0; i < MAX_FAILURES; i++) {
            fail("ana@test.com", "10.0.1." + i, null);
        }

        assertThat(policy.isRequired("ana@test.com", "10.0.2.1", null)).isFalse();
        assertThatThrownBy(() -> attempts.reserveAttempt("ana@test.com", "10.0.2.1", null))
                .isInstanceOf(AccountLockedException.class);
    }

    /** Los fallos caducan con la ventana del bloqueo y el reto desaparece con ellos. */
    @Test
    void cuandoCaducanLosFallosDejaDePedirse() {
        fail("ana@test.com", "10.0.0.1", null);
        fail("ana@test.com", "10.0.0.2", null);
        assertThat(policy.isRequired("ana@test.com", "10.0.0.3", null)).isTrue();

        clock.advance(WINDOW.plusSeconds(1));
        assertThat(policy.isRequired("ana@test.com", "10.0.0.3", null)).isFalse();
    }

    /**
     * Una IP conocida (login correcto previo) usa su propio contador: los
     * fallos de un atacante desde otras IPs no le ponen reto al titular.
     */
    @Test
    void losFallosDeOtrosNoLePonenRetoAUnaIpConocida() {
        succeed("ana@test.com", "192.0.2.10");
        fail("ana@test.com", "10.0.0.1", null);
        fail("ana@test.com", "10.0.0.2", null);

        assertThat(policy.isRequired("ana@test.com", "10.0.0.3", null)).isTrue();
        assertThat(policy.isRequired("ana@test.com", "192.0.2.10", null)).isFalse();
    }

    /** Con cookie de dispositivo, cuenta su propio contador: el del dispositivo. */
    @Test
    void unDispositivoValidoSoloVeElRetoPorSusPropiosFallos() {
        fail("ana@test.com", "10.0.0.1", null);
        fail("ana@test.com", "10.0.0.2", null);
        assertThat(policy.isRequired("ana@test.com", "10.0.0.3", DEVICE)).isFalse();

        fail("ana@test.com", "10.0.0.3", DEVICE);
        fail("ana@test.com", "10.0.0.3", DEVICE);
        assertThat(policy.isRequired("ana@test.com", "10.0.0.3", DEVICE)).isTrue();
    }

    // ------------------------------------------------------------------
    // Señal por IP
    // ------------------------------------------------------------------

    @Test
    void muchosFallosDesdeUnaIpConEmailsDistintosLaObliganARetarse() {
        fail("a@test.com", "10.9.9.9", null);
        fail("b@test.com", "10.9.9.9", null);
        assertThat(policy.isRequired("c@test.com", "10.9.9.9", null)).isFalse();
        fail("c@test.com", "10.9.9.9", null);

        assertThat(policy.isRequired("d@test.com", "10.9.9.9", null)).isTrue();
        // Solo esa IP.
        assertThat(policy.isRequired("d@test.com", "10.9.9.8", null)).isFalse();
        // El navegador con cookie de dispositivo del titular no lo sufre.
        assertThat(policy.isRequired("d@test.com", "10.9.9.9", DEVICE)).isFalse();
    }

    /** Las IPv6 se agrupan por /64, como en el resto de límites. */
    @Test
    void laSenalPorIpAgrupaLasIpv6Por64() {
        fail("a@test.com", "2001:db8:1:1::1", null);
        fail("b@test.com", "2001:db8:1:1::2", null);
        fail("c@test.com", "2001:db8:1:1::3", null);

        assertThat(policy.isRequired("d@test.com", "2001:db8:1:1:ffff::9", null)).isTrue();
        assertThat(policy.isRequired("d@test.com", "2001:db8:1:2::1", null)).isFalse();
    }

    // ------------------------------------------------------------------
    // Señal global
    // ------------------------------------------------------------------

    /** Credential stuffing con IPs rotadas: ninguna cuenta ni IP repite, pero el total sí. */
    @Test
    void muchosFallosEnTodaLaAplicacionActivanElModoAtaque() {
        for (int i = 0; i < 5; i++) {
            fail("victima" + i + "@test.com", "10.1." + i + ".1", null);
        }

        assertThat(policy.isRequired("nueva@test.com", "10.2.0.1", null)).isTrue();
        assertThat(policy.isRequired("nueva@test.com", "10.2.0.1", DEVICE)).isFalse();

        clock.advance(WINDOW.plusSeconds(1));
        assertThat(policy.isRequired("nueva@test.com", "10.2.0.1", null)).isFalse();
    }

    // ------------------------------------------------------------------
    // Desactivado
    // ------------------------------------------------------------------

    @Test
    void desactivadoNuncaSePideNiCuentaNada() {
        RateLimitProperties.Rule rule = new RateLimitProperties.Rule(100, Duration.ofMinutes(1));
        RateLimitProperties rateLimit = new RateLimitProperties(rule, rule, rule, rule, rule, rule, rule, rule, rule,
                new RateLimitProperties.Lockout(MAX_FAILURES, WINDOW, 5, Duration.ofDays(30)), 1000);
        CaptchaProperties disabled = new CaptchaProperties(false, null, null, null, Duration.ofSeconds(3),
                Duration.ofSeconds(5), null, new CaptchaProperties.Login(1, 1, 1, WINDOW));
        LoginCaptchaPolicy off = new LoginCaptchaPolicy(disabled, rateLimit, attempts, clock);

        off.recordFailure("10.0.0.1");
        attempts.reserveAttempt("ana@test.com", "10.0.0.1", null);
        assertThat(off.isRequired("ana@test.com", "10.0.0.1", null)).isFalse();
        assertThat(LoginCaptchaPolicy.disabled().isRequired("ana@test.com", "10.0.0.1", null)).isFalse();
    }
}
