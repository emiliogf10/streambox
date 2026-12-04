package com.emilio.streambox.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.emilio.streambox.dto.RatingRequest;
import com.emilio.streambox.entity.Episode;
import com.emilio.streambox.entity.Genre;
import com.emilio.streambox.entity.Movie;
import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.Series;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.exception.UserNotFoundException;
import com.emilio.streambox.repository.EpisodeRepository;
import com.emilio.streambox.repository.GenreRepository;
import com.emilio.streambox.repository.MovieRepository;
import com.emilio.streambox.repository.SeriesRepository;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.JwtService;
import com.emilio.streambox.service.RatingService;

import jakarta.servlet.http.Cookie;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Tests de punta a punta de las <b>valoraciones de 1 a 5 estrellas</b>:
 * {@code GET /api/{movies|series}/{id}/rating} y
 * {@code PUT}/{@code DELETE /api/users/me/ratings/{movies|series}/{id}}, con
 * datos confirmados de verdad (sin {@code @Transactional}) y limpieza antes y
 * después de cada test.
 *
 * <p>
 * Cubren el contrato que consume el frontend ({@code TitleRating} en
 * {@code frontend/src/lib/types.ts}): poner, cambiar y quitar la nota; la
 * media y el recuento con varios usuarios y su redondeo ({@code HALF_UP}),
 * {@code average: null} sin valoraciones; que {@code average} sale como
 * número JSON; el {@code DELETE} idempotente; los 400 de la nota; el 404 de
 * una película inexistente y el de una serie inexistente u oculta, con el
 * mismo cuerpo que su detalle; la sesión (401) y la defensa CSRF (403); que la
 * nota de otro usuario nunca se ve; las cascadas al borrar un título o una
 * cuenta; y que las estrellas no tocan el «me gusta». Los casos finos del SQL
 * están en {@code repository.RatingQueryContract} (H2 y PostgreSQL).
 * </p>
 *
 * <p>
 * Usa las mismas propiedades que {@link LikesIntegrationTest} para compartir
 * su contexto de Spring.
 * </p>
 */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RatingsIntegrationTest {

    private static final String MY_RATINGS = "/api/users/me/ratings";
    private static final String MOVIES = "movies";
    private static final String SERIES = "series";
    private static final long MISSING_ID = 987654L;

    @Autowired private MockMvc mockMvc;
    @Autowired private RatingService ratingService;
    @Autowired private MovieRepository movieRepository;
    @Autowired private SeriesRepository seriesRepository;
    @Autowired private EpisodeRepository episodeRepository;
    @Autowired private GenreRepository genreRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtService jwtService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private User alice;
    private User bob;
    private User carol;
    private String aliceToken;
    private String bobToken;
    private String carolToken;
    private Genre drama;
    private Movie dune;
    private Movie alien;
    private Series dark;

    @BeforeEach
    void setUp() {
        cleanDatabase();
        alice = saveUser("ratealice");
        bob = saveUser("ratebob");
        carol = saveUser("ratecarol");
        aliceToken = bearer(alice);
        bobToken = bearer(bob);
        carolToken = bearer(carol);
        drama = saveGenre("Drama");
        dune = saveMovie("Dune");
        alien = saveMovie("Alien");
        dark = saveSeries("Dark");
        saveEpisode(dark, 1, 1);
    }

    @AfterEach
    void tearDown() {
        cleanDatabase();
    }

    // ------------------------------------------------------------------
    // Poner, cambiar y quitar
    // ------------------------------------------------------------------

    /**
     * Sin valoraciones: {@code average} es {@code null} (y sale en el JSON, no
     * se omite), {@code count} 0 y {@code userRating} {@code null}.
     */
    @ParameterizedTest
    @ValueSource(strings = { MOVIES, SERIES })
    void sinValoracionesLaMediaEsNull(String kind) throws Exception {
        String json = mockMvc.perform(get(titleRating(kind, idOf(kind))).header("Authorization", aliceToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertEquals("{\"average\":null,\"count\":0,\"userRating\":null}", json);
    }

    /**
     * Poner la nota responde 200 con el resumen ya actualizado (la media es
     * la propia nota, con un decimal y como número JSON) y el {@code GET}
     * devuelve lo mismo.
     */
    @ParameterizedTest
    @ValueSource(strings = { MOVIES, SERIES })
    void ponerLaNotaDevuelveElResumenActualizado(String kind) throws Exception {
        String json = mockMvc.perform(rateRequest(aliceToken, kind, idOf(kind), "{\"rating\":4}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertEquals("{\"average\":4.0,\"count\":1,\"userRating\":4}", json);
        assertEquals(json, mockMvc.perform(get(titleRating(kind, idOf(kind))).header("Authorization", aliceToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    /** Cambiar la nota la sustituye: sigue habiendo una sola valoración, con la nota nueva. */
    @ParameterizedTest
    @ValueSource(strings = { MOVIES, SERIES })
    void cambiarLaNotaLaSustituye(String kind) throws Exception {
        rate(aliceToken, kind, idOf(kind), 5);

        JsonNode changed = rate(aliceToken, kind, idOf(kind), 2);

        assertSummary(changed, "2.0", 1, 2);
        assertEquals(1, countRatings(kind));
        assertEquals(2, jdbc.queryForObject("SELECT rating FROM " + table(kind) + " WHERE user_id = ?",
                Integer.class, alice.getId()));
    }

    /**
     * Repetir el voto (igual o con otra nota) no crea otra fila y conserva
     * {@code created_at}: es la primera vez que lo valoró.
     */
    @Test
    void repetirElVotoEsIdempotenteYConservaLaFechaDeCreacion() throws Exception {
        rate(aliceToken, MOVIES, dune.getId(), 3);
        Map<String, Object> first = jdbc.queryForMap(
                "SELECT created_at, updated_at FROM user_movie_ratings WHERE user_id = ?", alice.getId());

        rate(aliceToken, MOVIES, dune.getId(), 3);
        rate(aliceToken, MOVIES, dune.getId(), 4);

        Map<String, Object> last = jdbc.queryForMap(
                "SELECT created_at, updated_at FROM user_movie_ratings WHERE user_id = ?", alice.getId());
        assertEquals(first.get("created_at"), last.get("created_at"));
        assertEquals(1, countRatings(MOVIES));
    }

    /** Quitar la nota responde 200 con {@code userRating: null} y la media sin ella. */
    @ParameterizedTest
    @ValueSource(strings = { MOVIES, SERIES })
    void quitarLaNotaDevuelveElResumenSinElla(String kind) throws Exception {
        rate(aliceToken, kind, idOf(kind), 5);
        rate(bobToken, kind, idOf(kind), 2);

        JsonNode removed = remove(aliceToken, kind, idOf(kind));

        assertSummary(removed, "2.0", 1, null);
        assertSummary(read(aliceToken, kind, idOf(kind)), "2.0", 1, null);
        assertSummary(read(bobToken, kind, idOf(kind)), "2.0", 1, 2);
    }

    /**
     * Quitar es idempotente: sin nota (nunca la tuvo, o ya la quitó) responde
     * 200 con el mismo resumen, también con la media de los demás.
     */
    @ParameterizedTest
    @ValueSource(strings = { MOVIES, SERIES })
    void quitarSinNotaEsIdempotente(String kind) throws Exception {
        String empty = "{\"average\":null,\"count\":0,\"userRating\":null}";
        assertEquals(empty, removeJson(aliceToken, kind, idOf(kind)));
        assertEquals(empty, removeJson(aliceToken, kind, idOf(kind)));

        rate(bobToken, kind, idOf(kind), 3);
        assertSummary(remove(aliceToken, kind, idOf(kind)), "3.0", 1, null);
        assertEquals(1, countRatings(kind));
    }

    // ------------------------------------------------------------------
    // Media y recuento con varios usuarios
    // ------------------------------------------------------------------

    /**
     * 4, 4 y 5 → 4,3 (4,333… hacia abajo); quitando uno de los 4 → 4 y 5 =
     * 4,5 (la mitad exacta sube: {@code HALF_UP}). Cada usuario ve la misma
     * media y su propia nota.
     */
    @ParameterizedTest
    @ValueSource(strings = { MOVIES, SERIES })
    void laMediaSeRedondeaAUnDecimalConLaMitadHaciaArriba(String kind) throws Exception {
        long id = idOf(kind);
        rate(aliceToken, kind, id, 4);
        rate(bobToken, kind, id, 4);
        JsonNode third = rate(carolToken, kind, id, 5);

        assertSummary(third, "4.3", 3, 5);
        assertSummary(read(aliceToken, kind, id), "4.3", 3, 4);
        assertSummary(read(bobToken, kind, id), "4.3", 3, 4);

        assertSummary(remove(bobToken, kind, id), "4.5", 2, null);
        assertSummary(read(carolToken, kind, id), "4.5", 2, 5);
    }

    /** Las notas de un título no cuentan en las de otro (ni película en serie ni al revés). */
    @Test
    void cadaTituloTieneSuPropiaMedia() throws Exception {
        rate(aliceToken, MOVIES, dune.getId(), 5);
        rate(aliceToken, MOVIES, alien.getId(), 1);
        rate(bobToken, SERIES, dark.getId(), 3);

        assertSummary(read(aliceToken, MOVIES, dune.getId()), "5.0", 1, 5);
        assertSummary(read(aliceToken, MOVIES, alien.getId()), "1.0", 1, 1);
        assertSummary(read(aliceToken, SERIES, dark.getId()), "3.0", 1, null);
    }

    // ------------------------------------------------------------------
    // Aislamiento entre usuarios
    // ------------------------------------------------------------------

    /**
     * La nota de otro usuario nunca se ve: solo cuenta en el agregado. Y
     * quitar la propia (sin tener) no toca la ajena.
     */
    @Test
    void laNotaDeOtroUsuarioNuncaSeVeNiSeToca() throws Exception {
        rate(aliceToken, MOVIES, dune.getId(), 5);
        rate(aliceToken, SERIES, dark.getId(), 1);

        assertSummary(read(bobToken, MOVIES, dune.getId()), "5.0", 1, null);
        assertSummary(read(bobToken, SERIES, dark.getId()), "1.0", 1, null);

        assertSummary(remove(bobToken, MOVIES, dune.getId()), "5.0", 1, null);
        assertSummary(remove(bobToken, SERIES, dark.getId()), "1.0", 1, null);
        assertSummary(read(aliceToken, MOVIES, dune.getId()), "5.0", 1, 5);
        assertSummary(read(aliceToken, SERIES, dark.getId()), "1.0", 1, 1);
    }

    /** Las estrellas conviven con el «me gusta»: votar no lo da y quitar la nota no lo quita. */
    @Test
    void lasEstrellasNoTocanElMeGusta() throws Exception {
        rate(aliceToken, MOVIES, dune.getId(), 5);
        rate(aliceToken, SERIES, dark.getId(), 5);
        assertEquals(0, count("user_liked_movies") + count("user_liked_series"));

        mockMvc.perform(put("/api/users/me/likes/movies/" + dune.getId()).header("Authorization", aliceToken))
                .andExpect(status().isNoContent());
        remove(aliceToken, MOVIES, dune.getId());

        assertEquals(1, count("user_liked_movies"));
        assertEquals(1, countRatings(SERIES));
    }

    // ------------------------------------------------------------------
    // 404: película inexistente, serie inexistente u oculta
    // ------------------------------------------------------------------

    /** Una película inexistente da en las tres operaciones el mismo 404 que su detalle. */
    @Test
    void unaPeliculaInexistenteDaElMismo404QueSuDetalle() throws Exception {
        JsonNode detail = error(get("/api/movies/" + MISSING_ID).header("Authorization", aliceToken), 404);
        assertEquals("RESOURCE_NOT_FOUND", detail.get("code").asString());
        assertEquals("Película no encontrada", detail.get("message").asString());

        for (MockHttpServletRequestBuilder request : allOperations(aliceToken, MOVIES, MISSING_ID)) {
            assertSameError(detail, error(request, 404));
        }
        assertEquals(0, countRatings(MOVIES));
    }

    /**
     * Una serie sin episodios es indistinguible de una inexistente: el mismo
     * 404, con el mismo cuerpo que el detalle de una serie que no existe, en
     * las tres operaciones. Y no se guarda nada.
     */
    @Test
    void unaSerieOcultaDaElMismo404QueUnaInexistente() throws Exception {
        Series hidden = saveSeries("Oculta");
        JsonNode detail = error(get("/api/series/" + MISSING_ID).header("Authorization", aliceToken), 404);
        assertEquals("RESOURCE_NOT_FOUND", detail.get("code").asString());
        assertEquals("Serie no encontrada", detail.get("message").asString());

        for (long id : List.of(hidden.getId(), MISSING_ID)) {
            for (MockHttpServletRequestBuilder request : allOperations(aliceToken, SERIES, id)) {
                assertSameError(detail, error(request, 404));
            }
        }
        assertEquals(0, countRatings(SERIES));
    }

    /**
     * Una serie valorada que se queda sin episodios deja de verse (404, como
     * una inexistente) pero sus valoraciones se conservan, y vuelven a verse
     * cuando recupera alguno.
     */
    @Test
    void unaSerieQueSeQuedaSinEpisodiosOcultaSusValoracionesYLasRecupera() throws Exception {
        rate(aliceToken, SERIES, dark.getId(), 4);
        rate(bobToken, SERIES, dark.getId(), 5);

        episodeRepository.deleteAll(episodeRepository.findAll());
        JsonNode missing = error(get(titleRating(SERIES, MISSING_ID)).header("Authorization", aliceToken), 404);
        for (MockHttpServletRequestBuilder request : allOperations(aliceToken, SERIES, dark.getId())) {
            assertSameError(missing, error(request, 404));
        }
        assertEquals(2, countRatings(SERIES));

        saveEpisode(dark, 1, 1);
        assertSummary(read(aliceToken, SERIES, dark.getId()), "4.5", 2, 4);
    }

    // ------------------------------------------------------------------
    // 400: la nota
    // ------------------------------------------------------------------

    /**
     * Una nota fuera de 1..5, nula o ausente: 400 {@code VALIDATION_ERROR}
     * con el error solo en {@code validationErrors.rating}, y no se guarda
     * nada.
     */
    @ParameterizedTest
    @ValueSource(strings = { "{\"rating\":0}", "{\"rating\":6}", "{\"rating\":-1}", "{\"rating\":null}", "{}" })
    void unaNotaFueraDeRangoONulaDa400ValidationError(String body) throws Exception {
        String expected = body.contains("null") || body.equals("{}")
                ? RatingRequest.RATING_REQUIRED_MESSAGE
                : RatingRequest.RATING_RANGE_MESSAGE;
        for (String kind : List.of(MOVIES, SERIES)) {
            mockMvc.perform(rateRequest(aliceToken, kind, idOf(kind), body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.validationErrors.length()").value(1))
                    .andExpect(jsonPath("$.validationErrors.rating").value(expected));
        }
        assertEquals(0, countRatings(MOVIES) + countRatings(SERIES));
    }

    /**
     * Un valor que no es un número entero (decimal, texto, booleano, un número
     * que no cabe en un {@code int}) no se convierte: 400
     * {@code MALFORMED_REQUEST}, como en el resto de la API
     * ({@code StrictJsonScalarsConfig}). Tampoco un cuerpo vacío.
     */
    @ParameterizedTest
    @ValueSource(strings = { "{\"rating\":4.5}", "{\"rating\":\"5\"}", "{\"rating\":true}", "{\"rating\":4.0}",
            "{\"rating\":99999999999}", "{\"rating\":[4]}", "" })
    void unaNotaQueNoEsUnEnteroDa400MalformedRequest(String body) throws Exception {
        for (String kind : List.of(MOVIES, SERIES)) {
            mockMvc.perform(rateRequest(aliceToken, kind, idOf(kind), body))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
        }
        assertEquals(0, countRatings(MOVIES) + countRatings(SERIES));
    }

    /** Un id que no es un número entero da 400 en las tres operaciones, nunca 500. */
    @ParameterizedTest
    @ValueSource(strings = { MOVIES, SERIES })
    void unIdNoNumericoDa400(String kind) throws Exception {
        List<MockHttpServletRequestBuilder> requests = List.of(
                get("/api/" + kind + "/abc/rating"),
                put(MY_RATINGS + "/" + kind + "/abc").contentType(MediaType.APPLICATION_JSON).content("{\"rating\":3}"),
                delete(MY_RATINGS + "/" + kind + "/1.5"));
        for (MockHttpServletRequestBuilder request : requests) {
            mockMvc.perform(request.header("Authorization", aliceToken))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
    }

    // ------------------------------------------------------------------
    // Sesión y CSRF
    // ------------------------------------------------------------------

    @Test
    void sinSesionTodasLasRutasDan401() throws Exception {
        for (String kind : List.of(MOVIES, SERIES)) {
            for (MockHttpServletRequestBuilder request : allOperations(null, kind, idOf(kind))) {
                mockMvc.perform(request.header("X-Requested-With", "StreamBox"))
                        .andExpect(status().isUnauthorized())
                        .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
            }
        }
    }

    /**
     * Con la cookie de sesión (como el navegador), {@code PUT} y
     * {@code DELETE} sin {@code X-Requested-With} dan 403
     * {@code CSRF_REJECTED} y no cambian nada; con la cabecera, 200. La
     * lectura no la necesita.
     */
    @Test
    void conCookieLasEscriturasExigenLaCabeceraCsrf() throws Exception {
        Cookie session = new Cookie("streambox_token", jwtService.generateToken(alice));
        rate(bobToken, MOVIES, dune.getId(), 2);

        for (String kind : List.of(MOVIES, SERIES)) {
            for (MockHttpServletRequestBuilder write : List.of(
                    put(myRating(kind, idOf(kind))).contentType(MediaType.APPLICATION_JSON).content("{\"rating\":5}"),
                    delete(myRating(kind, idOf(kind))))) {
                mockMvc.perform(write.cookie(session))
                        .andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.code").value("CSRF_REJECTED"));
            }
        }
        assertEquals(1, countRatings(MOVIES) + countRatings(SERIES));

        mockMvc.perform(put(myRating(MOVIES, dune.getId())).cookie(session).header("X-Requested-With", "StreamBox")
                .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":5}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userRating").value(5));
        mockMvc.perform(get(titleRating(MOVIES, dune.getId())).cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.average").value(3.5))
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.userRating").value(5));
    }

    // ------------------------------------------------------------------
    // Cascadas y carreras
    // ------------------------------------------------------------------

    /**
     * Borrar el título desde el panel ({@code DELETE /api/movies/{id}} y
     * {@code /api/series/{id}}) da 204 aunque tenga valoraciones de varios
     * usuarios: la cascada de la {@code V17} se las lleva. Las de otros títulos
     * se conservan.
     */
    @Test
    void borrarUnTituloDesdeElPanelBorraSusValoraciones() throws Exception {
        User admin = saveUser("rateadmin");
        admin.setRole(Role.ADMIN);
        String adminToken = bearer(userRepository.save(admin));
        for (String token : List.of(aliceToken, bobToken)) {
            rate(token, MOVIES, dune.getId(), 4);
            rate(token, MOVIES, alien.getId(), 3);
            rate(token, SERIES, dark.getId(), 5);
        }

        mockMvc.perform(delete("/api/movies/" + dune.getId()).header("Authorization", adminToken))
                .andExpect(status().isNoContent());
        mockMvc.perform(delete("/api/series/" + dark.getId()).header("Authorization", adminToken))
                .andExpect(status().isNoContent());

        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM user_movie_ratings WHERE movie_id = ?",
                Integer.class, dune.getId()));
        assertEquals(0, countRatings(SERIES));
        assertSummary(read(aliceToken, MOVIES, alien.getId()), "3.0", 2, 3);
        error(get(titleRating(MOVIES, dune.getId())).header("Authorization", aliceToken), 404);
    }

    /** Borrar una cuenta se lleva sus valoraciones: la media de los demás deja de contarlas. */
    @Test
    void borrarUnaCuentaQuitaSusValoracionesDeLaMedia() throws Exception {
        rate(aliceToken, MOVIES, dune.getId(), 2);
        rate(bobToken, MOVIES, dune.getId(), 5);

        userRepository.deleteById(bob.getId());

        assertSummary(read(aliceToken, MOVIES, dune.getId()), "2.0", 1, 2);
    }

    /**
     * Si la cuenta se borra durante la petición (el filtro ya la leyó), la
     * clave foránea del usuario se traduce a «Usuario no encontrado», no a un
     * «Película no encontrada» falso ni a un 500. Con H2 de verdad: el nombre
     * de la restricción sale del mensaje del driver ({@code JdbcClient}).
     */
    @Test
    void siElUsuarioNoExisteLaClaveForaneaSeTraduceAUsuarioNoEncontrado() {
        RatingRequest four = new RatingRequest(4);
        assertThrows(UserNotFoundException.class, () -> ratingService.rateMovie(MISSING_ID, dune.getId(), four));
        assertThrows(UserNotFoundException.class, () -> ratingService.rateSeries(MISSING_ID, dark.getId(), four));
        assertEquals(0, countRatings(MOVIES) + countRatings(SERIES));
    }

    // ------------------------------------------------------------------
    // OpenAPI
    // ------------------------------------------------------------------

    /**
     * El contrato publicado: {@code operationId} sin sufijos (nombres de
     * método únicos en la API), la respuesta {@code TitleRatingResponse} en
     * las seis operaciones, el cuerpo {@code RatingRequest} en los votos y el
     * 403 {@code CSRF_REJECTED} en las escrituras.
     */
    @Test
    void elOpenApiDocumentaLasValoraciones() throws Exception {
        JsonNode paths = objectMapper.readTree(mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).get("paths");

        Map<String, String> reads = Map.of(
                "/api/movies/{id}/rating", "getMovieRating",
                "/api/series/{id}/rating", "getSeriesRating");
        reads.forEach((path, operationId) -> {
            JsonNode operation = paths.get(path).get("get");
            assertEquals(operationId, operation.get("operationId").asString(), path);
            assertResponseSchema(operation, path);
        });

        Map<String, List<String>> writes = Map.of(
                MY_RATINGS + "/movies/{movieId}", List.of("rateMovie", "removeMovieRating"),
                MY_RATINGS + "/series/{seriesId}", List.of("rateSeries", "removeSeriesRating"));
        writes.forEach((path, operationIds) -> {
            JsonNode rateOperation = paths.get(path).get("put");
            JsonNode removeOperation = paths.get(path).get("delete");
            assertEquals(operationIds.get(0), rateOperation.get("operationId").asString(), path);
            assertEquals(operationIds.get(1), removeOperation.get("operationId").asString(), path);
            assertEquals("#/components/schemas/RatingRequest", rateOperation.at("/requestBody/content")
                    .values().iterator().next().at("/schema/$ref").asString(), path);
            for (JsonNode operation : List.of(rateOperation, removeOperation)) {
                assertResponseSchema(operation, path);
                assertTrue(operation.at("/responses/403/description").asString().contains("CSRF_REJECTED"), path);
                assertTrue(operation.at("/responses/404").isObject(), path);
            }
        });
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }

    private long idOf(String kind) {
        return MOVIES.equals(kind) ? dune.getId() : dark.getId();
    }

    private static String titleRating(String kind, long id) {
        return "/api/" + kind + "/" + id + "/rating";
    }

    private static String myRating(String kind, long id) {
        return MY_RATINGS + "/" + kind + "/" + id;
    }

    private static String table(String kind) {
        return MOVIES.equals(kind) ? "user_movie_ratings" : "user_series_ratings";
    }

    private static MockHttpServletRequestBuilder rateRequest(String token, String kind, long id, String body) {
        return put(myRating(kind, id)).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    /** {@code GET}, {@code PUT} (con una nota válida) y {@code DELETE} de un título, con o sin token. */
    private static List<MockHttpServletRequestBuilder> allOperations(String token, String kind, long id) {
        List<MockHttpServletRequestBuilder> requests = List.of(
                get(titleRating(kind, id)),
                put(myRating(kind, id)).contentType(MediaType.APPLICATION_JSON).content("{\"rating\":3}"),
                delete(myRating(kind, id)));
        if (token != null) {
            requests.forEach(request -> request.header("Authorization", token));
        }
        return requests;
    }

    private JsonNode rate(String token, String kind, long id, int rating) throws Exception {
        return json(rateRequest(token, kind, id, "{\"rating\":" + rating + "}"));
    }

    private JsonNode read(String token, String kind, long id) throws Exception {
        return json(get(titleRating(kind, id)).header("Authorization", token));
    }

    private JsonNode remove(String token, String kind, long id) throws Exception {
        return objectMapper.readTree(removeJson(token, kind, id));
    }

    private String removeJson(String token, String kind, long id) throws Exception {
        return mockMvc.perform(delete(myRating(kind, id)).header("Authorization", token))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private JsonNode json(MockHttpServletRequestBuilder request) throws Exception {
        return objectMapper.readTree(mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());
    }

    private JsonNode error(MockHttpServletRequestBuilder request, int expectedStatus) throws Exception {
        return objectMapper.readTree(mockMvc.perform(request)
                .andExpect(status().is(expectedStatus))
                .andReturn().getResponse().getContentAsString());
    }

    /**
     * Comprueba el resumen. La media se compara con su texto JSON exacto
     * ({@code "4.3"}, {@code "5.0"}): así se comprueba a la vez que es un
     * número (no una cadena) y que lleva un decimal.
     */
    private static void assertSummary(JsonNode summary, String average, long count, Integer userRating) {
        if (average == null) {
            assertTrue(summary.get("average").isNull(), summary.toString());
        } else {
            assertTrue(summary.get("average").isNumber(), summary.toString());
            assertEquals(average, summary.get("average").toString(), summary.toString());
        }
        assertEquals(count, summary.get("count").asLong(), summary.toString());
        if (userRating == null) {
            assertTrue(summary.get("userRating").isNull(), summary.toString());
        } else {
            assertEquals(userRating.intValue(), summary.get("userRating").asInt(), summary.toString());
        }
    }

    /** Mismo estado, código, mensaje y errores de validación (la ruta y la hora cambian). */
    private static void assertSameError(JsonNode expected, JsonNode actual) {
        for (String field : List.of("status", "error", "code", "message", "validationErrors")) {
            assertEquals(expected.get(field), actual.get(field), field);
        }
        assertFalse(actual.has("trace"));
    }

    private static void assertResponseSchema(JsonNode operation, String path) {
        assertEquals("#/components/schemas/TitleRatingResponse", operation.at("/responses/200/content")
                .values().iterator().next().at("/schema/$ref").asString(), path);
    }

    private int countRatings(String kind) {
        return count(table(kind));
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    private User saveUser(String name) {
        User user = new User();
        user.setEmailVerifiedAt(Instant.now()); // cuenta verificada (V9)
        user.setUsername(name);
        user.setEmail(name + "@test.com");
        user.setPassword(passwordEncoder.encode("password123"));
        user.setRole(Role.USER);
        return userRepository.save(user);
    }

    private Genre saveGenre(String name) {
        Genre genre = new Genre();
        genre.setName(name);
        return genreRepository.save(genre);
    }

    private Movie saveMovie(String title) {
        Movie movie = new Movie();
        movie.setTitle(title);
        movie.setDescription("Descripción de " + title);
        movie.setDuration(100);
        movie.setReleaseYear(2000);
        movie.setImageUrl("https://example.com/image.jpg");
        movie.setGenres(new HashSet<>(List.of(drama)));
        return movieRepository.save(movie);
    }

    private Series saveSeries(String title) {
        Series series = new Series();
        series.setTitle(title);
        series.setDescription("Sinopsis de " + title);
        series.setReleaseYear(2010);
        series.setImageUrl("https://example.com/serie.jpg");
        series.setGenres(new HashSet<>(List.of(drama)));
        return seriesRepository.save(series);
    }

    private void saveEpisode(Series series, int season, int number) {
        Episode episode = new Episode();
        episode.setSeries(series);
        episode.setSeasonNumber(season);
        episode.setEpisodeNumber(number);
        episode.setTitle("Episodio " + season + "x" + number);
        episode.setDuration(45);
        episodeRepository.save(episode);
    }

    /** Vacía las tablas respetando las claves foráneas (las valoraciones caen en cascada). */
    private void cleanDatabase() {
        seriesRepository.deleteAll();
        userRepository.deleteAll();
        movieRepository.deleteAll();
        genreRepository.deleteAll();
    }
}
