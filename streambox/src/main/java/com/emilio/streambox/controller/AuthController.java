package com.emilio.streambox.controller;

import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.emilio.streambox.dto.LoginRequest;
import com.emilio.streambox.exception.SessionExpiredException;
import com.emilio.streambox.security.AuthCookieService;
import com.emilio.streambox.security.AuthenticatedUser;
import com.emilio.streambox.security.RequestCookies;
import com.emilio.streambox.security.device.DeviceCookieService;
import com.emilio.streambox.security.ratelimit.LoginAttemptService;
import com.emilio.streambox.security.refresh.RefreshTokenService;
import com.emilio.streambox.security.refresh.SessionTokens;
import com.emilio.streambox.service.AuthenticationService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;

/**
 * Controlador REST de la autenticación ({@code /api/auth}).
 *
 * <p>
 * Es público (salvo {@code /logout-all}, que necesita saber de quién son las
 * sesiones): no requiere token, porque su función es precisamente
 * entregarlo. La lógica está en {@link AuthenticationService} (credenciales,
 * bloqueo de cuentas) y en {@link RefreshTokenService} (rotación y revocación
 * de los refresh tokens); aquí solo se traducen sus resultados a cookies.
 * </p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final AuthenticationService authenticationService;

    private final RefreshTokenService refreshTokenService;

    private final AuthCookieService authCookieService;

    private final LoginAttemptService loginAttemptService;

    /**
     * Crea el controlador de autenticación.
     *
     * @param authenticationService servicio que valida las credenciales y genera los tokens
     * @param refreshTokenService   servicio que rota y revoca los refresh tokens
     * @param authCookieService     construye las cookies de sesión
     * @param loginAttemptService   olvida las «IPs conocidas» de la cuenta en el logout-all
     */
    public AuthController(AuthenticationService authenticationService, RefreshTokenService refreshTokenService,
            AuthCookieService authCookieService, LoginAttemptService loginAttemptService) {
        this.authenticationService = authenticationService;
        this.refreshTokenService = refreshTokenService;
        this.authCookieService = authCookieService;
        this.loginAttemptService = loginAttemptService;
    }

    /**
     * Inicia sesión: entrega el JWT de acceso y el refresh token en cookies
     * HttpOnly y no en el cuerpo.
     *
     * <p>
     * Las cookies {@code streambox_device} se leen con {@link RequestCookies}
     * (sin decodificar, todas hasta el tope de
     * {@link DeviceCookieService#MAX_CANDIDATES}) y no con
     * {@code @CookieValue}, que decodifica el valor como una URL y con un
     * {@code %} mal formado respondía 500. El servicio usa la primera que
     * valga para la cuenta (una cookie plantada delante no anula la legítima).
     * </p>
     *
     * @param request     correo electrónico y contraseña
     * @param httpRequest petición HTTP, de la que se toman la IP de origen
     *                    ({@code getRemoteAddr()}) para el bloqueo por IP conocida
     *                    y las cookies de dispositivo
     * @param response    respuesta en la que se añaden los {@code Set-Cookie}
     */
    @PostMapping("/login")
    @Operation(summary = "Inicia sesión", description = "Autentica un usuario mediante su correo electrónico "
            + "y contraseña. Los tokens no van en el cuerpo: se entregan en dos cookies HttpOnly; "
            + "SameSite=Strict (Secure según la configuración). streambox_token: JWT de acceso, Path=/api, "
            + "Max-Age = su vida (15 minutos por defecto). streambox_refresh: refresh token opaco, "
            + "Path=/api/auth (solo viaja a las rutas de /api/auth: login, refresh, logout, logout-all, "
            + "verificación del correo y restablecimiento de la contraseña), Max-Age = su vida (7 días). Cuando el "
            + "JWT caduca, POST /api/auth/refresh entrega uno nuevo sin volver a pedir la contraseña. Las "
            + "peticiones POST/PUT/PATCH/DELETE autenticadas por cookie deben llevar la cabecera "
            + "X-Requested-With: StreamBox (403 CSRF_REJECTED si falta). También se acepta "
            + "Authorization: Bearer con el JWT de acceso (clientes de API), sin esa cabecera extra. "
            + "Además, un login correcto entrega (o renueva) la cookie de dispositivo streambox_device "
            + "(HttpOnly, SameSite=Strict, Path=/api/auth, Max-Age = 30 días por defecto): firmada por el "
            + "servidor, no abre sesión, pero en los siguientes logins de esa cuenta desde ese navegador da un "
            + "contador de intentos propio (los mismos 5 fallos cada 15 minutos), de modo que el bloqueo que "
            + "provoquen otros no le deja fuera. Deja de valer al cerrar sesión en todos los dispositivos, "
            + "cambiar o restablecer la contraseña y confirmar el correo; una cookie que no vale se ignora.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Autenticación correcta; sin cuerpo, "
                    + "con las cookies streambox_token, streambox_refresh y streambox_device en Set-Cookie"),
            @ApiResponse(responseCode = "400", description = "Los datos proporcionados no son válidos "
                    + "(VALIDATION_ERROR: email vacío, con formato incorrecto o de más de 100 caracteres, "
                    + "contraseña vacía o de más de 1024 caracteres; MALFORMED_REQUEST: un campo que no "
                    + "es texto, p. ej. la contraseña como número). No "
                    + "gasta intento de la cuenta. En el login no se aplica la política de longitud del "
                    + "registro: las cuentas antiguas siguen pudiendo entrar. Con el CAPTCHA activado "
                    + "(GET /api/auth/captcha): CAPTCHA_REQUIRED si este intento necesita captchaToken y no "
                    + "lo trae (por defecto, desde 3 fallos en el contador de la cuenta, de 10 logins fallidos desde "
                    + "esta IP o de 100 en toda la aplicación en 15 minutos; solo un navegador con una "
                    + "cookie streambox_device válida queda libre de las dos últimas y lo ve únicamente por "
                    + "los fallos de su propio contador), y "
                    + "CAPTCHA_INVALID si el token no vale (falso, caducado, ya usado, de otro dominio o de "
                    + "otro formulario). Ninguno de los dos gasta intento ni comprueba la contraseña, y son "
                    + "iguales exista o no el email. Si no hace falta, captchaToken se ignora"),
            @ApiResponse(responseCode = "401", description = "Credenciales incorrectas (código "
                    + "INVALID_CREDENTIALS, mensaje «Email o contraseña incorrectos»). El cuerpo incluye "
                    + "remainingAttempts: intentos que le quedan a la cuenta ya descontado este fallo "
                    + "(siempre 1 o más); si el siguiente intento también falla y era el último, la "
                    + "cuenta se bloquea y se responde 429 ACCOUNT_LOCKED. Desde una misma IP de origen es idéntico "
                    + "exista o no el email, y esté o no confirmado su correo. Una cuenta que aún no ha "
                    + "confirmado su correo recibe esta misma respuesta aunque la contraseña sea correcta, y "
                    + "cuenta como intento fallido: si no, registrarse con un email ajeno y entrar con la "
                    + "contraseña elegida revelaría si ese email ya tenía cuenta. El cliente puede ofrecer "
                    + "pedir otro enlace con POST /api/auth/email-verification/resend"),
            @ApiResponse(responseCode = "429", description = "Demasiados intentos; la cabecera Retry-After "
                    + "indica los segundos que hay que esperar. Código ACCOUNT_LOCKED: la cuenta está "
                    + "bloqueada por logins fallidos (lo devuelve el fallo que agota los intentos y "
                    + "cualquier intento durante el bloqueo, aunque la contraseña sea correcta; el mensaje "
                    + "dice cuántos minutos dura; no se aplica a un navegador con una cookie streambox_device "
                    + "válida para la cuenta ni a una IP desde la que el titular ya inició "
                    + "sesión con éxito, que tienen su propio contador con los mismos límites). "
                    + "Código RATE_LIMIT_EXCEEDED: demasiadas peticiones de "
                    + "login desde esta IP"),
            @ApiResponse(responseCode = "503", description = "Código CAPTCHA_UNAVAILABLE: el intento "
                    + "necesitaba CAPTCHA y no se ha podido comprobar con Cloudflare (no responde o devuelve "
                    + "un error). No se ha comprobado la contraseña ni se ha gastado intento; reintentar "
                    + "más tarde con un token nuevo")
    })
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Parameter(name = AuthCookieService.DEVICE_COOKIE_NAME, in = ParameterIn.COOKIE, required = false,
            schema = @Schema(type = "string"),
            description = "Cookie de dispositivo (HttpOnly streambox_device que fija un login "
                    + "correcto; el navegador la envía sola). Opcional: si falta o no vale se ignora. Si llegan "
                    + "varias con ese nombre, vale la primera que sea válida para la cuenta (se miran como mucho "
                    + "las " + DeviceCookieService.MAX_CANDIDATES + " primeras)")
    public void login(@Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest, HttpServletResponse response) {

        List<String> deviceCookies = RequestCookies.values(
                httpRequest, AuthCookieService.DEVICE_COOKIE_NAME, DeviceCookieService.MAX_CANDIDATES);
        // getRemoteAddr() y no X-Forwarded-For: en prod la cabecera solo la
        // aplica Spring (forward-headers-strategy=native) y no se puede falsificar.
        SessionTokens tokens = authenticationService.login(request.getEmail(), request.getPassword(),
                httpRequest.getRemoteAddr(), deviceCookies, request.getCaptchaToken());
        response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.sessionCookie(tokens.accessToken()));
        response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.refreshCookie(tokens.refreshToken()));
        if (tokens.deviceToken() != null) {
            response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.deviceCookie(tokens.deviceToken()));
        }
    }

    /**
     * Renueva la sesión: con el refresh token de la cookie, entrega un JWT de
     * acceso nuevo y rota el refresh token.
     *
     * <p>
     * Si el refresh token no sirve, borra las dos cookies (el navegador no
     * tiene nada que reintentar) y relanza la excepción, que
     * {@code GlobalExceptionHandler} convierte en el 401 {@code SESSION_EXPIRED}.
     * </p>
     *
     * <p>
     * La cookie se lee sin decodificar ({@link RequestCookies#first}, ver
     * {@link #login}): un valor con un {@code %} mal formado es un token que no
     * existe (401), no un 500. Si llegan varias, solo cuenta la primera, la
     * misma que mira {@code RateLimitingFilter}: probar varias podría
     * presentar un refresh token ya rotado y disparar la detección de
     * reutilización, que revoca la sesión entera.
     * </p>
     *
     * @param httpRequest petición HTTP, de la que se lee la cookie {@code streambox_refresh}
     * @param response    respuesta en la que se añaden los {@code Set-Cookie}
     */
    @PostMapping("/refresh")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Renueva la sesión", description = "Entrega un JWT de acceso nuevo (cookie "
            + "streambox_token) a partir del refresh token de la cookie streambox_refresh, sin pedir la "
            + "contraseña. Sin cuerpo. Solo lee la cookie streambox_refresh: ignora streambox_token y la "
            + "cabecera Authorization. Exige la cabecera X-Requested-With: StreamBox (defensa CSRF). Cada "
            + "uso rota el refresh token: el viejo queda revocado y llega uno nuevo en Set-Cookie (vida de 7 "
            + "días, sin pasar de 30 días desde el login). Reutilizar un refresh token ya rotado se trata "
            + "como un robo y revoca la sesión entera (también el token nuevo), salvo en los 10 segundos "
            + "siguientes a la rotación: así dos pestañas que renuevan a la vez no se cierran la sesión; la "
            + "segunda recibe solo el JWT nuevo, sin Set-Cookie de streambox_refresh, porque el navegador ya "
            + "tiene el sucesor.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Sesión renovada; sin cuerpo. Set-Cookie con "
                    + "streambox_token y, salvo en la gracia de un refresh simultáneo, con el streambox_refresh "
                    + "nuevo"),
            @ApiResponse(responseCode = "401", description = "Código SESSION_EXPIRED: el refresh token falta, "
                    + "no existe, ha caducado (él o su sesión de 30 días), está revocado (logout) o se ha "
                    + "reutilizado (y entonces se revoca toda la sesión), o la cuenta está pendiente de confirmar "
                    + "su correo (y entonces se revocan todas sus sesiones). Mismo cuerpo en todos los casos. La "
                    + "respuesta borra las dos cookies: hay que volver a iniciar sesión"),
            @ApiResponse(responseCode = "403", description = "Código CSRF_REJECTED: falta la cabecera "
                    + "X-Requested-With: StreamBox. No se mira el refresh token ni se gasta el límite por IP"),
            @ApiResponse(responseCode = "429", description = "Código RATE_LIMIT_EXCEEDED: demasiadas "
                    + "renovaciones desde esta IP (30 por minuto por defecto); la cabecera Retry-After indica "
                    + "los segundos que hay que esperar. Solo cuentan las peticiones con la cabecera "
                    + "X-Requested-With y con la cookie streambox_refresh: sin cookie (visita sin sesión) la "
                    + "respuesta es siempre el 401 SESSION_EXPIRED")
    })
    @Parameter(name = AuthCookieService.REFRESH_COOKIE_NAME, in = ParameterIn.COOKIE, required = false,
            schema = @Schema(type = "string"),
            description = "Refresh token (cookie HttpOnly streambox_refresh que fija el login; "
                    + "el navegador la envía solo)")
    public void refresh(HttpServletRequest httpRequest, HttpServletResponse response) {

        String refreshToken = RequestCookies.first(httpRequest, AuthCookieService.REFRESH_COOKIE_NAME);
        SessionTokens tokens;
        try {
            // Sin cookie (cada visita anónima: JavaScript no sabe si la cookie
            // HttpOnly existe) o con un valor que no puede ser un token propio:
            // el mismo 401 que cualquier otro fallo, pero sin abrir la
            // transacción del servicio (no gasta una conexión del pool). El
            // límite por IP tampoco cuenta las peticiones sin cookie (ver
            // RateLimitingFilter); las de valor mal formado sí.
            if (!RefreshTokenService.hasTokenFormat(refreshToken)) {
                throw new SessionExpiredException();
            }
            tokens = refreshTokenService.refresh(refreshToken);
        } catch (SessionExpiredException e) {
            response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.clearingCookie());
            response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.clearingRefreshCookie());
            throw e;
        }
        response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.sessionCookie(tokens.accessToken()));
        if (tokens.refreshToken() != null) {
            response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.refreshCookie(tokens.refreshToken()));
        }
    }

    /**
     * Cierra la sesión: revoca la familia del refresh token y borra las dos
     * cookies.
     *
     * <p>
     * Primero se revoca y después se borran las cookies: si la base de datos
     * falla, la respuesta es un 500 <em>sin</em> borrar las cookies, y el
     * frontend puede reintentar el logout en lugar de dar por cerrada una
     * sesión que en el servidor sigue viva.
     * </p>
     *
     * <p>
     * Exige {@code X-Requested-With: StreamBox} como el refresh (lo comprueba
     * {@code JwtAuthenticationFilter} antes de llegar aquí, también con
     * {@code Authorization: Bearer}): sin ella, un formulario de otra web no
     * revocaría nada (SameSite=Strict no envía las cookies), pero los
     * {@code Set-Cookie} de su respuesta sí borrarían la sesión de la víctima.
     * El 403 {@code CSRF_REJECTED} no toca la base de datos ni las cookies.
     * </p>
     *
     * <p>
     * La cookie se lee sin decodificar y solo la primera, como en el refresh:
     * un valor mal formado no revoca nada y la respuesta es el 204 de siempre.
     * </p>
     *
     * @param httpRequest petición HTTP, de la que se lee la cookie {@code streambox_refresh}
     * @param response    respuesta en la que se añaden los {@code Set-Cookie}
     */
    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Operation(summary = "Cierra sesión", description = "Revoca en el servidor la sesión del refresh token de "
            + "la cookie streambox_refresh (sus tokens dejan de servir para renovar) y borra las cookies "
            + "streambox_token y streambox_refresh (Set-Cookie con Max-Age=0). Es público e idempotente: "
            + "responde 204 haya o no sesión, y con un refresh token desconocido o ya revocado. Exige la "
            + "cabecera X-Requested-With: StreamBox (defensa CSRF, también con Authorization: Bearer): sin "
            + "ella otra web podría borrar las cookies de la víctima. No borra la cookie de dispositivo "
            + "streambox_device: no abre sesión y protege el siguiente login de este navegador frente al "
            + "bloqueo de la cuenta. El logout no revoca el JWT de "
            + "acceso: una copia seguiría valiendo hasta su caducidad (como mucho 15 minutos por defecto), "
            + "pero ya no se podría renovar. Para anularlo también, usa POST /api/auth/logout-all.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Sesión revocada (si la había) y cookies borradas"),
            @ApiResponse(responseCode = "403", description = "Código CSRF_REJECTED: falta la cabecera "
                    + "X-Requested-With: StreamBox. No se revoca nada ni se borran las cookies: la sesión "
                    + "sigue abierta"),
            @ApiResponse(responseCode = "500", description = "Código INTERNAL_ERROR: no se ha podido revocar "
                    + "la sesión (por ejemplo, la base de datos no responde). No se borran las cookies: la "
                    + "sesión sigue viva en el servidor y el cliente debe reintentar el logout en lugar de "
                    + "darla por cerrada")
    })
    @Parameter(name = AuthCookieService.REFRESH_COOKIE_NAME, in = ParameterIn.COOKIE, required = false,
            schema = @Schema(type = "string"),
            description = "Refresh token de la sesión que se cierra (cookie HttpOnly "
                    + "streambox_refresh); opcional")
    public void logout(HttpServletRequest httpRequest, HttpServletResponse response) {

        String refreshToken = RequestCookies.first(httpRequest, AuthCookieService.REFRESH_COOKIE_NAME);
        refreshTokenService.revokeFamilyOf(refreshToken);
        response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.clearingCookie());
        response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.clearingRefreshCookie());
    }

    /**
     * Cierra la sesión en todos los dispositivos: revoca todas las familias de
     * refresh tokens del usuario, también la de esta petición, y borra las dos
     * cookies.
     *
     * <p>
     * A diferencia del logout, <b>exige estar autenticado</b> (regla en
     * {@code SecurityConfig}): necesita saber de quién son las sesiones, y lo
     * toma del token ({@link AuthenticatedUser}), nunca del cliente. Por eso no
     * necesita la regla especial de la cabecera CSRF del logout: por cookie,
     * {@code JwtAuthenticationFilter} exige {@code X-Requested-With} como en
     * cualquier petición no segura; un formulario de otra web no lleva la
     * cookie ({@code SameSite=Strict}), recibe un 401 antes de llegar aquí y su
     * respuesta no borra nada. Con {@code Authorization: Bearer} no hace falta
     * la cabecera (el navegador no adjunta el Bearer solo).
     * </p>
     *
     * <p>
     * Como en el logout, primero se revoca y después se borran las cookies: si
     * la base de datos falla, 500 sin tocar las cookies, y el cliente puede
     * reintentar.
     * </p>
     *
     * @param principal usuario autenticado de la petición
     * @param response  respuesta en la que se añaden los {@code Set-Cookie} de borrado
     */
    @PostMapping("/logout-all")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @SecurityRequirement(name = "bearerAuth")
    @Operation(summary = "Cierra sesión en todos los dispositivos", description = "Revoca todas las sesiones "
            + "de la cuenta autenticada, incluida la actual: ningún refresh token suyo vuelve a servir para "
            + "renovar. Borra las cookies streambox_token y streambox_refresh de esta petición (Set-Cookie con "
            + "Max-Age=0). Sin cuerpo. Los JWT de acceso ya emitidos a la cuenta, en cualquier dispositivo, "
            + "dejan de valer al momento (401). Además, ninguna IP de la cuenta sigue librándose del bloqueo "
            + "por intentos fallidos del login, y las cookies streambox_device de la cuenta dejan de valer en "
            + "todos los navegadores (no se borran: se ignoran hasta el siguiente login correcto).")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Todas las sesiones revocadas y cookies borradas"),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado (no se revoca ni "
                    + "se borra nada)"),
            @ApiResponse(responseCode = "500", description = "Código INTERNAL_ERROR: no se han podido revocar "
                    + "las sesiones (por ejemplo, la base de datos no responde). No se borran las cookies: el "
                    + "cliente debe reintentar en lugar de dar las sesiones por cerradas")
    })
    public void logoutAll(@AuthenticationPrincipal AuthenticatedUser principal, HttpServletResponse response) {

        // Sube token_version: anula también todas las cookies de dispositivo
        // de la cuenta (DeviceCookieService), sin borrarlas ni guardar nada.
        refreshTokenService.revokeAllSessions(principal.id());
        // Después de revocar (si falla, 500 y no se olvida nada). Sin re-registrar
        // la IP: esta petición no prueba la contraseña (ver LoginAttemptService).
        loginAttemptService.forgetKnownIps(principal.email());
        response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.clearingCookie());
        response.addHeader(HttpHeaders.SET_COOKIE, authCookieService.clearingRefreshCookie());
    }
}
