package com.emilio.streambox.security.ratelimit;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import com.emilio.streambox.entity.Genre;
import com.emilio.streambox.entity.Movie;
import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.repository.GenreRepository;
import com.emilio.streambox.repository.MovieRepository;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.AuthCookieService;
import com.emilio.streambox.security.JwtAuthenticationFilter;
import com.emilio.streambox.security.JwtService;
import com.emilio.streambox.support.AdjustableClock;

import jakarta.servlet.Filter;
import jakarta.servlet.http.Cookie;

/**
 * Tests de integración del límite de escrituras personales por usuario
 * ({@link UserWriteRateLimitingFilter}) con la cadena real de Spring Security:
 * lo que el test unitario no puede comprobar (la posición tras el filtro JWT,
 * que una escritura sin la cabecera CSRF o sin sesión no gasta y que el 429 no
 * llega al controlador).
 *
 * <p>
 * El límite se baja a {@value #LIMIT} escrituras por minuto. Los contadores
 * viven en memoria durante todo el contexto, así que cada test crea su propio
 * usuario (la clave es el id, que nunca se repite aunque la transacción se
 * deshaga). El reloj de la aplicación se sustituye por uno parado que solo
 * avanza a mano, para probar la ventana sin esperas.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
@TestPropertySource(properties = {
        "streambox.security.rate-limit.user-writes.max-requests=" + UserWriteRateLimitingIntegrationTest.LIMIT,
        "streambox.security.rate-limit.user-writes.window=1m",
        "streambox.security.rate-limit.lockout.max-failures=" + UserWriteRateLimitingIntegrationTest.PASSWORD_FAILURES
})
class UserWriteRateLimitingIntegrationTest {

    static final int LIMIT = 3;

    /**
     * Fallos permitidos con la contraseña actual ({@code PasswordChangeAttemptService},
     * que usa los límites del bloqueo del login). Mayor que {@link #LIMIT} a
     * propósito: si el cambio de contraseña contara en el límite general, el
     * intento nº {@value #LIMIT}+1 daría ya 429 y los tests lo notarían.
     */
    static final int PASSWORD_FAILURES = LIMIT + 2;

    private static final String WRONG_PASSWORD = "No-Es-Mi-Contraseña-1";
    private static final String NEW_PASSWORD = "Otra-Clave-Distinta-2026!";

    private static final AdjustableClock CLOCK = new AdjustableClock();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @TestBean
    private Clock clock;

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private MovieRepository movieRepository;
    @Autowired private GenreRepository genreRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtService jwtService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private FilterChainProxy filterChainProxy;

    private Movie movie;

    /** Fábrica del bean {@code clock} que usa {@link TestBean} (mismo nombre que el campo). */
    static Clock clock() {
        return CLOCK;
    }

    @BeforeEach
    void setUp() {
        CLOCK.reset();
        Genre genre = new Genre();
        genre.setName("Límite escrituras " + SEQUENCE.incrementAndGet());
        genre = genreRepository.save(genre);
        Movie m = new Movie();
        m.setTitle("Película del límite");
        m.setDescription("Descripción");
        m.setDuration(100);
        m.setReleaseYear(2000);
        m.setImageUrl("https://example.com/image.jpg");
        m.setGenres(new HashSet<>(List.of(genre)));
        movie = movieRepository.save(m);
    }

    /**
     * La posición que garantiza el resto: justo después del filtro JWT (que
     * deja el usuario y rechaza la escritura sin cabecera CSRF) y antes de la
     * autorización.
     */
    @Test
    void elFiltroVaJustoDespuesDelJwtYAntesDeLaAutorizacion() {
        List<Filter> filters = filterChainProxy.getFilterChains().get(0).getFilters();
        int jwt = indexOf(filters, JwtAuthenticationFilter.class);
        int userWrites = indexOf(filters, UserWriteRateLimitingFilter.class);
        int authorization = indexOf(filters, AuthorizationFilter.class);

        assertTrue(jwt >= 0, filters.toString());
        assertEquals(jwt + 1, userWrites, filters.toString());
        assertTrue(userWrites < authorization, filters.toString());
    }

    /**
     * Caso base: la escritura nº {@value #LIMIT}+1 da 429
     * {@code RATE_LIMIT_EXCEEDED} con {@code Retry-After} y <b>no llega al
     * controlador</b>: la nota guardada sigue siendo la anterior.
     */
    @Test
    void laEscrituraQueSuperaElLimiteDa429YNoCambiaLaNota() throws Exception {
        User user = saveUser();
        String token = bearer(user);
        for (int i = 0; i < LIMIT; i++) {
            rate(token, 1).andExpect(status().isOk());
        }

        rate(token, 5)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.status").value(429));

        assertEquals(1, storedRating(user));
    }

    /**
     * Un único presupuesto para todas las rutas personales, incluida la propia
     * {@code /api/users/me} (el {@code PATCH} del perfil).
     */
    @Test
    void lasRutasPersonalesCompartenPresupuestoIncluidoElPerfil() throws Exception {
        String token = bearer(saveUser());
        mockMvc.perform(put(likePath()).header("Authorization", token))
                .andExpect(status().isNoContent());
        mockMvc.perform(post("/api/users/me/favorites/" + movie.getId()).header("Authorization", token))
                .andExpect(status().isNoContent());
        rate(token, 4).andExpect(status().isOk());

        mockMvc.perform(patch("/api/users/me").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"avatar\":null}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
        mockMvc.perform(delete("/api/users/me/favorites/" + movie.getId()).header("Authorization", token))
                .andExpect(status().isTooManyRequests());
    }

    /** El abuso de un usuario no frena a otro: la clave es el usuario. */
    @Test
    void usuariosDistintosTienenPresupuestosDistintos() throws Exception {
        String abuser = bearer(saveUser());
        String other = bearer(saveUser());
        for (int i = 0; i < LIMIT; i++) {
            like(abuser).andExpect(status().isNoContent());
        }
        like(abuser).andExpect(status().isTooManyRequests());

        for (int i = 0; i < LIMIT; i++) {
            like(other).andExpect(status().isNoContent());
        }
    }

    /** Las lecturas ({@code GET}/{@code HEAD}) no gastan. */
    @Test
    void lasLecturasNoGastan() throws Exception {
        String token = bearer(saveUser());
        for (int i = 0; i < LIMIT * 3; i++) {
            mockMvc.perform(get("/api/users/me").header("Authorization", token)).andExpect(status().isOk());
            mockMvc.perform(head("/api/users/me").header("Authorization", token)).andExpect(status().isOk());
            mockMvc.perform(get("/api/users/me/likes/movies").header("Authorization", token))
                    .andExpect(status().isOk());
        }

        for (int i = 0; i < LIMIT; i++) {
            like(token).andExpect(status().isNoContent());
        }
        like(token).andExpect(status().isTooManyRequests());
    }

    /**
     * Una escritura autenticada por cookie sin {@code X-Requested-With} se
     * corta con 403 {@code CSRF_REJECTED} antes de este filtro y no gasta:
     * una web ajena (que no puede añadir la cabecera) no puede agotar el
     * presupuesto de la víctima ni bloquearle las escrituras.
     */
    @Test
    void unaEscrituraSinCabeceraCsrfNoGasta() throws Exception {
        Cookie session = new Cookie(AuthCookieService.COOKIE_NAME, jwtService.generateToken(saveUser()));
        for (int i = 0; i < LIMIT * 3; i++) {
            mockMvc.perform(put(likePath()).cookie(session))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
        }

        for (int i = 0; i < LIMIT; i++) {
            mockMvc.perform(put(likePath()).cookie(session)
                            .header(JwtAuthenticationFilter.CSRF_HEADER, JwtAuthenticationFilter.CSRF_HEADER_VALUE))
                    .andExpect(status().isNoContent());
        }
        mockMvc.perform(put(likePath()).cookie(session)
                        .header(JwtAuthenticationFilter.CSRF_HEADER, JwtAuthenticationFilter.CSRF_HEADER_VALUE))
                .andExpect(status().isTooManyRequests());
    }

    /**
     * Sin sesión válida (sin token, token basura o token revocado de la propia
     * cuenta) la petición acaba en 401 y no gasta: no hay usuario al que
     * cargarla, y un token robado ya revocado no puede agotar el presupuesto
     * del titular.
     */
    @Test
    void sinSesionValidaNoGasta() throws Exception {
        User user = saveUser();
        String revoked = "Bearer " + jwtService.generateToken(user, user.getTokenVersion() + 1);
        for (int i = 0; i < LIMIT * 2; i++) {
            mockMvc.perform(put(likePath())).andExpect(status().isUnauthorized());
            mockMvc.perform(put(likePath()).header("Authorization", "Bearer basura"))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(put(likePath()).header("Authorization", revoked))
                    .andExpect(status().isUnauthorized());
        }

        String token = bearer(user);
        for (int i = 0; i < LIMIT; i++) {
            like(token).andExpect(status().isNoContent());
        }
        like(token).andExpect(status().isTooManyRequests());
    }

    /**
     * La ruta codificada ({@code /api/users/%6De/...}) llega al mismo
     * controlador y cuenta igual. Se usa {@code URI.create} porque
     * {@code put(String)} volvería a codificar el {@code %}.
     */
    @Test
    void unaRutaCodificadaCuenta() throws Exception {
        String token = bearer(saveUser());
        URI encoded = URI.create("/api/users/%6De/likes/movies/" + movie.getId());
        for (int i = 0; i < LIMIT; i++) {
            mockMvc.perform(put(encoded).header("Authorization", token)).andExpect(status().isNoContent());
        }

        mockMvc.perform(put(encoded).header("Authorization", token)).andExpect(status().isTooManyRequests());
        like(token).andExpect(status().isTooManyRequests());
    }

    /**
     * Las rutas fuera de {@code /api/users/me} no gastan aunque el usuario
     * esté autenticado: el registro ({@code /api/users}, mismo prefijo de
     * texto, con su propio límite por IP) y una escritura del catálogo que la
     * autorización rechaza (403).
     */
    @Test
    void lasRutasFueraDeMeNoGastan() throws Exception {
        String token = bearer(saveUser());
        for (int i = 0; i < LIMIT * 2; i++) {
            int n = SEQUENCE.incrementAndGet();
            mockMvc.perform(post("/api/users").header("Authorization", token)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"username\":\"limreg" + n + "\",\"email\":\"limreg" + n
                                    + "@limite.test\",\"password\":\"Paseo-Por-El-Retiro-2026\"}"))
                    .andExpect(status().isAccepted());
            mockMvc.perform(delete("/api/movies/" + movie.getId()).header("Authorization", token))
                    .andExpect(status().isForbidden());
        }

        for (int i = 0; i < LIMIT; i++) {
            like(token).andExpect(status().isNoContent());
        }
        like(token).andExpect(status().isTooManyRequests());
    }

    /**
     * Las rechazadas no cuentan y, pasada la ventana, se recupera el
     * presupuesto: quien espera lo que dice {@code Retry-After} vuelve a
     * escribir.
     */
    @Test
    void trasLaVentanaSeRecupera() throws Exception {
        User user = saveUser();
        String token = bearer(user);
        for (int i = 0; i < LIMIT; i++) {
            rate(token, 2).andExpect(status().isOk());
        }
        String retryAfter = rate(token, 5).andExpect(status().isTooManyRequests())
                .andReturn().getResponse().getHeader("Retry-After");
        assertEquals("60", retryAfter);
        rate(token, 5).andExpect(status().isTooManyRequests());

        CLOCK.advance(Duration.ofMinutes(1));

        rate(token, 5).andExpect(status().isOk());
        assertEquals(5, storedRating(user));
    }

    /**
     * Con el presupuesto agotado, {@code PUT /api/users/me/password} (también
     * la variante codificada) llega al controlador: responde 400
     * {@code CURRENT_PASSWORD_INCORRECT}, no el 429 del límite general. Así
     * una sesión robada no puede dejar al titular sin cambiar la contraseña.
     * El {@code PATCH} del perfil sí sigue frenado.
     */
    @Test
    void conElPresupuestoAgotadoElCambioDeContrasenaLlegaAlControlador() throws Exception {
        String token = bearer(saveUser());
        for (int i = 0; i < LIMIT; i++) {
            like(token).andExpect(status().isNoContent());
        }
        like(token).andExpect(status().isTooManyRequests());

        changePassword(token, "/api/users/me/password")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INCORRECT"));
        changePassword(token, "/api/users/%6De/password")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INCORRECT"));

        mockMvc.perform(patch("/api/users/me").header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"avatar\":null}"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }

    /**
     * El cambio de contraseña no gasta el presupuesto general (ni por la ruta
     * normal ni por la codificada), y su propio límite de fallos
     * ({@code PasswordChangeAttemptService}) sigue funcionando igual: tras
     * {@value #PASSWORD_FAILURES} fallos, 429 con su mensaje. Ese 429 tampoco
     * gasta: después, el usuario conserva sus {@value #LIMIT} escrituras.
     */
    @Test
    void elCambioDeContrasenaNoGastaYConservaSuPropioLimite() throws Exception {
        String token = bearer(saveUser());
        for (int i = 0; i < PASSWORD_FAILURES; i++) {
            String path = i % 2 == 0 ? "/api/users/me/password" : "/api/users/%6De/password";
            changePassword(token, path)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INCORRECT"));
        }

        changePassword(token, "/api/users/me/password")
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.message").value(containsString("contraseña actual")));

        for (int i = 0; i < LIMIT; i++) {
            like(token).andExpect(status().isNoContent());
        }
        like(token).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(containsString("Demasiadas peticiones")));
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    /**
     * Intento de cambio de contraseña con la actual incorrecta. Se usa
     * {@code URI.create} para que la ruta codificada llegue tal cual.
     */
    private ResultActions changePassword(String token, String rawPath) throws Exception {
        return mockMvc.perform(put(URI.create(rawPath))
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"currentPassword\":\"" + WRONG_PASSWORD + "\",\"newPassword\":\""
                        + NEW_PASSWORD + "\"}"));
    }

    private ResultActions rate(String token, int rating) throws Exception {
        return mockMvc.perform(put("/api/users/me/ratings/movies/" + movie.getId())
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":" + rating + "}"));
    }

    private ResultActions like(String token) throws Exception {
        MockHttpServletRequestBuilder request = put(likePath()).header("Authorization", token);
        return mockMvc.perform(request);
    }

    private String likePath() {
        return "/api/users/me/likes/movies/" + movie.getId();
    }

    private Integer storedRating(User user) {
        return jdbc.queryForObject(
                "SELECT rating FROM user_movie_ratings WHERE user_id = ? AND movie_id = ?",
                Integer.class, user.getId(), movie.getId());
    }

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }

    /** Usuario propio de cada test (los contadores sobreviven entre tests). */
    private User saveUser() {
        String name = "limesc" + SEQUENCE.incrementAndGet();
        User user = new User();
        user.setEmailVerifiedAt(Instant.now());
        user.setUsername(name);
        user.setEmail(name + "@limite.test");
        user.setPassword(passwordEncoder.encode("password123"));
        user.setRole(Role.USER);
        return userRepository.save(user);
    }

    private static int indexOf(List<Filter> filters, Class<?> type) {
        for (int i = 0; i < filters.size(); i++) {
            if (type.isInstance(filters.get(i))) {
                return i;
            }
        }
        return -1;
    }
}
