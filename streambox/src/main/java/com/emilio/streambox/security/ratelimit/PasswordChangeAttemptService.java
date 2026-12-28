package com.emilio.streambox.security.ratelimit;

import java.time.Clock;
import java.time.Duration;

import org.springframework.stereotype.Service;

import com.emilio.streambox.exception.TooManyRequestsException;
import com.emilio.streambox.security.ratelimit.SlidingWindowCounter.Reservation;

/**
 * Limita los intentos de cambiar la contraseña
 * ({@code PUT /api/users/me/password}), por cuenta, con <b>dos contadores</b>:
 * uno de <b>fallos</b> de la contraseña actual y otro de <b>intentos
 * totales</b>.
 *
 * <h2>1. Fallos de la contraseña actual (contra la fuerza bruta)</h2>
 * <p>
 * Ese endpoint compara la contraseña actual con la de la cuenta: sin límite
 * sería un oráculo para adivinarla. Quien robe una sesión (un JWT copiado, un
 * ordenador desbloqueado) no conoce la contraseña, pero podría probar miles
 * por segundo desde la sesión, sin pasar por el bloqueo del login; si
 * acertara, la cambiaría y echaría al titular.
 * </p>
 * <p>
 * Usa los mismos límites que el bloqueo del login
 * ({@code streambox.security.rate-limit.lockout.max-failures} y
 * {@code .window}: 5 fallos cada 15 minutos), en un contador propio cuya clave
 * es el id del usuario (sale del token, nunca del cliente). Son contadores
 * separados: los fallos aquí no bloquean el login de la cuenta, y al revés.
 * </p>
 * <p>
 * <b>Reserva antes de comprobar</b>, igual que {@link LoginAttemptService}: el
 * intento se apunta de forma atómica <em>antes</em> de BCrypt, así que cien
 * peticiones simultáneas no pueden probar más de 5 contraseñas. Si la
 * contraseña es correcta, se borran los fallos; si un acierto simultáneo
 * borró la reserva de un fallo, {@link #recordFailure(Attempt)} la vuelve a
 * apuntar.
 * </p>
 *
 * <h2>2. Intentos totales (contra el abuso con la contraseña correcta)</h2>
 * <p>
 * El contador de fallos se vacía con cada acierto, así que no frena a quien
 * <em>sí</em> conoce la contraseña actual. Sin otro límite, una cuenta (o
 * quien le haya robado la sesión y la contraseña) podía repetir sin fin
 * {@code {"currentPassword": P, "newPassword": P}}: cada petición calcula dos
 * BCrypt (unos 100 ms de CPU cada uno), responde 400 («debe ser distinta de la
 * actual») y no cuenta como fallo; con una contraseña nueva distinta son tres
 * BCrypt más escrituras en {@code refresh_tokens} y {@code users}. En paralelo,
 * unas pocas sesiones bastaban para ocupar la CPU del servidor.
 * </p>
 * <p>
 * Por eso {@link #acquireAttempt(Long)} apunta <b>cualquier</b> intento (éxito,
 * «igual que la actual», fallo de la contraseña actual o contraseña nueva que
 * no cumple la política) en un segundo contador por usuario
 * ({@code streambox.security.rate-limit.password-change-attempts}, 10 cada 15
 * minutos), que <b>nunca</b> se vacía con un acierto. Se llama lo primero, antes
 * de leer la cuenta y antes de cualquier BCrypt: una petición rechazada no
 * cuesta CPU. Comprobar y apuntar es una sola operación sincronizada
 * ({@link SlidingWindowCounter#tryAcquire(String, int)}), así que ni en paralelo
 * pasan más de 10. Las rechazadas no cuentan: quien espera lo que dice
 * {@code Retry-After} vuelve a tener hueco.
 * </p>
 *
 * <h2>Por qué aquí y no en un filtro</h2>
 * <p>
 * Un filtro de la cadena (como {@link UserWriteRateLimitingFilter}) también
 * actuaría antes del BCrypt, pero tendría que reconocer la ruta por su cuenta y
 * repartiría los límites del cambio de contraseña entre dos clases. Aquí los
 * dos contadores viven juntos, con la misma clave (el id del token) y la misma
 * respuesta, y protegen {@code PasswordChangeService} lo llame quien lo llame.
 * Lo que un filtro contaría de más (peticiones con el cuerpo mal formado, que
 * Bean Validation corta antes del servicio) no calcula ningún BCrypt.
 * </p>
 *
 * <h2>Por qué no se usa el límite general de escrituras</h2>
 * <p>
 * {@link UserWriteRateLimitingFilter} (60 escrituras por minuto) excluye esta
 * ruta a propósito: con un presupuesto compartido, una sesión robada podía
 * agotarlo dando «me gusta» y dejar al titular sin poder cambiar la contraseña.
 * Este contador es exclusivo del cambio de contraseña. Para el titular no
 * empeora nada: quien robe la sesión sin conocer la contraseña ya podía agotar
 * los 5 fallos.
 * </p>
 *
 * <h2>Respuesta</h2>
 * <p>
 * Los dos responden 429 {@code RATE_LIMIT_EXCEEDED} con {@code Retry-After}
 * (no {@code ACCOUNT_LOCKED}: la cuenta puede seguir iniciando sesión), cada
 * uno con su mensaje ({@link #TOO_MANY_FAILURES_MESSAGE} y
 * {@link #TOO_MANY_ATTEMPTS_MESSAGE}), para que el texto sea siempre verdad.
 * </p>
 *
 * <p>
 * Limitaciones: en memoria, como el resto de contadores (se pierde al
 * reiniciar y no se comparte entre réplicas; ver {@link SlidingWindowCounter}).
 * </p>
 */
@Service
public class PasswordChangeAttemptService {

    /** Comienzo del mensaje del 429 por fallos de la contraseña actual. */
    public static final String TOO_MANY_FAILURES_MESSAGE =
            "Demasiados intentos con la contraseña actual incorrecta.";

    /** Comienzo del mensaje del 429 por intentos totales (sea cual sea su resultado). */
    public static final String TOO_MANY_ATTEMPTS_MESSAGE =
            "Demasiados intentos de cambiar la contraseña.";

    private final int maxFailures;

    /** Fallos por cuenta (clave: id del usuario). */
    private final SlidingWindowCounter failures;

    private final int maxAttempts;

    /** Intentos de cualquier resultado por cuenta (clave: id del usuario). */
    private final SlidingWindowCounter attempts;

    /**
     * @param properties límites configurados (los fallos usan los del bloqueo
     *                   del login; los intentos totales,
     *                   {@code passwordChangeAttempts})
     * @param clock      reloj de la aplicación
     */
    public PasswordChangeAttemptService(RateLimitProperties properties, Clock clock) {
        RateLimitProperties.Lockout lockout = properties.lockout();
        this.maxFailures = lockout.maxFailures();
        this.failures = new SlidingWindowCounter(lockout.window(), clock, properties.maxKeys());
        RateLimitProperties.Rule total = properties.passwordChangeAttempts();
        this.maxAttempts = total.maxRequests();
        this.attempts = new SlidingWindowCounter(total.window(), clock, properties.maxKeys());
    }

    /**
     * Apunta un intento de cambio de contraseña, sea cual sea su resultado.
     * Debe llamarse <b>antes</b> de cualquier otra comprobación (la política
     * de la contraseña nueva y cualquier BCrypt incluidos).
     *
     * @param userId id del usuario autenticado
     * @throws TooManyRequestsException si ya se han agotado los intentos de la
     *         ventana (no se apunta)
     */
    public void acquireAttempt(Long userId) {
        String key = String.valueOf(userId);
        if (!attempts.tryAcquire(key, maxAttempts)) {
            throw tooManyRequests(TOO_MANY_ATTEMPTS_MESSAGE, attempts.retryAfter(key));
        }
    }

    /**
     * Reserva un fallo antes de comprobar la contraseña actual.
     *
     * @param userId id del usuario autenticado
     * @return intento reservado, que se cierra con {@link #recordFailure(Attempt)}
     *         o {@link #recordSuccess(Attempt)}
     * @throws TooManyRequestsException si ya se han agotado los fallos
     */
    public Attempt reserve(Long userId) {
        String key = String.valueOf(userId);
        Reservation reservation = failures.reserve(key, maxFailures)
                .orElseThrow(() -> tooManyRequests(TOO_MANY_FAILURES_MESSAGE, failures.retryAfter(key)));
        return new Attempt(key, reservation);
    }

    /**
     * Confirma que el intento ha fallado (ya contaba desde la reserva; si un
     * acierto simultáneo lo borró, se vuelve a apuntar).
     *
     * @param attempt intento devuelto por {@link #reserve(Long)}
     */
    public void recordFailure(Attempt attempt) {
        failures.confirm(attempt.key(), attempt.reservation(), maxFailures);
    }

    /**
     * La contraseña actual era correcta: se borran los fallos de la cuenta.
     * Los intentos totales <b>no</b> se borran (ver el Javadoc de la clase).
     *
     * @param attempt intento devuelto por {@link #reserve(Long)}
     */
    public void recordSuccess(Attempt attempt) {
        failures.reset(attempt.key());
    }

    private static TooManyRequestsException tooManyRequests(String message, Duration wait) {
        // Redondeo hacia arriba a segundos y mínimo 1 s, como el login.
        long seconds = (wait.toMillis() + 999) / 1000;
        Duration retryAfter = Duration.ofSeconds(Math.max(seconds, 1));
        return new TooManyRequestsException(
                message + " Inténtalo de nuevo en " + LoginAttemptService.minutes(retryAfter) + ".",
                retryAfter);
    }

    /**
     * Intento reservado.
     *
     * @param key         clave del contador (id del usuario)
     * @param reservation reserva en el contador
     */
    public record Attempt(String key, Reservation reservation) {
    }
}
