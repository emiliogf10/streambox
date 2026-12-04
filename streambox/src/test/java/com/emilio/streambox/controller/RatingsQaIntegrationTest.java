package com.emilio.streambox.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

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
 * Revisión independiente (QA) de las <b>valoraciones de 1 a 5 estrellas</b>:
 * casos de borde que {@link RatingsIntegrationTest} no cubre.
 *
 * <ul>
 *   <li><b>Redondeo {@code HALF_UP} de punta a punta.</b> El test principal usa
 *       4 y 5 → 4,5, que es una media <i>exacta</i> a un decimal: no
 *       redondea nada, así que pasaría también con {@code HALF_EVEN},
 *       {@code DOWN} o {@code FLOOR}. Aquí se usan cuatro votos cuya media
 *       acaba en 5 en el segundo decimal (3,25 y 4,25), el único caso que
 *       distingue {@code HALF_UP} de {@code HALF_EVEN}.</li>
 *   <li>Métodos y tipos que no existen en las rutas nuevas: 405 y 415 con su
 *       {@code ErrorResponse}, nunca 500, y sin guardar nada.</li>
 *   <li>{@code HEAD} de la lectura (la regla de lectura del catálogo admite
 *       {@code GET} y {@code HEAD}): 200 en un título visible y el mismo 404
 *       en una serie oculta que en una inexistente.</li>
 *   <li>Ids fuera de rango ({@code Long.MAX_VALUE}, un número que no cabe en
 *       un {@code long}): 404 o 400, nunca 500.</li>
 *   <li>Un ADMIN también vota y su nota cuenta en la media (la interfaz no
 *       distingue roles en esta sección).</li>
 *   <li>Una cuenta con el correo sin confirmar no vota (401), aunque tenga un
 *       token válido.</li>
 * </ul>
 *
 * <p>
 * Datos confirmados de verdad (sin {@code @Transactional}) y limpieza antes y
 * después, con las mismas propiedades que {@link RatingsIntegrationTest}
 * para compartir su contexto de Spring.
 * </p>
 */
@SpringBootTest(properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@AutoConfigureMockMvc
class RatingsQaIntegrationTest {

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
        drama = saveGenre("QA Drama");
        movie = saveMovie("QA Película");
        series = saveSeries("QA Serie");
        saveEpisode(series);
    }

    @AfterEach
    void tearDown() {
        cleanDatabase();
    }

    // ------------------------------------------------------------------
    // Redondeo HALF_UP de punta a punta
    // ------------------------------------------------------------------

    /**
     * Cuatro votos cuya media termina en 5 en el segundo decimal: con
     * {@code HALF_UP} sube (3,25 → 3,3; 4,25 → 4,3), con {@code HALF_EVEN}
     * bajaría a 3,2 y 4,2, y truncando también. Es la comprobación de punta a
     * punta (SQL + mapper + JSON) del redondeo que promete el contrato.
     */
    @ParameterizedTest(name = "{0}: {1},{2},{3},{4} → {5}")
    @CsvSource({
            "movies, 5, 3, 3, 2, 3.3",
            "series, 5, 3, 3, 2, 3.3",
            "movies, 5, 5, 4, 3, 4.3",
            "series, 5, 5, 4, 3, 4.3"
    })
    void laMediaConUnCincoEnElSegundoDecimalSubeConHalfUp(String kind, int r1, int r2, int r3, int r4,
            String expected) throws Exception {
        long id = idOf(kind);
        int[] ratings = { r1, r2, r3, r4 };
        String lastToken = null;
        for (int i = 0; i < ratings.length; i++) {
            lastToken = bearer(saveUser("qarate" + kind + i, Role.USER));
            putRating(lastToken, kind, id, ratings[i]).andExpect(status().isOk());
        }

        String json = mockMvc.perform(get(titleRating(kind, id)).header("Authorization", lastToken))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertEquals("{\"average\":" + expected + ",\"count\":4,\"userRating\":" + r4 + "}", json);
    }

    // ------------------------------------------------------------------
    // 405 y 415: nunca 500 y nada guardado
    // ------------------------------------------------------------------

    /**
     * Las rutas de la nota propia solo admiten {@code PUT} y {@code DELETE}:
     * {@code GET}, {@code POST} y {@code PATCH} dan 405
     * {@code METHOD_NOT_ALLOWED} (no 404 ni 500) y no guardan nada.
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void otrosMetodosSobreLaNotaPropiaDan405(String kind) throws Exception {
        String token = bearer(saveUser("qa405" + kind, Role.USER));
        String path = myRating(kind, idOf(kind));

        mockMvc.perform(get(path).header("Authorization", token))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        for (var request : List.of(post(path), patch(path))) {
            mockMvc.perform(request.header("Authorization", token)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":4}"))
                    .andExpect(status().isMethodNotAllowed())
                    .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"));
        }
        assertEquals(0, countAllRatings());
    }

    /**
     * Un cuerpo que no es JSON ({@code text/plain}, formulario) da 415
     * {@code UNSUPPORTED_MEDIA_TYPE}, no 400 ni 500, y no guarda nada.
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void unCuerpoQueNoEsJsonDa415(String kind) throws Exception {
        String token = bearer(saveUser("qa415" + kind, Role.USER));
        for (MediaType type : List.of(MediaType.TEXT_PLAIN, MediaType.APPLICATION_FORM_URLENCODED)) {
            mockMvc.perform(put(myRating(kind, idOf(kind))).header("Authorization", token)
                            .contentType(type).content("{\"rating\":4}"))
                    .andExpect(status().isUnsupportedMediaType())
                    .andExpect(jsonPath("$.code").value("UNSUPPORTED_MEDIA_TYPE"));
        }
        assertEquals(0, countAllRatings());
    }

    // ------------------------------------------------------------------
    // HEAD e ids fuera de rango
    // ------------------------------------------------------------------

    /**
     * {@code HEAD} de la lectura: 200 en una película y en una
     * serie visible; en una serie oculta, el mismo 404 que en una inexistente
     * (el estado tampoco debe delatarla). El cuerpo no se comprueba: lo quita
     * Tomcat, y MockMvc no hace ese paso.
     */
    @Test
    void headDeLaLecturaRespondeComoElGet() throws Exception {
        String token = bearer(saveUser("qahead", Role.USER));
        Series hidden = saveSeries("QA Oculta");

        mockMvc.perform(head(titleRating("movies", movie.getId())).header("Authorization", token))
                .andExpect(status().isOk());
        mockMvc.perform(head(titleRating("series", series.getId())).header("Authorization", token))
                .andExpect(status().isOk());
        mockMvc.perform(head(titleRating("series", hidden.getId())).header("Authorization", token))
                .andExpect(status().isNotFound());
        mockMvc.perform(head(titleRating("series", 987_654L)).header("Authorization", token))
                .andExpect(status().isNotFound());
    }

    /**
     * Ids extremos: {@code Long.MAX_VALUE} es un id válido que no existe (404);
     * un número que no cabe en un {@code long} o negativo con letras es 400.
     * Nunca 500 en las seis operaciones.
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void idsExtremosNuncaDan500(String kind) throws Exception {
        String token = bearer(saveUser("qaids" + kind, Role.USER));
        String max = String.valueOf(Long.MAX_VALUE);

        mockMvc.perform(get("/api/" + kind + "/" + max + "/rating").header("Authorization", token))
                .andExpect(status().isNotFound());
        mockMvc.perform(put(MY_RATINGS + "/" + kind + "/" + max).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":3}"))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete(MY_RATINGS + "/" + kind + "/-1").header("Authorization", token))
                .andExpect(status().isNotFound());

        String overflow = "99999999999999999999";
        mockMvc.perform(get("/api/" + kind + "/" + overflow + "/rating").header("Authorization", token))
                .andExpect(status().isBadRequest());
        mockMvc.perform(put(MY_RATINGS + "/" + kind + "/" + overflow).header("Authorization", token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":3}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(delete(MY_RATINGS + "/" + kind + "/" + overflow).header("Authorization", token))
                .andExpect(status().isBadRequest());
        assertEquals(0, countAllRatings());
    }

    // ------------------------------------------------------------------
    // Roles y cuentas
    // ------------------------------------------------------------------

    /**
     * Un ADMIN también puede valorar: las rutas cuelgan de
     * {@code /api/users/me/**} (cualquier autenticado) y su nota cuenta en la
     * media como la de cualquiera. La interfaz muestra la sección igual a los
     * dos roles, así que un 403 aquí la dejaría mintiendo.
     */
    @ParameterizedTest
    @ValueSource(strings = { "movies", "series" })
    void unAdminTambienValoraYSuNotaCuenta(String kind) throws Exception {
        String admin = bearer(saveUser("qaadmin" + kind, Role.ADMIN));
        String user = bearer(saveUser("qauser" + kind, Role.USER));
        long id = idOf(kind);

        putRating(user, kind, id, 2).andExpect(status().isOk());
        putRating(admin, kind, id, 5)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.average").value(3.5))
                .andExpect(jsonPath("$.count").value(2))
                .andExpect(jsonPath("$.userRating").value(5));

        mockMvc.perform(delete(myRating(kind, id)).header("Authorization", admin))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.count").value(1))
                .andExpect(jsonPath("$.userRating").isEmpty());
    }

    /**
     * Una cuenta con el correo sin confirmar no usa sesiones (CLAUDE.md,
     * «Verificación del correo»): aunque tenga un token firmado, ni lee ni
     * vota (401) y no se guarda nada.
     */
    @Test
    void unaCuentaSinConfirmarNoValora() throws Exception {
        User pending = saveUser("qapending", Role.USER);
        pending.setEmailVerifiedAt(null);
        String token = bearer(userRepository.save(pending));

        mockMvc.perform(get(titleRating("movies", movie.getId())).header("Authorization", token))
                .andExpect(status().isUnauthorized());
        putRating(token, "movies", movie.getId(), 5).andExpect(status().isUnauthorized());
        assertEquals(0, countAllRatings());
    }

    /**
     * El voto y la lectura responden con {@code Content-Type} JSON y
     * {@code average} como número ({@code 4.0}, nunca la cadena {@code "4.0"}).
     */
    @Test
    void laRespuestaEsJsonConLaMediaComoNumero() throws Exception {
        String token = bearer(saveUser("qajson", Role.USER));
        putRating(token, "movies", movie.getId(), 4)
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));
        String json = mockMvc.perform(get(titleRating("movies", movie.getId())).header("Authorization", token)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertTrue(json.contains("\"average\":4.0"), json);
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    private org.springframework.test.web.servlet.ResultActions putRating(String token, String kind, long id,
            int rating) throws Exception {
        return mockMvc.perform(put(myRating(kind, id)).header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"rating\":" + rating + "}"));
    }

    private long idOf(String kind) {
        return "movies".equals(kind) ? movie.getId() : series.getId();
    }

    private static String titleRating(String kind, long id) {
        return "/api/" + kind + "/" + id + "/rating";
    }

    private static String myRating(String kind, long id) {
        return MY_RATINGS + "/" + kind + "/" + id;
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
