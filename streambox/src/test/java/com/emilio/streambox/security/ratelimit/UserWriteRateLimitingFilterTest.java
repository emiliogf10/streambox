package com.emilio.streambox.security.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;

import com.emilio.streambox.entity.Role;
import com.emilio.streambox.security.AuthenticatedUser;
import com.emilio.streambox.security.SecurityErrorResponseWriter;
import com.emilio.streambox.security.ratelimit.SlidingWindowCounterTest.MutableClock;

import tools.jackson.databind.json.JsonMapper;

/**
 * Tests unitarios de {@link UserWriteRateLimitingFilter}: qué peticiones
 * cuentan como escrituras personales y cómo se reparte el presupuesto.
 *
 * <p>
 * Se llama al filtro directamente, con el usuario puesto a mano en el
 * {@code SecurityContext} (lo que en la aplicación hace
 * {@code JwtAuthenticationFilter} justo antes), y con un reloj que se adelanta
 * a voluntad para probar la ventana sin esperas. El límite es de
 * {@value #LIMIT} escrituras por minuto. Lo que depende de la cadena real
 * (posición tras el JWT, CSRF, 401) lo prueba
 * {@code UserWriteRateLimitingIntegrationTest}.
 * </p>
 */
class UserWriteRateLimitingFilterTest {

    private static final int LIMIT = 2;

    private final MutableClock clock = new MutableClock();

    private final UserWriteRateLimitingFilter filter = new UserWriteRateLimitingFilter(
            new RateLimitProperties(
                    rule(), rule(), rule(), rule(), rule(), rule(), rule(),
                    new RateLimitProperties.Rule(LIMIT, Duration.ofMinutes(1)),
                    rule(),
                    new RateLimitProperties.Lockout(5, Duration.ofMinutes(15), 5, Duration.ofDays(30)),
                    100_000),
            clock,
            new SecurityErrorResponseWriter(new JsonMapper()),
            PathPatternRequestMatcher.withDefaults());

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    /**
     * Caso base: la escritura nº {@value #LIMIT}+1 de un usuario se rechaza
     * con 429, {@code Retry-After} y {@code RATE_LIMIT_EXCEEDED}, y no sigue la
     * cadena (no llega al controlador).
     */
    @Test
    void laEscrituraQueSuperaElLimiteSeRechazaSinSeguirLaCadena() throws Exception {
        authenticate(1L);
        assertPassed(request("PUT", "/api/users/me/ratings/movies/7"));
        assertPassed(request("PUT", "/api/users/me/ratings/movies/7"));

        MockHttpServletResponse response = assertRejected(request("PUT", "/api/users/me/ratings/movies/7"));

        long retryAfter = Long.parseLong(response.getHeader("Retry-After"));
        assertTrue(retryAfter >= 1 && retryAfter <= 60, "Retry-After dentro de la ventana: " + retryAfter);
        assertTrue(response.getContentAsString().contains("\"status\":429"));
    }

    /**
     * Un único contador para todas las rutas personales: repartir el abuso
     * entre valoraciones, «me gusta», favoritos, perfil... no multiplica el
     * presupuesto. Incluye la propia {@code /api/users/me} (el {@code PATCH}
     * del perfil), que el patrón {@code /api/users/me/**} también cubre.
     */
    @Test
    void todasLasRutasPersonalesCompartenElMismoContador() throws Exception {
        authenticate(2L);
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertPassed(request("POST", "/api/users/me/favorites/series/3"));

        assertRejected(request("PATCH", "/api/users/me"));
        assertRejected(request("DELETE", "/api/users/me/continue-watching/movies/1"));
        assertRejected(request("PUT", "/api/users/me/genres"));
        assertRejected(request("PUT", "/api/users/me/progress/episodes/9"));
    }

    /**
     * La ruta se reconoce decodificada y sin parámetros de matriz, como en las
     * reglas de autorización y en Spring MVC: {@code /api/users/%6De/...} llega
     * al mismo controlador y, si no contara, saltarse el límite sería trivial.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "/api/users/%6De/likes/movies/1", "/api/users/%6D%65", "/%61pi/users/me/ratings/movies/1",
            "/api/users/me;jsessionid=abc", "/api/users;v=1/me/likes/movies/1"
    })
    void lasVariantesCodificadasDeLaRutaCuentan(String rawPath) throws Exception {
        authenticate(3L);
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertPassed(request("PUT", rawPath));

        assertRejected(request("PUT", "/api/users/me/likes/movies/1"));
    }

    /**
     * Las lecturas no gastan: el perfil, las listas y las recomendaciones se
     * piden muchas veces al navegar. Solo se limitan las escrituras.
     */
    @ParameterizedTest
    @ValueSource(strings = { "GET", "HEAD", "OPTIONS", "TRACE" })
    void losMetodosSegurosNoGastan(String method) throws Exception {
        authenticate(4L);
        for (int i = 0; i < LIMIT * 5; i++) {
            assertPassed(request(method, "/api/users/me/likes"));
        }

        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertPassed(request("PUT", "/api/users/me/likes/movies/2"));
        assertRejected(request("PUT", "/api/users/me/likes/movies/3"));
    }

    /**
     * Cualquier método que no sea de lectura cuenta, también uno que hoy no
     * atiende ningún controlador: contar de más algo que solo gasta el propio
     * usuario no perjudica a nadie, y un método nuevo nace limitado.
     */
    @ParameterizedTest
    @ValueSource(strings = { "POST", "PUT", "PATCH", "DELETE", "PROPFIND" })
    void cualquierMetodoNoSeguroCuenta(String method) throws Exception {
        authenticate(5L);
        assertPassed(request(method, "/api/users/me/favorites/1"));
        assertPassed(request(method, "/api/users/me/favorites/1"));

        assertRejected(request(method, "/api/users/me/favorites/1"));
    }

    /**
     * Rutas fuera de {@code /api/users/me}: no gastan aunque el usuario esté
     * autenticado. El registro ({@code /api/users}) y la recuperación tienen
     * su propio límite por IP; «cerrar sesión en todos los dispositivos» debe
     * seguir disponible aunque el presupuesto esté agotado (es la salida del
     * titular si le roban la sesión). {@code /api/users/meh} y las mayúsculas
     * no son la misma ruta (Spring MVC tampoco las enruta ahí).
     */
    @ParameterizedTest
    @CsvSource({
            "POST, /api/users",
            "POST, /api/auth/logout-all",
            "POST, /api/auth/logout",
            "POST, /api/auth/refresh",
            "PUT, /api/movies/1",
            "DELETE, /api/series/1",
            "PUT, /api/users/meh",
            "PUT, /api/users/Me/likes/movies/1",
            "PUT, /api/admin/users/me"
    })
    void lasRutasFueraDeMeNoGastan(String method, String rawPath) throws Exception {
        authenticate(6L);
        for (int i = 0; i < LIMIT * 3; i++) {
            assertPassed(request(method, rawPath));
        }

        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
    }

    /** Con el presupuesto agotado, logout-all sigue pasando (ver el test anterior). */
    @Test
    void conElPresupuestoAgotadoLogoutAllSiguePasando() throws Exception {
        authenticate(7L);
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertRejected(request("PUT", "/api/users/me/likes/movies/1"));

        assertPassed(request("POST", "/api/auth/logout-all"));
    }

    /**
     * El {@code PUT} del cambio de contraseña no cuenta, en ninguna de las
     * formas en que llega a {@code PasswordController}: con el presupuesto
     * agotado sigue pasando (una sesión robada no puede bloquear al titular
     * el cambio de contraseña) y, con presupuesto, no lo gasta.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "/api/users/me/password", "/api/users/%6De/password", "/api/users/me/%70assword",
            "/%61pi/users/me/password", "/api/users/me/password;jsessionid=abc",
            "/api/users;v=1/me/password"
    })
    void elPutDeLaContrasenaNiCuentaNiSeFrena(String rawPath) throws Exception {
        authenticate(11L);
        for (int i = 0; i < LIMIT * 3; i++) {
            assertPassed(request("PUT", rawPath));
        }
        // No ha gastado: el presupuesto entero sigue ahí.
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertPassed(request("PATCH", "/api/users/me"));
        assertRejected(request("PUT", "/api/users/me/likes/movies/1"));

        // Agotado: el cambio de contraseña sigue pasando; el perfil, no.
        assertPassed(request("PUT", rawPath));
        assertRejected(request("PATCH", "/api/users/me"));
    }

    /**
     * Solo se excluye el {@code PUT} en esa ruta exacta: cualquier otro
     * método sobre ella y las rutas que solo se le parecen siguen contando.
     */
    @ParameterizedTest
    @CsvSource({
            "POST, /api/users/me/password",
            "PATCH, /api/users/me/password",
            "DELETE, /api/users/me/password",
            "PUT, /api/users/me/password/x",
            "PUT, /api/users/me/passwords",
            "PUT, /api/users/me/Password"
    })
    void loQueSoloSeAsemejaAlCambioDeContrasenaCuenta(String method, String rawPath) throws Exception {
        authenticate(12L);
        assertPassed(request(method, rawPath));
        assertPassed(request(method, rawPath));

        assertRejected(request(method, rawPath));
        assertRejected(request("PUT", "/api/users/me/likes/movies/1"));
    }

    /** Cada usuario tiene su propio presupuesto: el abuso de uno no frena a otro. */
    @Test
    void cadaUsuarioTieneSuPropioPresupuesto() throws Exception {
        authenticate(8L);
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertRejected(request("PUT", "/api/users/me/likes/movies/1"));

        authenticate(9L);
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
    }

    /**
     * Sin usuario autenticado (sin contexto, o anónimo como lo deja
     * {@code AnonymousAuthenticationFilter}) la petición pasa sin contar: no
     * hay a quién cargarla y la autorización responderá 401.
     */
    @Test
    void sinUsuarioAutenticadoPasaSinContar() throws Exception {
        for (int i = 0; i < LIMIT * 3; i++) {
            assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        }
        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "clave", "anonymousUser", List.of(new SimpleGrantedAuthority("ROLE_ANONYMOUS"))));
        for (int i = 0; i < LIMIT * 3; i++) {
            assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        }
    }

    /**
     * Las rechazadas no cuentan y la ventana desliza: quien espera lo que dice
     * {@code Retry-After} recupera el acceso, aunque haya seguido insistiendo.
     */
    @Test
    void trasLaVentanaSeRecuperaElPresupuesto() throws Exception {
        authenticate(10L);
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        clock.advance(Duration.ofSeconds(30));
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        MockHttpServletResponse rejected = assertRejected(request("PUT", "/api/users/me/likes/movies/1"));
        // La más antigua caduca 30 s después: eso es lo que hay que esperar.
        assertEquals("30", rejected.getHeader("Retry-After"));
        for (int i = 0; i < 5; i++) {
            assertRejected(request("PUT", "/api/users/me/likes/movies/1"));
        }

        clock.advance(Duration.ofSeconds(30));
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertRejected(request("PUT", "/api/users/me/likes/movies/1"));

        clock.advance(Duration.ofMinutes(1));
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
        assertPassed(request("PUT", "/api/users/me/likes/movies/1"));
    }

    private static RateLimitProperties.Rule rule() {
        return new RateLimitProperties.Rule(1, Duration.ofMinutes(1));
    }

    /** Deja en el contexto al usuario, como haría {@code JwtAuthenticationFilter}. */
    private static void authenticate(long userId) {
        AuthenticatedUser user = new AuthenticatedUser(userId, "u" + userId + "@test.com", Role.USER);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                user, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
    }

    /** Petición con la ruta tal cual llega al contenedor (sin volver a codificarla). */
    private static MockHttpServletRequest request(String method, String rawPath) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, rawPath);
        request.setRemoteAddr("192.0.2.20");
        request.setContentType("application/json");
        return request;
    }

    private void assertPassed(MockHttpServletRequest request) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chain);

        assertNotNull(chain.getRequest(),
                "La petición debía continuar: " + request.getMethod() + " " + request.getRequestURI());
        assertEquals(200, response.getStatus());
    }

    private MockHttpServletResponse assertRejected(MockHttpServletRequest request) throws Exception {
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, chain);

        assertNull(chain.getRequest(),
                "La petición no debía continuar: " + request.getMethod() + " " + request.getRequestURI());
        assertEquals(429, response.getStatus());
        assertNotNull(response.getHeader("Retry-After"));
        assertTrue(response.getContentAsString().contains("RATE_LIMIT_EXCEEDED"));
        return response;
    }
}
