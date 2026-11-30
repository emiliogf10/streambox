package com.emilio.streambox.security.captcha;

import java.time.Clock;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.emilio.streambox.security.ratelimit.ClientAddress;
import com.emilio.streambox.security.ratelimit.LoginAttemptService;
import com.emilio.streambox.security.ratelimit.RateLimitProperties;
import com.emilio.streambox.security.ratelimit.SlidingWindowCounter;

/**
 * Decide si un intento de login tiene que traer CAPTCHA.
 *
 * <p>
 * El login no lo pide siempre (la mayoría acierta a la primera y no debe ver
 * un reto), sino cuando hay alguna de estas señales de ataque
 * ({@link CaptchaProperties.Login}):
 * </p>
 * <ol>
 * <li><b>Cuenta</b>: el contador de intentos que le toca a este login (el de
 * la cuenta, el de una IP conocida o el de una cookie de dispositivo, el mismo
 * que decide el bloqueo en {@link LoginAttemptService}) tiene ya
 * {@code account-failures} fallos (3 por defecto; el bloqueo llega a los 5).
 * Frena la fuerza bruta contra una cuenta.</li>
 * <li><b>IP</b>: desde esa IP (agrupada con {@link ClientAddress}, IPv6 por
 * /64) ha habido {@code ip-failures} logins fallidos, con cualquier email.
 * Frena a quien prueba muchas cuentas desde un mismo sitio.</li>
 * <li><b>Global</b>: en toda la aplicación ha habido {@code global-failures}
 * logins fallidos. Es la única señal que frena el <i>credential stuffing</i>
 * con IPs rotadas (cada par email/contraseña robado se prueba una sola vez,
 * cada vez desde una IP distinta: ni el contador de la cuenta ni el de la IP
 * suben). Todos los fallos cuentan en una ventana de {@code window}.</li>
 * </ol>
 *
 * <h2>Excepciones</h2>
 * <ul>
 * <li>Si el contador de la cuenta ya está lleno (bloqueada para este login),
 * no se pide: el login responde el 429 {@code ACCOUNT_LOCKED} de siempre. Un
 * reto no le serviría de nada al usuario, que después recibiría el 429.</li>
 * <li>Un navegador con una <b>cookie de dispositivo válida</b> para la cuenta
 * no se ve afectado por las señales por IP y global: la cookie solo la tiene
 * quien ya entró en esa cuenta con su contraseña desde ese navegador (un bot
 * de <i>credential stuffing</i> no la tiene), y así el ataque de otros no le
 * pone un reto al titular. Sí le afecta la señal de su propio contador
 * ({@code email|dispositivo}), que solo suben los fallos desde ese
 * navegador.</li>
 * <li>Una <b>IP conocida</b> para la cuenta (una desde la que ya se entró en
 * ella con éxito, ver {@link LoginAttemptService}) <b>no</b> libra de nada:
 * recibe el reto por las señales por IP y global como cualquier otra IP. Solo
 * cambia qué contador mira la señal de la cuenta: el suyo ({@code email|IP}),
 * igual que el bloqueo, así que los fallos de un atacante desde otras IPs no
 * le ponen el reto.</li>
 * </ul>
 *
 * <h2>Por qué la IP conocida no libra de las señales por IP y global</h2>
 * <p>
 * Se consideró (opción «b» del hallazgo QA-CAP-1) librarla igual que a la
 * cookie, para que un «modo ataque» ajeno no le pusiera un reto al titular
 * desde su propia red. Se descartó por el hallazgo QA-CAP-8: convertía la
 * política en un <b>oráculo de enumeración masiva</b>. Quien comparte la IP
 * con otras personas (red de empresa, campus, CGNAT) activaba la señal por IP
 * con unos pocos fallos y, a partir de ahí, cada email que probara respondía
 * 400 {@code CAPTCHA_REQUIRED} salvo los de las cuentas con un login correcto
 * reciente desde esa IP. Cada sonda costaba <b>cero fallos</b> (un
 * {@code CAPTCHA_REQUIRED} no cuenta) y no dejaba rastro en las cuentas
 * probadas; el único freno era el límite de login por IP (unos 600 emails por
 * hora), y la señal se mantenía sola intercalando un email de control. El
 * proyecto prioriza la indistinguibilidad en todo lo demás, así que se aplica
 * aquí también.
 * </p>
 * <p>
 * <b>Limitación aceptada a cambio:</b> durante un «modo ataque» global, o con
 * la señal de su IP activa, el titular <b>sin cookie de dispositivo</b>
 * (navegador nuevo, cookies borradas) tiene que resolver el reto. Si su
 * navegador no puede (bloqueador de scripts, navegador de privacidad), no
 * entra hasta que la señal caduque, en unos 15 minutos ({@code window}). Con
 * la cookie de dispositivo entra sin reto.
 * </p>
 * <p>
 * <b>Posible mejora futura (no implementada):</b> eximir a la IP conocida solo
 * si la contraseña es correcta. Con la señal activa, se comprobaría la
 * contraseña de una IP conocida igualmente: si es correcta, entra; si no,
 * responde {@code CAPTCHA_REQUIRED} (y no un 401). Para no reabrir el oráculo
 * por tiempos, el camino de las IPs desconocidas tendría que ejecutar también
 * BCrypt (contra el hash falso) antes de responder {@code CAPTCHA_REQUIRED}.
 * Así solo se distingue quien ya sabe la contraseña.
 * </p>
 *
 * <h2>¿Puede un atacante forzarle el CAPTCHA a la víctima?</h2>
 * <p>
 * Sí, en parte, y se acepta porque es <b>menos grave que lo que ya puede
 * hacer</b>: hoy, fallando 5 veces el login de la víctima, le bloquea la cuenta
 * (429) para las IPs desconocidas. Con esta política, a partir del 3.er fallo
 * esas IPs ven un reto que cualquier persona resuelve (Turnstile suele ser
 * invisible o un clic), y solo desde el 5.º, el bloqueo de siempre. Y no le
 * llega al titular donde más importa: su navegador con cookie de dispositivo
 * y sus IPs conocidas tienen su propio contador, así que los fallos del
 * atacante no les ponen reto (la señal de cuenta), y la cookie le libra de
 * las otras dos. Provocar el «modo ataque» global exige muchos fallos (100 en
 * 15 minutos por defecto) desde muchas IPs (cada una necesita CAPTCHA tras sus
 * 10 primeros fallos) y, mientras dura, solo añade un reto a quien entra sin
 * cookie de dispositivo, que es mucho menos que el bloqueo (ver la limitación
 * aceptada arriba).
 * </p>
 *
 * <h2>Sin enumeración</h2>
 * <p>
 * La decisión no depende de si el email existe ni de si la cuenta está
 * confirmada: los fallos se cuentan por email exista o no (igual que el
 * bloqueo) y las señales por IP y global no miran el email <b>ni si la IP es
 * conocida</b>. Desde una misma IP, con la señal por IP o la global activa, la
 * respuesta para un email inexistente, uno registrado, una cuenta pendiente y
 * una cuenta con un login correcto reciente desde esa IP es la misma (400
 * {@code CAPTCHA_REQUIRED}). Una cookie de dispositivo solo vale para una
 * cuenta que existe, pero solo la tiene quien ya entró en ella.
 * </p>
 * <p>
 * Lo que queda es el oráculo de la señal de la <b>cuenta</b> al cruzar dos
 * orígenes bajo una IP compartida con el titular: llenando el contador de la
 * cuenta desde otra IP, la IP conocida no recibe el reto y una desconocida sí.
 * Es la limitación «IP compartida» que ya existía con el bloqueo (ver
 * {@link LoginAttemptService}): una sonda por cuenta que gasta intentos de esa
 * cuenta y exige co-localización, no una enumeración en masa.
 * </p>
 *
 * <h2>Qué cuenta como fallo</h2>
 * <p>
 * Solo los logins que llegan a comprobar la contraseña y fallan (la misma
 * condición que el 401 {@code INVALID_CREDENTIALS} o el 429 que agota los
 * intentos). Un CAPTCHA que falta, es inválido o no se pudo comprobar <b>no</b>
 * cuenta en ningún contador (ni en estos ni en el de la cuenta): el usuario al
 * que se le pide el reto por primera vez no ha hecho nada mal, y quien envía
 * tokens falsos sin parar ya choca con el límite por IP del filtro, que cuenta
 * todas las peticiones.
 * </p>
 *
 * <h2>Límites conocidos</h2>
 * <ul>
 * <li>Contadores en memoria, como los demás: se pierden al reiniciar y no se
 * comparten entre réplicas.</li>
 * <li>Las señales por IP y global no son atómicas con el intento: muchas
 * peticiones simultáneas por debajo del umbral pasan sin reto. El daño está
 * acotado por el bloqueo de la cuenta (5 intentos) y el límite por IP.</li>
 * <li>Los contadores de IP y global dejan de crecer al llegar a su umbral (no
 * guardan más eventos de los que hacen falta para decidir): en un ataque
 * sostenido, cuando caduca el fallo más antiguo de la ventana se libera un
 * intento sin reto, que vuelve a activar la señal si falla. Así la memoria no
 * crece con el ataque.</li>
 * </ul>
 */
@Component
public class LoginCaptchaPolicy {

    /** Clave única del contador global. */
    private static final String GLOBAL_KEY = "*";

    private final boolean enabled;

    private final CaptchaProperties.Login thresholds;

    private final int maxFailures;

    private final LoginAttemptService loginAttemptService;

    /** Logins fallidos por IP, con cualquier email (señal 2). */
    private final SlidingWindowCounter ipFailures;

    /** Logins fallidos en toda la aplicación (señal 3). */
    private final SlidingWindowCounter globalFailures;

    /**
     * @param properties          configuración del CAPTCHA
     * @param rateLimitProperties límites del login (máximo de fallos antes del
     *                            bloqueo y tope de claves en memoria)
     * @param loginAttemptService contadores de intentos por cuenta
     * @param clock               reloj de la aplicación
     */
    @Autowired
    public LoginCaptchaPolicy(CaptchaProperties properties, RateLimitProperties rateLimitProperties,
            LoginAttemptService loginAttemptService, Clock clock) {
        this.enabled = properties.enabled();
        this.thresholds = properties.login();
        this.maxFailures = rateLimitProperties.lockout().maxFailures();
        this.loginAttemptService = loginAttemptService;
        this.ipFailures = new SlidingWindowCounter(thresholds.window(), clock, rateLimitProperties.maxKeys());
        this.globalFailures = new SlidingWindowCounter(thresholds.window(), clock, 1);
    }

    /**
     * Política sin CAPTCHA (nunca lo pide ni cuenta nada).
     *
     * <p>
     * <b>Solo la usan los tests</b> (los unitarios de
     * {@code AuthenticationService} que no tratan el CAPTCHA y el de esta
     * clase); el código de producción no la llama nunca: siempre recibe el bean
     * del contexto, que con {@code streambox.captcha.enabled=false} ya se
     * comporta igual. Está en {@code src/main} porque el constructor que usa es
     * privado y no hace falta crear contadores ni propiedades para un caso que
     * no los mira.
     * </p>
     *
     * @return política desactivada
     */
    public static LoginCaptchaPolicy disabled() {
        return new LoginCaptchaPolicy();
    }

    /** Solo para {@link #disabled()}: sin contadores ni propiedades. */
    private LoginCaptchaPolicy() {
        this.enabled = false;
        this.thresholds = null;
        this.maxFailures = 0;
        this.loginAttemptService = null;
        this.ipFailures = null;
        this.globalFailures = null;
    }

    /**
     * @param normalizedEmail email del login, ya normalizado
     * @param ip              {@code getRemoteAddr()} de la petición
     * @param deviceId        id de una cookie de dispositivo <b>ya validada</b>
     *                        para la cuenta, o {@code null}
     * @return {@code true} si este intento debe traer un CAPTCHA válido
     */
    public boolean isRequired(String normalizedEmail, String ip, String deviceId) {
        if (!enabled) {
            return false;
        }
        int failures = loginAttemptService.currentFailures(normalizedEmail, ip, deviceId);
        if (failures >= maxFailures) {
            // Bloqueada para este login: responde el 429 ACCOUNT_LOCKED.
            return false;
        }
        if (failures >= thresholds.accountFailures()) {
            return true;
        }
        if (deviceId != null) {
            // Solo una cookie de dispositivo válida libra de las señales por IP
            // y global; una IP conocida no (sería un oráculo: ver la clase).
            return false;
        }
        String client = ClientAddress.counterKey(ip);
        if (client != null && ipFailures.count(client) >= thresholds.ipFailures()) {
            return true;
        }
        return globalFailures.count(GLOBAL_KEY) >= thresholds.globalFailures();
    }

    /**
     * Anota un login fallido (contraseña incorrecta, email inexistente o
     * cuenta pendiente: los tres por igual) en las señales por IP y global.
     *
     * <p>
     * Cada contador deja de crecer al llegar a su umbral (ver «Límites
     * conocidos»): no hace falta guardar más eventos para decidir.
     * </p>
     *
     * @param ip {@code getRemoteAddr()} de la petición
     */
    public void recordFailure(String ip) {
        if (!enabled) {
            return;
        }
        String client = ClientAddress.counterKey(ip);
        if (client != null) {
            ipFailures.tryAcquire(client, thresholds.ipFailures());
        }
        globalFailures.tryAcquire(GLOBAL_KEY, thresholds.globalFailures());
    }
}
