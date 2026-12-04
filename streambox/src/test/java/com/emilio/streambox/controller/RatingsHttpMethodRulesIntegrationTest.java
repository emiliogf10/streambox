package com.emilio.streambox.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.emilio.streambox.entity.Episode;
import com.emilio.streambox.entity.Genre;
import com.emilio.streambox.entity.Movie;
import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.Series;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.repository.EpisodeRepository;
import com.emilio.streambox.repository.GenreRepository;
import com.emilio.streambox.repository.MovieRepository;
import com.emilio.streambox.repository.SeriesRepository;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.JwtService;

/**
 * Revisión independiente (QA, segunda pasada) de las <b>reglas por método</b>
 * de las rutas de valoraciones: lo que pedía el INFO-1 de la revisión de
 * seguridad y {@link RatingsQaIntegrationTest} no cubría.
 *
 * <ul>
 *   <li><b>Lectura</b> ({@code /api/{movies|series}/{id}/rating}): cuelga del
 *       catálogo, así que {@code HEAD} es la misma lectura que {@code GET}
 *       (401 sin sesión, 200 con USER) y cualquier otro método cae en la red
 *       de seguridad del catálogo ({@code SecurityConfig}: solo ADMIN). Un
 *       USER que manda {@code PUT} u {@code OPTIONS} a la ruta de lectura
 *       recibe 403 {@code ACCESS_DENIED} y no guarda nada; un ADMIN pasa la
 *       autorización pero la ruta no tiene escritura: 405, nunca 500.</li>
 *   <li><b>Serie oculta por {@code HEAD}</b>: además del mismo estado que una
 *       inexistente, el mismo {@code Content-Type} y el mismo error salvo la
 *       ruta y la hora.</li>
 *   <li><b>Nota propia</b> ({@code /api/users/me/ratings/...}): solo
 *       {@code PUT} y {@code DELETE}. {@code HEAD} sin sesión es 401 (no
 *       405: el método no revela nada antes de autenticar) y con sesión 405
 *       {@code METHOD_NOT_ALLOWED}.</li>
 * </ul>
 *
 * <p>
 * Datos confirmados de verdad (sin {@code @Transactional}) y limpieza antes y
 * después, con las mismas propiedades que {@link RatingsIntegrationTest} para
 * compartir su contexto de Spring.
 * </p>
 */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RatingsHttpMethodRulesIntegrationTest {

    private static final String MY_RATINGS = "/api/users/me/ratings";

    @Autowired private MockMvc mockMvc;
    @Autowired private MovieRepository movieRepository;
    @Autowired private SeriesRepository seriesRepository;
    @Autowired private EpisodeRepository episodeRepository;
    @Autowired private GenreRepository genreRepository;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtService jwtService;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;

    private Genre drama;
    private Movie movie;
    private Series series;

    @BeforeEach
    void setUp() {
        cleanDatabase();
        drama = saveGenre("QA2 Drama");
        movie = saveMovie("QA2 Película");
        series = saveSeries("QA2 Serie");
        saveEpisode(series);
    }

    @AfterEach
    void tearDown() {
        cleanDatabase();
    }

    // ------------------------------------------------------------------
    // Lectura: /api/{movies|series}/{id}/rating
    // ------------------------------------------------------------------

    /**
     * {@code HEAD} de la lectura sigue la regla de {@code GET}: sin sesión,
     * 401 {@code UNAUTHORIZED} (nunca 200: la regla de lectura es
     * «autenticado»); con un USER, 200.
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void headDeLaLecturaPideSesionYConUserDa200(String kind) throws Exception {
        String path = titleRating(kind, idOf(kind));

        mockMvc.perform(head(path))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(head(path).header("Authorization", bearer(saveUser("qa2head" + kind, Role.USER))))
                .andExpect(status().isOk());
    }

    /**
     * {@code HEAD} de una serie oculta (sin episodios) es indistinguible de la
     * de una serie inexistente: mismo estado, mismo {@code Content-Type} y el
     * mismo error ({@code code}, {@code message}, {@code status}), salvo la
     * ruta y la hora, que cambian en cualquier petición.
     *
     * <p>
     * MockMvc no quita el cuerpo de un {@code HEAD} ni calcula
     * {@code Content-Length} (lo hace Tomcat), así que aquí se compara el
     * cuerpo que generaría. Comparar longitudes no serviría de todos modos: el
     * {@code timestamp} de {@code ErrorResponse} cambia de longitud de una
     * respuesta a otra ({@code Instant} omite los ceros finales de los
     * nanosegundos), así que el {@code Content-Length} ya varía entre dos 404
     * idénticos y no puede delatar nada de forma fiable.
     * </p>
     */
    @Test
    void headDeUnaSerieOcultaEsIgualQueElDeUnaInexistente() throws Exception {
        String token = bearer(saveUser("qa2hidden", Role.USER));
        Series hidden = saveSeries("QA2 Oculta");
        long missing = 987_654_321L;

        MockHttpServletResponse hiddenResponse = mockMvc.perform(
                        head(titleRating("series", hidden.getId())).header("Authorization", token))
                .andExpect(status().isNotFound())
                .andReturn().getResponse();
        MockHttpServletResponse missingResponse = mockMvc.perform(
                        head(titleRating("series", missing)).header("Authorization", token))
                .andExpect(status().isNotFound())
                .andReturn().getResponse();

        assertEquals(missingResponse.getContentType(), hiddenResponse.getContentType());
        assertEquals(normalized(missingResponse, missing), normalized(hiddenResponse, hidden.getId()));
    }

    /**
     * Un USER no puede escribir en la ruta de lectura: {@code PUT},
     * {@code POST} y {@code DELETE} caen en las reglas de escritura del
     * catálogo (solo ADMIN) y dan 403 {@code ACCESS_DENIED}, sin guardar nada.
     * Así un cliente que se equivoque de ruta (la escritura es
     * {@code /api/users/me/ratings/...}) no puede votar por aquí.
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void unUserNoEscribeEnLaRutaDeLectura(String kind) throws Exception {
        String token = bearer(saveUser("qa2write" + kind, Role.USER));
        String path = titleRating(kind, idOf(kind));

        for (MockHttpServletRequestBuilder request : List.of(put(path), post(path), delete(path))) {
            mockMvc.perform(request.header("Authorization", token)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":5}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("ACCESS_DENIED"));
        }
        assertEquals(0, countAllRatings());
    }

    /**
     * {@code OPTIONS} sobre la ruta de lectura con un USER: la red de seguridad
     * del catálogo («cualquier otro método, solo ADMIN») responde 403
     * {@code ACCESS_DENIED}, no 200 con la lista de métodos.
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void optionsDeLaLecturaConUnUserDa403(String kind) throws Exception {
        String token = bearer(saveUser("qa2options" + kind, Role.USER));

        MockHttpServletResponse response = mockMvc.perform(
                        options(titleRating(kind, idOf(kind))).header("Authorization", token))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCESS_DENIED"))
                .andReturn().getResponse();
        assertFalse(response.containsHeader(HttpHeaders.ALLOW), "un 403 no debe listar los métodos");
    }

    /**
     * Un ADMIN sí pasa la autorización de escritura del catálogo, pero la ruta
     * de lectura no tiene {@code PUT}: 405 {@code METHOD_NOT_ALLOWED} (no 404
     * ni 500) y tampoco se guarda nada.
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void unAdminQueEscribeEnLaRutaDeLecturaRecibe405(String kind) throws Exception {
        String token = bearer(saveUser("qa2admin" + kind, Role.ADMIN));

        mockMvc.perform(put(titleRating(kind, idOf(kind))).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":5}"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        assertEquals(0, countAllRatings());
    }

    // ------------------------------------------------------------------
    // Nota propia: /api/users/me/ratings/{movies|series}/{id}
    // ------------------------------------------------------------------

    /**
     * {@code HEAD} de la nota propia: sin sesión, 401 (la autenticación va
     * antes que el método); con sesión, 405 {@code METHOD_NOT_ALLOWED}, porque
     * la ruta no tiene lectura ({@code GET} da 405 y {@code HEAD} lo sigue).
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void headDeLaNotaPropiaDa401SinSesionY405ConSesion(String kind) throws Exception {
        String path = MY_RATINGS + "/" + kind + "/" + idOf(kind);

        mockMvc.perform(head(path))
                .andExpect(status().isUnauthorized());
        MockHttpServletResponse withToken = mockMvc.perform(
                        head(path).header("Authorization", bearer(saveUser("qa2mehead" + kind, Role.USER))))
                .andExpect(status().isMethodNotAllowed())
                .andReturn().getResponse();
        assertNotNull(withToken.getHeader(HttpHeaders.ALLOW), "el 405 dice qué métodos admite");
        assertEquals(0, countAllRatings());
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    /**
     * Cuerpo del error sin lo que cambia en cualquier petición: el id de la
     * ruta y la hora. Lo que queda ({@code code}, {@code error},
     * {@code message}, {@code status}) debe ser idéntico.
     */
    private static String normalized(MockHttpServletResponse response, long id) throws Exception {
        return response.getContentAsString()
                .replace("/api/series/" + id + "/rating", "/api/series/{id}/rating")
                .replaceAll("\"timestamp\":\"[^\"]*\"", "\"timestamp\":\"…\"");
    }

    private long idOf(String kind) {
        return "movies".equals(kind) ? movie.getId() : series.getId();
    }

    private static String titleRating(String kind, long id) {
        return "/api/" + kind + "/" + id + "/rating";
    }

    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(user);
    }

    private int countAllRatings() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM user_movie_ratings", Integer.class)
                + jdbc.queryForObject("SELECT COUNT(*) FROM user_series_ratings", Integer.class);
    }

    private User saveUser(String name, Role role) {
        User user = new User();
        user.setEmailVerifiedAt(Instant.now());
        user.setUsername(name);
        user.setEmail(name + "@test.com");
        user.setPassword(passwordEncoder.encode("password123"));
        user.setRole(role);
        return userRepository.save(user);
    }

    private Genre saveGenre(String name) {
        Genre genre = new Genre();
        genre.setName(name);
        return genreRepository.save(genre);
    }

    private Movie saveMovie(String title) {
        Movie m = new Movie();
        m.setTitle(title);
        m.setDescription("Descripción de " + title);
        m.setDuration(100);
        m.setReleaseYear(2000);
        m.setImageUrl("https://example.com/image.jpg");
        m.setGenres(new HashSet<>(List.of(drama)));
        return movieRepository.save(m);
    }

    private Series saveSeries(String title) {
        Series s = new Series();
        s.setTitle(title);
        s.setDescription("Sinopsis de " + title);
        s.setReleaseYear(2010);
        s.setImageUrl("https://example.com/serie.jpg");
        s.setGenres(new HashSet<>(List.of(drama)));
        return seriesRepository.save(s);
    }

    private void saveEpisode(Series s) {
        Episode episode = new Episode();
        episode.setSeries(s);
        episode.setSeasonNumber(1);
        episode.setEpisodeNumber(1);
        episode.setTitle("Episodio 1x1");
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
