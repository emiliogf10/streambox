package com.emilio.streambox.security.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.emilio.streambox.exception.TooManyRequestsException;
import com.emilio.streambox.security.ratelimit.PasswordChangeAttemptService.Attempt;
import com.emilio.streambox.support.AdjustableClock;

/**
 * Tests unitarios de {@link PasswordChangeAttemptService}: el tope de intentos
 * totales (cualquier resultado) y su relación con el contador de fallos.
 *
 * <p>
 * Límites del test: {@value #MAX_ATTEMPTS} intentos y {@value #MAX_FAILURES}
 * fallos, los dos cada 15 minutos, con un reloj parado que solo avanza a mano.
 * </p>
 */
class PasswordChangeAttemptServiceTest {

    private static final int MAX_ATTEMPTS = 10;
    private static final int MAX_FAILURES = 5;
    private static final Duration WINDOW = Duration.ofMinutes(15);
    private static final Long USER_ID = 42L;

    private final AdjustableClock clock = new AdjustableClock();
    private final PasswordChangeAttemptService service = new PasswordChangeAttemptService(properties(), clock);

    /**
     * El intento nº {@value #MAX_ATTEMPTS}+1 da 429 con un mensaje que no
     * habla de la contraseña actual (puede que nunca se fallara) y un
     * {@code Retry-After} dentro de la ventana.
     */
    @Test
    void elIntentoQueSuperaElTopeDa429ConSuMensaje() {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            service.acquireAttempt(USER_ID);
        }

        TooManyRequestsException exception = assertThrows(TooManyRequestsException.class,
                () -> service.acquireAttempt(USER_ID));

        assertEquals("Demasiados intentos de cambiar la contraseña. Inténtalo de nuevo en 15 minutos.",
                exception.getMessage());
        assertEquals(WINDOW, exception.getRetryAfter());
    }

    /**
     * Un acierto vacía los fallos, pero <b>no</b> los intentos totales: si los
     * vaciara, quien conoce la contraseña seguiría pudiendo repetir el cambio
     * sin fin (justo el problema que resuelve el tope).
     */
    @Test
    void unAciertoNoVaciaLosIntentosTotales() {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            service.acquireAttempt(USER_ID);
            Attempt attempt = service.reserve(USER_ID);
            service.recordSuccess(attempt);
        }

        assertThrows(TooManyRequestsException.class, () -> service.acquireAttempt(USER_ID));
        // El contador de fallos sí está vacío: sigue admitiendo reservas.
        service.reserve(USER_ID);
    }

    /** El 429 de los fallos conserva su mensaje, que sigue siendo verdad en su caso. */
    @Test
    void elLimiteDeFallosConservaSuMensaje() {
        for (int i = 0; i < MAX_FAILURES; i++) {
            service.recordFailure(service.reserve(USER_ID));
        }

        TooManyRequestsException exception = assertThrows(TooManyRequestsException.class,
                () -> service.reserve(USER_ID));

        assertEquals("Demasiados intentos con la contraseña actual incorrecta. Inténtalo de nuevo en 15 minutos.",
                exception.getMessage());
    }

    /** La clave es el usuario: agotar el tope de uno no afecta a otro. */
    @Test
    void otroUsuarioNoSeVeAfectado() {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            service.acquireAttempt(USER_ID);
        }
        assertThrows(TooManyRequestsException.class, () -> service.acquireAttempt(USER_ID));

        service.acquireAttempt(USER_ID + 1);
    }

    /**
     * Las rechazadas no cuentan y, pasada la ventana, vuelve a haber hueco:
     * quien espera lo que dice {@code Retry-After} puede cambiar la contraseña.
     */
    @Test
    void trasLaVentanaSeRecupera() {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            service.acquireAttempt(USER_ID);
        }
        for (int i = 0; i < 20; i++) {
            assertThrows(TooManyRequestsException.class, () -> service.acquireAttempt(USER_ID));
        }

        clock.advance(WINDOW.minusSeconds(1));
        TooManyRequestsException exception = assertThrows(TooManyRequestsException.class,
                () -> service.acquireAttempt(USER_ID));
        assertEquals(Duration.ofSeconds(1), exception.getRetryAfter());

        clock.advance(Duration.ofSeconds(1));
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            service.acquireAttempt(USER_ID);
        }
        assertThrows(TooManyRequestsException.class, () -> service.acquireAttempt(USER_ID));
    }

    /**
     * En paralelo tampoco pasan más de {@value #MAX_ATTEMPTS}: comprobar y
     * apuntar es una sola operación. Sin eso, unas pocas sesiones lanzando a
     * la vez se saltarían el tope.
     */
    @Test
    void enParaleloNoPasanMasDelTope() throws Exception {
        int threads = 64;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    try {
                        service.acquireAttempt(USER_ID);
                        return true;
                    } catch (TooManyRequestsException e) {
                        return false;
                    }
                }));
            }
            start.countDown();
            int accepted = 0;
            for (Future<Boolean> result : results) {
                if (result.get(10, TimeUnit.SECONDS)) {
                    accepted++;
                }
            }
            assertEquals(MAX_ATTEMPTS, accepted);
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private static RateLimitProperties properties() {
        RateLimitProperties.Rule rule = new RateLimitProperties.Rule(100, Duration.ofMinutes(1));
        return new RateLimitProperties(rule, rule, rule, rule, rule, rule, rule, rule,
                new RateLimitProperties.Rule(MAX_ATTEMPTS, WINDOW),
                new RateLimitProperties.Lockout(MAX_FAILURES, WINDOW, 5, Duration.ofDays(30)),
                100_000);
    }
}
