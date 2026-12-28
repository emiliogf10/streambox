package com.emilio.streambox.security.ratelimit;

import java.io.IOException;
import java.time.Clock;

import org.springframework.http.HttpMethod;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

import com.emilio.streambox.security.AuthenticatedUser;
import com.emilio.streambox.security.JwtAuthenticationFilter;
import com.emilio.streambox.security.SecurityConfig;
import com.emilio.streambox.security.SecurityErrorResponseWriter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Limita cuántas escrituras personales puede hacer <b>cada usuario
 * autenticado</b> por unidad de tiempo: todo lo que cuelga de
 * {@value #ME_PATH} ({@code PATCH /api/users/me}, las valoraciones, los «me
 * gusta», el progreso, los favoritos, «Seguir viendo» y los géneros
 * favoritos), <b>salvo el cambio de contraseña</b>
 * ({@code PUT} {@value SecurityConfig#PASSWORD_PATH}; ver «La excepción: el
 * cambio de contraseña»).
 *
 * <h2>Por qué hace falta</h2>
 * <p>
 * Esas rutas escriben en la base de datos y, sin límite, una cuenta (o una
 * sesión robada) podía lanzar miles por segundo: p. ej. alternar una
 * valoración entre 1 y 5 sin parar genera una fila muerta en cada
 * {@code UPDATE} (la nota forma parte del índice {@code (título, rating)}), y
 * el progreso, los favoritos o los «me gusta» llenan igual el registro de
 * escritura de PostgreSQL. El límite por defecto
 * ({@code streambox.security.rate-limit.user-writes}, 60 por minuto) no lo nota
 * nadie que use la aplicación: el reproductor guarda el progreso cada 15
 * segundos (4 por minuto) y una persona no hace 60 acciones por minuto.
 * </p>
 *
 * <h2>Clave: el usuario, no la IP</h2>
 * <p>
 * Con sesión sabemos quién es, así que se cuenta por el id de
 * {@link AuthenticatedUser}: por IP castigaríamos a todos los que comparten
 * una NAT (una oficina, una red móvil) por culpa de uno, y quien abusa con su
 * cuenta no se libra cambiando de IP. Un único contador para todas las rutas:
 * repartir el abuso entre valoraciones, favoritos y progreso no multiplica el
 * presupuesto.
 * </p>
 *
 * <h2>La excepción: el cambio de contraseña</h2>
 * <p>
 * {@code PUT} {@value SecurityConfig#PASSWORD_PATH} no cuenta ni gasta, por
 * tres motivos:
 * </p>
 * <ol>
 * <li><b>Es la defensa del titular.</b> Con un presupuesto compartido, quien
 * tuviera una sesión robada podía agotarlo a base de «me gusta» y dejar al
 * titular sin poder cambiar la contraseña justo cuando más lo necesita.</li>
 * <li><b>Un 429 allí solo habla del cambio de contraseña.</b>
 * {@link PasswordChangeAttemptService} responde también 429
 * {@code RATE_LIMIT_EXCEEDED}, siempre por intentos de cambiar la contraseña;
 * si este filtro pudiera dar el mismo código en la misma ruta por haber dado
 * «me gusta», el aviso del frontend mentiría.</li>
 * <li><b>Tiene sus propios límites, por usuario.</b>
 * {@link PasswordChangeAttemptService} frena los fallos de la contraseña
 * actual (5 cada 15 minutos) y, aparte, <b>todos</b> los intentos sea cual sea
 * su resultado ({@code streambox.security.rate-limit.password-change-attempts},
 * 10 cada 15 minutos, antes de cualquier BCrypt). Este segundo tope hace falta
 * porque el de fallos se vacía con cada acierto: sin él, quien conoce la
 * contraseña actual podía repetir el cambio sin fin (por ejemplo con la nueva
 * igual a la actual, que no cuenta como fallo ni escribe nada) y ocupar la CPU
 * con BCrypt. Es un contador exclusivo de esa ruta, así que lo de arriba sigue
 * valiendo: nada de lo que se gaste aquí afecta al cambio de contraseña, y
 * al revés.</li>
 * </ol>
 * <p>
 * Solo se excluye ese método en esa ruta, reconocida con el mismo constructor
 * de matchers (también {@code /api/users/%6De/password} o con
 * {@code ;jsessionid=...}). Cualquier otro método sobre ella (que ningún
 * controlador atiende) sigue contando.
 * </p>
 *
 * <h2>Qué peticiones cuentan</h2>
 * <ul>
 * <li><b>Solo con usuario autenticado.</b> Sin sesión, con un token no válido,
 * caducado o revocado (versión antigua) o de una cuenta pendiente, la petición
 * pasa sin contar y Spring Security responde 401: no hay a quién cargarla, y
 * así un token robado ya revocado tampoco puede gastar el presupuesto del
 * titular.</li>
 * <li><b>Solo escrituras:</b> todo método salvo {@code GET}, {@code HEAD},
 * {@code OPTIONS} y {@code TRACE}, igual que el criterio de la defensa CSRF de
 * {@link JwtAuthenticationFilter}. Un método raro ({@code PROPFIND}...)
 * también cuenta: lo que se cuenta de más solo lo puede gastar el propio
 * usuario y no perjudica a nadie. Las lecturas quedan fuera.</li>
 * <li><b>La ruta se reconoce con {@link PathPatternRequestMatcher}</b> del
 * mismo constructor que usan las reglas de autorización, nunca comparando
 * {@link HttpServletRequest#getRequestURI()}, que llega sin decodificar:
 * {@code PUT /api/users/%6De/likes/...} llega al controlador de los «me gusta»
 * y debe contar igual (ver «Cómo se reconoce la ruta» en
 * {@link RateLimitingFilter}). El patrón {@code /api/users/me/**} incluye la
 * propia {@code /api/users/me}; no incluye {@code /api/users} (el registro,
 * con su límite por IP) ni rutas como {@code /api/users/meh}.</li>
 * </ul>
 *
 * <h2>Posición en la cadena: justo después de {@link JwtAuthenticationFilter}</h2>
 * <p>
 * Necesita el usuario, que lo deja ese filtro en el {@code SecurityContext}.
 * Y, por ir después, una escritura autenticada por cookie que no trae
 * {@code X-Requested-With: StreamBox} ya se ha cortado con 403
 * {@code CSRF_REJECTED} antes de llegar aquí: otra web no puede añadir esa
 * cabecera sin preflight (y sin CORS el preflight falla), así que no puede
 * hacer que el navegador de la víctima gaste su presupuesto. Va antes de la
 * autorización, pero eso no cambia nada: todas estas rutas son
 * «autenticado», y el usuario ya lo está.
 * </p>
 *
 * <h2>Respuesta y límites conocidos</h2>
 * <p>
 * Al superar el límite responde lo mismo que {@link RateLimitingFilter}: 429
 * {@code RATE_LIMIT_EXCEEDED} con {@code Retry-After}, sin llegar al
 * controlador (no se escribe nada). Las rechazadas no cuentan, así que quien
 * espera lo indicado recupera el acceso. Los contadores viven en memoria
 * ({@link SlidingWindowCounter}, con el mismo tope de claves que el resto):
 * con varias réplicas el límite se multiplica y un reinicio lo pone a cero.
 * </p>
 *
 * <p>
 * Quien tenga una sesión robada puede agotar el presupuesto del titular
 * (valoraciones, favoritos, perfil...) mientras su token siga siendo válido.
 * El titular conserva siempre la salida: ni el cambio de contraseña (excluido,
 * ver arriba) ni «Cerrar sesión en todos los dispositivos»
 * ({@code POST /api/auth/logout-all}, que no cuelga de {@value #ME_PATH})
 * gastan este presupuesto ni se ven frenados por él, y los dos revocan al
 * instante el token del atacante; en menos de una ventana vuelve a tener
 * hueco.
 * </p>
 *
 * <p>
 * No es un {@code @Bean}: Spring Boot registraría cualquier {@code Filter}
 * del contexto también como filtro de servlet. Se crea en
 * {@code SecurityConfig} y solo vive en la cadena de Spring Security.
 * </p>
 */
public class UserWriteRateLimitingFilter extends OncePerRequestFilter {

    /**
     * Raíz de los recursos personales: {@code /api/users/me} y todo lo que
     * cuelga de ella.
     */
    public static final String ME_PATH = "/api/users/me";

    private final RequestMatcher personalRequest;

    /** {@code PUT} del cambio de contraseña: no cuenta (ver el Javadoc de la clase). */
    private final RequestMatcher passwordChange;

    private final RateLimitProperties.Rule rule;
    private final SlidingWindowCounter counter;
    private final SecurityErrorResponseWriter errorWriter;

    /**
     * @param properties  límites configurados (se usan {@code userWrites} y
     *                    {@code maxKeys})
     * @param clock       reloj de la aplicación (en los tests, uno que se
     *                    puede adelantar)
     * @param errorWriter escritor de respuestas de error de seguridad
     * @param matchers    constructor de matchers de rutas; debe ser el mismo
     *                    que usan las reglas de autorización, para reconocer
     *                    las rutas exactamente igual que ellas (decodificadas y
     *                    sin parámetros de matriz)
     */
    public UserWriteRateLimitingFilter(
            RateLimitProperties properties,
            Clock clock,
            SecurityErrorResponseWriter errorWriter,
            PathPatternRequestMatcher.Builder matchers) {

        // "/**" al final también coincide con cero segmentos: cubre la propia
        // /api/users/me (PATCH del perfil) además de todo lo que cuelga de ella.
        this.personalRequest = matchers.matcher(ME_PATH + "/**");
        // Mismo constructor: reconoce la ruta igual que la regla de autorización
        // de SecurityConfig.PASSWORD_PATH y que Spring MVC (decodificada y sin
        // ;jsessionid), así que ninguna variante que llegue al controlador cuenta.
        this.passwordChange = matchers.matcher(HttpMethod.PUT, SecurityConfig.PASSWORD_PATH);
        this.rule = properties.userWrites();
        this.counter = new SlidingWindowCounter(rule.window(), clock, properties.maxKeys());
        this.errorWriter = errorWriter;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        if (!isSafeMethod(request.getMethod()) && personalRequest.matches(request)
                && !passwordChange.matches(request)) {
            Long userId = currentUserId();
            // Sin usuario no se cuenta: la autorización responderá 401.
            if (userId != null) {
                String key = userId.toString();
                if (!counter.tryAcquire(key, rule.maxRequests())) {
                    RateLimitingFilter.reject(errorWriter, request, response, counter.retryAfter(key));
                    return;
                }
            }
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Id del usuario que ha dejado {@link JwtAuthenticationFilter} en el
     * contexto, o {@code null} si la petición no está autenticada (no hay
     * autenticación, es anónima o el principal no es un
     * {@link AuthenticatedUser}).
     */
    private static Long currentUserId() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthenticatedUser user) {
            return user.id();
        }
        return null;
    }

    /**
     * Métodos que no cuentan: los mismos que {@link JwtAuthenticationFilter}
     * considera seguros (no exigen la cabecera CSRF).
     */
    private static boolean isSafeMethod(String method) {
        return "GET".equals(method) || "HEAD".equals(method)
                || "OPTIONS".equals(method) || "TRACE".equals(method);
    }
}
