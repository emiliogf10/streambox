package com.emilio.streambox.service;

import java.util.List;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import com.emilio.streambox.entity.User;
import com.emilio.streambox.exception.AccountLockedException;
import com.emilio.streambox.exception.InvalidCredentialsException;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.JwtService;
import com.emilio.streambox.security.captcha.CaptchaAction;
import com.emilio.streambox.security.captcha.CaptchaGuard;
import com.emilio.streambox.security.captcha.LoginCaptchaPolicy;
import com.emilio.streambox.security.device.DeviceCookieService;
import com.emilio.streambox.security.device.IssuedDeviceToken;
import com.emilio.streambox.security.refresh.IssuedRefreshToken;
import com.emilio.streambox.security.refresh.RefreshTokenService;
import com.emilio.streambox.security.refresh.SessionTokens;
import com.emilio.streambox.security.ratelimit.LoginAttemptService;
import com.emilio.streambox.security.ratelimit.LoginAttemptService.LoginAttempt;

/**
 * Servicio encargado de gestionar la lógica de autenticación de usuarios.
 *
 * <p>
 * Se encarga de localizar al usuario mediante su dirección de correo
 * electrónico y comprobar que la contraseña proporcionada coincide con
 * la contraseña cifrada almacenada en la base de datos.
 * </p>
 */
@Service
public class AuthenticationService {

    /**
     * Mensaje único para email inexistente y contraseña incorrecta (evita la
     * enumeración de usuarios).
     */
    static final String INVALID_CREDENTIALS_MESSAGE = "Email o contraseña incorrectos";

    private final UserRepository userRepository;

    private final PasswordEncoder passwordEncoder;

    private final LoginAttemptService loginAttemptService;

    private final JwtService jwtService;

    private final RefreshTokenService refreshTokenService;

    private final DeviceCookieService deviceCookieService;

    /** Decide si este intento de login necesita CAPTCHA (ver {@link LoginCaptchaPolicy}). */
    private final LoginCaptchaPolicy loginCaptchaPolicy;

    /** Comprueba el token del CAPTCHA cuando hace falta. */
    private final CaptchaGuard captchaGuard;

    /**
     * Hash válido que se comprueba cuando el email no existe, para que el
     * tiempo de respuesta no delate si la cuenta está registrada.
     */
    private final String dummyPasswordHash;

    /**
     * Crea una instancia del servicio de autenticación.
     *
     * @param userRepository  repositorio utilizado para buscar los usuarios
     * @param passwordEncoder componente utilizado para comprobar
     *                        las contraseñas cifradas
     * @param loginAttemptService servicio que bloquea temporalmente las
     *                            cuentas con demasiados intentos fallidos
     * @param jwtService          servicio que genera el token del usuario
     *                            autenticado
     * @param refreshTokenService servicio que abre la familia de refresh
     *                            tokens de la sesión
     * @param deviceCookieService valida y emite la cookie de dispositivo
     * @param loginCaptchaPolicy  decide cuándo el login exige CAPTCHA
     * @param captchaGuard        comprueba el token del CAPTCHA
     */
    public AuthenticationService(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            LoginAttemptService loginAttemptService,
            JwtService jwtService,
            RefreshTokenService refreshTokenService,
            DeviceCookieService deviceCookieService,
            LoginCaptchaPolicy loginCaptchaPolicy,
            CaptchaGuard captchaGuard) {

        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.loginAttemptService = loginAttemptService;
        this.jwtService = jwtService;
        this.refreshTokenService = refreshTokenService;
        this.deviceCookieService = deviceCookieService;
        this.loginCaptchaPolicy = loginCaptchaPolicy;
        this.captchaGuard = captchaGuard;
        this.dummyPasswordHash = passwordEncoder.encode("contraseña-que-nadie-usa");
    }

    /**
     * Inicia sesión: comprueba las credenciales, genera el JWT de acceso y abre
     * una familia nueva de refresh tokens.
     *
     * <p>
     * Cada login abre su propia familia (una por dispositivo o navegador): el
     * logout de uno no cierra los demás, y una reutilización detectada solo
     * revoca la sesión afectada. La familia se crea solo después de verificar
     * la contraseña.
     * </p>
     *
     * <p>
     * <b>Versión del JWT.</b> Se pasa explícita ({@code user.getTokenVersion()}
     * de la entidad recién leída por {@code findByEmail}, en su propia
     * transacción: es el valor de la base de datos en ese instante). Si un
     * «cerrar todas las sesiones» la sube a la vez, el JWT nace con la vieja y
     * el filtro lo rechaza: el frontend renueva con el refresh de la familia
     * nueva (ver {@code RefreshTokenService.revokeAllSessions}).
     * </p>
     *
     * <p>
     * <b>Riesgo aceptado: un login a la vez que un cambio o restablecimiento
     * de la contraseña.</b> El login lee el hash, BCrypt tarda unos 100 ms y
     * después abre la familia. Si el cambio confirma en ese intervalo, quien
     * conocía la contraseña <i>antigua</i> recibe una familia nueva que
     * {@code revokeAllSessions} no llegó a ver, y su refresh le daría un JWT
     * con la versión nueva. Cerrarlo exigiría bloquear la fila del usuario al
     * abrir la familia y comparar la versión con la leída al principio, y
     * rechazar el login si cambió. No se hace porque:
     * </p>
     * <ul>
     *   <li>exige acertar una ventana de ~100 ms <b>con</b> la contraseña
     *       antigua: quien ya la conoce pudo iniciar sesión un segundo antes,
     *       y esa sesión sí la habría cerrado el cambio;</li>
     *   <li>no deja ninguna sesión <i>anterior</i> viva: es un login con la
     *       contraseña que era válida cuando se comprobó, visible y cerrable
     *       con «Cerrar sesión en todos los dispositivos» o con otro cambio;</li>
     *   <li>el rechazo tendría efectos raros para el usuario legítimo: un
     *       «cerrar todas las sesiones» simultáneo desde otro dispositivo
     *       también lo dispararía, y no hay una respuesta honesta que dar (el
     *       401 {@code INVALID_CREDENTIALS} diría que la contraseña es
     *       incorrecta cuando no lo era, y gastaría o falsearía los intentos;
     *       un código nuevo obligaría a tocar el contrato y el frontend);</li>
     *   <li>todos los logins pasarían a bloquear la fila de {@code users},
     *       por una carrera que ya existía antes de la versión.</li>
     * </ul>
     *
     * <p>
     * <b>Cookie de dispositivo.</b> Si alguna de las {@code deviceCookies} es
     * válida para la cuenta de ese email (la primera que lo sea, entre las
     * {@value DeviceCookieService#MAX_CANDIDATES} primeras; ver
     * {@link DeviceCookieService#deviceIdForAny}), el intento usa el contador propio del dispositivo
     * y el bloqueo de la cuenta no le afecta (ver {@link DeviceCookieService} y
     * {@link LoginAttemptService}). Tras un login correcto se emite (o
     * renueva) siempre; nunca en un login fallido ni para una cuenta
     * pendiente de confirmar, que no llegan hasta aquí.
     * </p>
     *
     * <p>
     * <b>CAPTCHA.</b> Si {@link LoginCaptchaPolicy} decide que este intento lo
     * necesita (señales de ataque: fallos de la cuenta, de la IP o de toda la
     * aplicación; solo una cookie de dispositivo válida libra de las dos
     * últimas, una IP conocida no), el token se comprueba con Cloudflare <b>antes</b> de
     * reservar el intento y de comprobar la contraseña: sin token, con uno que
     * no vale o si Cloudflare no responde, se rechaza sin mirar la contraseña y
     * sin gastar intento (400 {@code CAPTCHA_REQUIRED}, 400
     * {@code CAPTCHA_INVALID} o 503 {@code CAPTCHA_UNAVAILABLE}). Si no lo
     * necesita, el token se ignora (no se llama a Cloudflare). La decisión no
     * depende de que el email exista ni de que la cuenta esté confirmada (ver
     * «Sin enumeración» en {@link LoginCaptchaPolicy}).
     * </p>
     *
     * @param email         correo electrónico del usuario
     * @param password      contraseña en texto plano
     * @param clientIp      dirección remota del cliente ({@code request.getRemoteAddr()},
     *                      nunca {@code X-Forwarded-For} a mano): decide si el
     *                      bloqueo de la cuenta le aplica como IP conocida o
     *                      desconocida (ver {@link LoginAttemptService})
     * @param deviceCookies valores de las cookies {@code streambox_device} tal
     *                      como llegan (sin decodificar y en su orden), o
     *                      {@code null}; si ninguna vale para la cuenta se trata
     *                      como ausente
     * @param captchaToken  {@code captchaToken} del cuerpo, o {@code null}
     * @return JWT de acceso, refresh token y cookie de dispositivo; el
     *         controlador los entrega en cookies HttpOnly, nunca en el cuerpo
     * @throws InvalidCredentialsException si el email no existe, la contraseña es
     *         incorrecta o la cuenta aún no ha confirmado su correo (aunque la
     *         contraseña sea correcta: ver {@code isUsableForLogin}); lleva los
     *         intentos que quedan antes del bloqueo
     * @throws AccountLockedException si la cuenta está bloqueada temporalmente
     *         por demasiados intentos fallidos, o si este fallo agota los intentos
     * @throws com.emilio.streambox.exception.CaptchaRequiredException    si hace falta CAPTCHA y no viene
     * @throws com.emilio.streambox.exception.CaptchaInvalidException     si el token no vale
     * @throws com.emilio.streambox.exception.CaptchaUnavailableException si no se pudo comprobar
     */
    public SessionTokens login(String email, String password, String clientIp, List<String> deviceCookies,
            String captchaToken) {

        Authenticated authenticated = authenticate(email, password, clientIp, deviceCookies, captchaToken);
        User user = authenticated.user();
        // Versión explícita (ver el Javadoc): la entidad se acaba de leer en
        // su propia transacción y no ha pasado por ningún incremento.
        String accessToken = jwtService.generateToken(user, user.getTokenVersion());
        IssuedRefreshToken refreshToken = refreshTokenService.startFamily(user.getId());
        // Con la misma versión que el JWT: si un «cerrar todas las sesiones»
        // la sube a la vez, la cookie nace ya anulada (lado seguro) y el
        // siguiente login correcto la sustituye. Conserva el id de dispositivo
        // de una cookie válida: el navegador sigue siendo el mismo.
        IssuedDeviceToken deviceToken = deviceCookieService.issue(
                user.getId(), user.getTokenVersion(), authenticated.deviceId());
        return new SessionTokens(accessToken, refreshToken, deviceToken);
    }

    /**
     * Autentica a un usuario utilizando su correo electrónico y contraseña.
     *
     * <p>
     * Primero se busca el usuario mediante su dirección de correo
     * electrónico. Si existe, se comprueba la contraseña proporcionada
     * utilizando
     * {@link PasswordEncoder#matches(CharSequence, String)}.
     * </p>
     *
     * <p>
     * Por motivos de seguridad, se devuelve el mismo mensaje de error
     * cuando el correo electrónico no existe, cuando la contraseña es
     * incorrecta y cuando la cuenta está pendiente de confirmar el correo
     * (aunque la contraseña sea correcta). De esta forma no se revela si una
     * dirección de correo está registrada en la aplicación, ni siquiera a
     * quien acaba de registrarse con ella (ver {@code isUsableForLogin}).
     * </p>
     *
     * <p>
     * Los intentos restantes y el bloqueo dependen del email y de si la IP es
     * «conocida» de la cuenta, pero no de si la cuenta existe: <b>desde la
     * misma IP de origen</b>, la respuesta a un email registrado con contraseña
     * incorrecta y a uno inexistente es idéntica (estado, código, mensaje y
     * {@code remainingAttempts}). Bajo una IP compartida con el titular, quien
     * cruce dos orígenes puede notar la diferencia entre IP conocida y
     * desconocida; es una limitación conocida y acotada (ver
     * {@link LoginAttemptService}).
     * </p>
     *
     * <p>
     * Una cookie de dispositivo solo cuenta si es válida para <b>esta</b>
     * cuenta. Con un email inexistente nunca lo es (no hay usuario con el que
     * cuadre), así que la respuesta a un email inexistente es la misma con o
     * sin cookie, y la misma que la de un email registrado sin cookie válida.
     * </p>
     *
     * @param email    dirección de correo electrónico del usuario
     * @param password contraseña proporcionada durante el inicio de sesión
     * @param clientIp dirección remota del cliente
     * @param deviceCookies valores de las cookies de dispositivo, o {@code null}
     * @param captchaToken token del CAPTCHA, o {@code null}
     * @return usuario autenticado correctamente y el id del dispositivo de su
     *         cookie, si alguna era válida
     * @throws InvalidCredentialsException si el correo electrónico no existe,
     *                          la contraseña proporcionada es incorrecta o la
     *                          cuenta está pendiente de confirmar el correo
     * @throws AccountLockedException si la cuenta está bloqueada o este fallo
     *                          agota los intentos
     */
    private Authenticated authenticate(String email, String password, String clientIp, List<String> deviceCookies,
            String captchaToken) {

        // El registro guarda el email normalizado (trim + minúsculas); el login
        // debe normalizarlo igual o el usuario no podría entrar escribiéndolo
        // con otras mayúsculas.
        String normalizedEmail = email.trim().toLowerCase(java.util.Locale.ROOT);

        // Se busca antes de reservar el intento para que un fallo de la base
        // de datos (un 500) no se cuente como intento fallido y acabe
        // bloqueando cuentas durante una caída.
        User user = userRepository.findByEmail(normalizedEmail).orElse(null);

        // Sin consultas nuevas: la cookie se comprueba contra el usuario
        // recién leído (id y token_version). La firma se verifica aunque el
        // usuario no exista, para que el trabajo no dependa de ello.
        String deviceId = deviceCookieService.deviceIdForAny(deviceCookies, user).orElse(null);

        // CAPTCHA (si hay señales de ataque): antes de reservar el intento y de
        // BCrypt, para que un token que falta o no vale no gaste intento ni
        // llegue a comprobar la contraseña. Fuera de toda transacción (la de
        // findByEmail ya terminó): la llamada a Cloudflare no retiene ninguna
        // conexión de la base de datos. La decisión no mira si el usuario existe.
        if (loginCaptchaPolicy.isRequired(normalizedEmail, clientIp, deviceId)) {
            captchaGuard.requireValid(captchaToken, clientIp, CaptchaAction.LOGIN);
        }

        // Se reserva el intento antes de comprobar la contraseña: una cuenta
        // bloqueada rechaza el login aunque la contraseña sea correcta, y la
        // reserva atómica impide que muchas peticiones simultáneas prueben más
        // contraseñas de las permitidas. Se cuenta tanto si el usuario existe
        // como si no, para que el bloqueo no revele qué emails están registrados.
        // Con cookie de dispositivo válida, en el contador del dispositivo.
        LoginAttempt attempt = loginAttemptService.reserveAttempt(normalizedEmail, clientIp, deviceId);

        // Con usuario inexistente se compara contra un hash falso para que el
        // coste (BCrypt) y, por tanto, el tiempo de respuesta sean parecidos.
        // matches() no lanza excepciones con contraseñas de más de 72 bytes
        // (BCrypt solo compara los primeros 72), así que el intento reservado
        // siempre se cierra.
        String hashToCheck = user != null ? user.getPassword() : dummyPasswordHash;
        boolean passwordMatches = passwordEncoder.matches(password, hashToCheck);

        // Una cuenta pendiente de confirmar el correo con la contraseña
        // correcta es, para el login, un fallo más: misma condición, mismo
        // camino y, por tanto, la misma respuesta que una contraseña incorrecta
        // o un email inexistente (ver isUsableForLogin). No es una rama aparte
        // que imite el 401: así no puede desincronizarse nunca de él.
        if (!isUsableForLogin(user, passwordMatches)) {

            // Señales de ataque por IP y global del CAPTCHA (antes de
            // recordFailure, que puede lanzar el 429 de este mismo fallo).
            loginCaptchaPolicy.recordFailure(clientIp);

            // Lanza AccountLockedException (429) si este fallo agota los intentos.
            int remainingAttempts = loginAttemptService.recordFailure(attempt);

            throw new InvalidCredentialsException(INVALID_CREDENTIALS_MESSAGE, remainingAttempts);
        }

        // Solo aquí, con la contraseña verificada de una cuenta que existe y
        // está confirmada, la IP pasa a ser "conocida" de la cuenta (ver
        // LoginAttemptService).
        loginAttemptService.recordSuccess(attempt);

        return new Authenticated(user, deviceId);
    }

    /**
     * Resultado de una autenticación correcta.
     *
     * @param user     cuenta autenticada
     * @param deviceId id del dispositivo de una cookie válida, o {@code null}
     */
    private record Authenticated(User user, String deviceId) {
    }

    /**
     * Decide si el intento de login abre sesión: solo con una cuenta que
     * existe, la contraseña correcta y el correo ya confirmado.
     *
     * <p>
     * <b>Por qué una cuenta pendiente con la contraseña correcta recibe el
     * mismo 401 que una contraseña incorrecta (incidencia QA-1).</b> El
     * registro responde siempre el mismo 202 para no revelar qué emails tienen
     * cuenta, pero no basta con mirar esa respuesta: un atacante se registra
     * con el email de la víctima y una contraseña suya, y después intenta
     * entrar con ella. Si el email era nuevo, el registro creó una cuenta
     * pendiente con <i>su</i> contraseña; si ya tenía cuenta, no se creó nada
     * y la contraseña no es la del titular. Antes el primer caso respondía 403
     * {@code EMAIL_NOT_VERIFIED} y el segundo 401: dos peticiones bastaban para
     * saber si un email estaba registrado. Un aviso «confirma tu correo» solo
     * tendría sentido si la contraseña la hubiera elegido el dueño del email,
     * y aquí la puede haber elegido cualquiera.
     * </p>
     *
     * <p>
     * Por eso cuenta como intento fallido a todos los efectos: gasta intento,
     * bloquea la cuenta al agotarlos (429 {@code ACCOUNT_LOCKED}), no borra los
     * fallos anteriores, no anota la IP como «conocida» y, desde una IP ya
     * conocida (una cuenta USER anterior a la V9 que inició sesión antes de
     * quedar pendiente), usa el contador de esa IP como cualquier otro fallo.
     * </p>
     *
     * <p>
     * <b>Contrapartida aceptada:</b> quien acaba de registrarse e intenta
     * entrar sin haber confirmado el correo ve «Email o contraseña
     * incorrectos», no «confirma tu correo». La interfaz del login le da la
     * pista (revisar el correo de confirmación) y el botón de reenviar el
     * enlace, que responde siempre igual (202) y solo envía algo si hay una
     * cuenta pendiente.
     * </p>
     *
     * @param user            cuenta encontrada por el email, o {@code null}
     * @param passwordMatches si la contraseña coincide con su hash (con
     *                        {@code user == null} se comparó contra el hash
     *                        falso y su valor no importa)
     * @return {@code true} solo si el login puede abrir sesión
     */
    private static boolean isUsableForLogin(User user, boolean passwordMatches) {
        return user != null && passwordMatches && user.isEmailVerified();
    }
}