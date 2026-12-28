package com.emilio.streambox.security.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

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

import jakarta.servlet.http.Cookie;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Revisión de QA del límite de escrituras personales
 * ({@link UserWriteRateLimitingFilter}): casos que los tests del autor no
 * cubren y que buscan una forma de <b>no contar</b> lo que debería contar o de
 * frenar lo que no debería.
 *
 * <ul>
 * <li><b>Coherencia de punta a punta.</b> Se recorren <em>todos</em> los
 * endpoints reales de la aplicación (los del {@code RequestMappingHandlerMapping})
 * y se pregunta a la cadena de filtros real cuáles cuentan; el resultado debe
 * coincidir exactamente con las operaciones que el OpenAPI marca con el 429 del
 * límite. Así un endpoint personal nuevo no puede quedar sin documentar (ni
 * documentado sin contar) aunque nadie se acuerde de la lista escrita a mano de
 * {@code OpenApiUserWriteRateLimitDocumentationIntegrationTest}.</li>
 * <li><b>La salida del titular:</b> con el presupuesto agotado,
 * {@code POST /api/auth/logout-all} sigue funcionando y deja fuera el token
 * del atacante (solo había una prueba unitaria con el filtro aislado).</li>
 * <li><b>Disfraces del método:</b> {@code X-HTTP-Method-Override} y el
 * parámetro {@code _method} no hacen pasar una escritura por lectura ni por el
 * {@code PUT} excluido de la contraseña (Spring no los atiende), un método en
 * minúsculas cuenta y no llega al controlador, y {@code HEAD} sobre una ruta de
 * escritura ni cuenta ni escribe.</li>
 * <li><b>Clave y respuesta:</b> cookie y Bearer del mismo usuario comparten
 * contador, y el 429 cumple el formato de {@code ErrorResponse} con un
 * {@code Retry-After} acotado.</li>
 * </ul>
 *
 * <p>
 * El límite se baja a {@value #LIMIT} escritura por minuto: cada sonda usa un
 * usuario nuevo (los contadores viven en memoria todo el contexto) y basta una
 * segunda petición para saber si la primera contó.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Transactional
@TestPropertySource(properties = {
        "streambox.security.rate-limit.user-writes.max-requests=" + UserWriteRateLimitQaIntegrationTest.LIMIT,
        "streambox.security.rate-limit.user-writes.window=1m"
})
class UserWriteRateLimitQaIntegrationTest {

    static final int LIMIT = 1;

    /** Id que no existe: las sondas no deben escribir nada real. */
    private static final String MISSING_ID = "987654321";

    private static final Set<RequestMethod> SAFE = Set.of(
            RequestMethod.GET, RequestMethod.HEAD, RequestMethod.OPTIONS, RequestMethod.TRACE);

    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    /**
     * Texto que identifica en el OpenAPI el 429 de este límite. Se copia aquí a
     * propósito (en vez de reutilizar la constante de paquete de
     * {@code UserWriteRateLimitOpenApiCustomizer}): si alguien cambia la
     * redacción del documento, este test lo detecta.
     */
    private static final String DOCUMENTED_MARKER = "escrituras personales";

    @Autowired private MockMvc mockMvc;
    @Autowired @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping handlerMapping;
    @Autowired private UserRepository userRepository;
    @Autowired private MovieRepository movieRepository;
    @Autowired private GenreRepository genreRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JwtService jwtService;
    @Autowired private JdbcTemplate jdbc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private Movie movie;

    @BeforeEach
    void setUp() {
        Genre genre = new Genre();
        genre.setName("QA límite escrituras " + SEQUENCE.incrementAndGet());
        genre = genreRepository.save(genre);
        Movie m = new Movie();
        m.setTitle("Película QA del límite");
        m.setDescription("Descripción");
        m.setDuration(100);
        m.setReleaseYear(2000);
        m.setImageUrl("https://example.com/image.jpg");
        m.setGenres(new HashSet<>(List.of(genre)));
        movie = movieRepository.save(m);
    }

    // ------------------------------------------------------------------
    // Coherencia: endpoints reales ↔ filtro ↔ OpenAPI
    // ------------------------------------------------------------------

    /**
     * Para cada endpoint no seguro de {@code /api/**} se hacen dos peticiones
     * con un usuario nuevo: si la segunda da 429 {@code RATE_LIMIT_EXCEEDED},
     * la primera contó. El conjunto de los que cuentan debe ser exactamente el
     * de las operaciones del OpenAPI con el 429 del límite, todos bajo
     * {@code /api/users/me} y sin el {@code PUT} de la contraseña.
     */
    @Test
    void lasEscriturasQueCuentanSonExactamenteLasQueDocumentaElOpenApi() throws Exception {
        Set<String> counted = new TreeSet<>();
        Set<String> probed = new TreeSet<>();

        for (RequestMappingInfo info : handlerMapping.getHandlerMethods().keySet()) {
            if (info.getPathPatternsCondition() == null) {
                continue;
            }
            for (String pattern : info.getPathPatternsCondition().getPatternValues()) {
                if (!pattern.startsWith("/api/")) {
                    continue;
                }
                for (RequestMethod method : info.getMethodsCondition().getMethods()) {
                    if (SAFE.contains(method)) {
                        continue;
                    }
                    String operation = method.name() + " " + pattern;
                    probed.add(operation);
                    if (isCounted(method, pattern)) {
                        counted.add(operation);
                    }
                }
            }
        }

        Set<String> documented = documentedOperations();

        assertTrue(probed.size() > counted.size(), "deben sondearse también escrituras que no cuentan: " + probed);
        assertTrue(counted.size() >= 20, "se esperaban al menos 20 escrituras personales: " + counted);
        assertEquals(documented, counted, "el filtro y el OpenAPI deben coincidir");
        for (String operation : counted) {
            String path = operation.substring(operation.indexOf(' ') + 1);
            assertTrue(path.equals("/api/users/me") || path.startsWith("/api/users/me/"), operation);
        }
        assertFalse(counted.contains("PUT /api/users/me/password"), counted::toString);
        assertTrue(probed.contains("PUT /api/users/me/password"), probed::toString);
        assertTrue(probed.contains("POST /api/auth/logout-all"), probed::toString);
    }

    /**
     * Sonda: dos peticiones iguales con el mismo usuario (nuevo). Cuenta si la
     * segunda la corta el límite.
     */
    private boolean isCounted(RequestMethod method, String pattern) throws Exception {
        String path = pattern.replaceAll("\\{[^}]+}", MISSING_ID);
        String token = bearer(saveUser());
        HttpMethod httpMethod = HttpMethod.valueOf(method.name());

        probe(httpMethod, path, token);
        var second = probe(httpMethod, path, token).andReturn().getResponse();

        return second.getStatus() == 429
                && second.getContentAsString(StandardCharsets.UTF_8).contains("RATE_LIMIT_EXCEEDED");
    }

    private ResultActions probe(HttpMethod method, String path, String token) throws Exception {
        return mockMvc.perform(request(method, path)
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"));
    }

    /** Operaciones del OpenAPI real con el 429 del límite de escrituras personales. */
    private Set<String> documentedOperations() throws Exception {
        JsonNode docs = objectMapper.readTree(mockMvc.perform(get("/v3/api-docs")).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
        Set<String> documented = new TreeSet<>();
        for (Map.Entry<String, JsonNode> path : docs.path("paths").properties()) {
            for (Map.Entry<String, JsonNode> operation : path.getValue().properties()) {
                String description = operation.getValue().at("/responses/429/description").asString();
                if (description.contains(DOCUMENTED_MARKER)) {
                    documented.add(operation.getKey().toUpperCase() + " " + path.getKey());
                }
            }
        }
        return documented;
    }

    // ------------------------------------------------------------------
    // La salida del titular
    // ------------------------------------------------------------------

    /**
     * Con el presupuesto agotado (p. ej. por un atacante con una sesión
     * robada), «Cerrar sesión en todos los dispositivos» llega al controlador
     * (204) y el token anterior deja de valer al instante (401, no 429).
     */
    @Test
    void conElPresupuestoAgotadoLogoutAllFuncionaYExpulsaAlTokenAnterior() throws Exception {
        User user = saveUser();
        String stolen = bearer(user);
        like(stolen).andExpect(status().isNoContent());
        like(stolen).andExpect(status().isTooManyRequests());

        mockMvc.perform(post("/api/auth/logout-all").header("Authorization", stolen))
                .andExpect(status().isNoContent());

        like(stolen).andExpect(status().isUnauthorized());
    }

    // ------------------------------------------------------------------
    // Disfraces del método
    // ------------------------------------------------------------------

    /**
     * {@code X-HTTP-Method-Override: GET} no convierte una escritura en
     * lectura: Spring no atiende esa cabecera y el filtro mira el método real.
     */
    @Test
    void laCabeceraXHttpMethodOverrideNoLibraDelLimite() throws Exception {
        String token = bearer(saveUser());
        like(token).andExpect(status().isNoContent());

        mockMvc.perform(put(likePath()).header("Authorization", token).header("X-HTTP-Method-Override", "GET"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
    }

    /**
     * Un {@code POST} con {@code _method=PUT} (en la URL o como formulario) no
     * se hace pasar por el {@code PUT} excluido del cambio de contraseña: el
     * {@code HiddenHttpMethodFilter} está apagado, así que el filtro ve un
     * {@code POST} y lo cuenta.
     */
    @Test
    void elParametroMethodNoSeHacePasarPorElCambioDeContrasena() throws Exception {
        String token = bearer(saveUser());
        like(token).andExpect(status().isNoContent());

        mockMvc.perform(post("/api/users/me/password").param("_method", "PUT")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(status().isTooManyRequests());
        mockMvc.perform(post("/api/users/me/password?_method=PUT")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isTooManyRequests());
    }

    /**
     * Un método en minúsculas ({@code put}) <b>sí llega al controlador</b> del
     * {@code PUT} (comprobado: Spring MVC resuelve el método sin distinguir
     * mayúsculas y responde 204), así que es una escritura real y debe contar.
     * El filtro solo considera seguros {@code GET}/{@code HEAD}/{@code OPTIONS}/
     * {@code TRACE} exactos, así que lo cuenta: la siguiente escritura ya da
     * 429 y no escribe. Si algún día el filtro normalizase el método al revés
     * (p. ej. tratando «get» como lectura), este test seguiría protegiendo que
     * nada que el controlador ejecute como escritura se escape.
     */
    @Test
    void unMetodoEnMinusculasLlegaAlControladorPeroCuenta() throws Exception {
        User user = saveUser();
        String token = bearer(user);

        int status = mockMvc.perform(request(HttpMethod.valueOf("put"), likePath()).header("Authorization", token))
                .andReturn().getResponse().getStatus();
        assertTrue(status != 429, "la primera escritura cabe en el presupuesto: " + status);
        int written = likes(user);
        assertEquals(status == 204 ? 1 : 0, written, "estado " + status);

        // Quitar el «me gusta» (DELETE) también está frenado: «put» gastó el hueco.
        mockMvc.perform(request(HttpMethod.DELETE, likePath()).header("Authorization", token))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"));
        assertEquals(written, likes(user));
    }

    /**
     * {@code put} en minúsculas sobre {@code /api/users/me/password}: el
     * matcher de la exclusión y Spring MVC lo resuelven igual (como
     * {@code PUT}), así que se trata exactamente como el cambio de contraseña:
     * no lo frena el límite agotado y llega al controlador, que aplica su
     * validación y su propio límite de fallos. Lo que protege es la
     * <b>coherencia</b>: si un día el filtro y Spring MVC discrepasen en el
     * método, o bien la contraseña quedaría bloqueada por el presupuesto
     * (este test falla con 429) o bien otra ruta escaparía (lo vigilan los
     * demás tests de este archivo).
     */
    @Test
    void elPutEnMinusculasDeLaContrasenaSeTrataComoElCambioDeContrasena() throws Exception {
        String token = bearer(saveUser());
        like(token).andExpect(status().isNoContent());
        like(token).andExpect(status().isTooManyRequests());

        mockMvc.perform(request(HttpMethod.valueOf("put"), "/api/users/me/password")
                        .header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    /**
     * {@code HEAD} sobre una ruta de escritura no cuenta y no escribe (Spring
     * no lo despacha al {@code PUT}): el presupuesto sigue intacto.
     */
    @Test
    void headSobreUnaRutaDeEscrituraNiCuentaNiEscribe() throws Exception {
        User user = saveUser();
        String token = bearer(user);
        for (int i = 0; i < 3; i++) {
            int status = mockMvc.perform(head(likePath()).header("Authorization", token))
                    .andReturn().getResponse().getStatus();
            assertTrue(status != 429 && status != 204, "HEAD no debe contar ni escribir: " + status);
        }
        assertEquals(0, likes(user));

        like(token).andExpect(status().isNoContent());
        assertEquals(1, likes(user));
    }

    // ------------------------------------------------------------------
    // Clave y respuesta
    // ------------------------------------------------------------------

    /**
     * La clave es el usuario, no la forma de autenticarse: una escritura con
     * cookie (y su cabecera CSRF) y otra con {@code Authorization: Bearer}
     * gastan el mismo presupuesto. Si la clave fuese el token o el canal,
     * alternarlos duplicaría el límite.
     */
    @Test
    void laCookieYElBearerDelMismoUsuarioCompartenPresupuesto() throws Exception {
        User user = saveUser();
        Cookie session = new Cookie(AuthCookieService.COOKIE_NAME, jwtService.generateToken(user));
        mockMvc.perform(put(likePath()).cookie(session)
                        .header(JwtAuthenticationFilter.CSRF_HEADER, JwtAuthenticationFilter.CSRF_HEADER_VALUE))
                .andExpect(status().isNoContent());

        // Otro token distinto (otra sesión) del mismo usuario, por Bearer.
        like(bearer(user)).andExpect(status().isTooManyRequests());
    }

    /**
     * El 429 sigue el contrato de errores ({@code code}, {@code message},
     * {@code path}, {@code status}), lleva un {@code Retry-After} entero entre
     * 1 y la ventana (60 s) y no filtra detalles internos.
     */
    @Test
    void el429TieneElFormatoDeErrorYUnRetryAfterRazonable() throws Exception {
        String token = bearer(saveUser());
        like(token).andExpect(status().isNoContent());

        var response = like(token)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.status").value(429))
                .andExpect(jsonPath("$.path").value(likePath()))
                .andExpect(jsonPath("$.message").isNotEmpty())
                .andReturn().getResponse();

        int retryAfter = Integer.parseInt(response.getHeader("Retry-After"));
        assertTrue(retryAfter >= 1 && retryAfter <= 60, "Retry-After fuera de rango: " + retryAfter);
        assertTrue(response.getContentType().startsWith(MediaType.APPLICATION_JSON_VALUE),
                response.getContentType());
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertFalse(body.contains("Exception") || body.contains("at com."), body);
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    private ResultActions like(String token) throws Exception {
        return mockMvc.perform(put(likePath()).header("Authorization", token));
    }

    private String likePath() {
        return "/api/users/me/likes/movies/" + movie.getId();
    }

    private int likes(User user) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_liked_movies WHERE user_id = ? AND movie_id = ?",
                Integer.class, user.getId(), movie.getId());
        return count == null ? 0 : count;
    }

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }

    /** Usuario propio de cada sonda (los contadores sobreviven entre tests). */
    private User saveUser() {
        String name = "qalim" + SEQUENCE.incrementAndGet();
        User user = new User();
        user.setEmailVerifiedAt(Instant.now());
        user.setUsername(name);
        user.setEmail(name + "@limite-qa.test");
        user.setPassword(passwordEncoder.encode("password123"));
        user.setRole(Role.USER);
        return userRepository.save(user);
    }
}
