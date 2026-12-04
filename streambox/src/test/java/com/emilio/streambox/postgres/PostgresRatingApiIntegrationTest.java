package com.emilio.streambox.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import com.emilio.streambox.dto.RatingRequest;
import com.emilio.streambox.entity.Genre;
import com.emilio.streambox.entity.Movie;
import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.Series;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.exception.MovieNotFoundException;
import com.emilio.streambox.exception.UserNotFoundException;
import com.emilio.streambox.service.RatingService;

/**
 * <p>
 * La API de las valoraciones contra <strong>PostgreSQL real</strong>
 * (Testcontainers). Las consultas en sí ya las repite
 * {@link PostgresRatingIntegrationTest}; aquí, lo que depende del motor en el
 * <b>servicio</b> y en la respuesta:
 * </p>
 * <ul>
 *   <li>Distinguir la clave foránea del usuario de la del título. Con
 *       {@code JdbcClient} no hay nombre de restricción de Hibernate y se lee
 *       del mensaje de PostgreSQL ({@code violates foreign key constraint
 *       "fk_..."}); además, tras el error la transacción queda abortada y el
 *       servicio no debe intentar ninguna consulta más (si la intentara, el
 *       error sería otro: {@code 25P02}, «current transaction is aborted»).</li>
 *   <li>La media con la suma {@code BIGINT} de PostgreSQL: el mismo
 *       redondeo que en H2.</li>
 *   <li>Varios votos HTTP simultáneos del mismo usuario al mismo título (doble
 *       clic, dos pestañas): todos 200 y una sola fila.</li>
 * </ul>
 * <p>
 * Los casos del contrato HTTP están en {@code RatingsIntegrationTest} (H2).
 * </p>
 */
class PostgresRatingApiIntegrationTest extends PostgresIntegrationTestSupport {

    private static final String MY_RATINGS = "/api/users/me/ratings";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private RatingService ratingService;

    @BeforeEach
    void setUp() {
        cleanDatabase();
    }

    @AfterEach
    void tearDown() {
        cleanDatabase();
    }

    /**
     * La traducción de la clave foránea con el mensaje <b>de PostgreSQL</b>:
     * usuario inexistente → «Usuario no encontrado» (en películas y series);
     * título inexistente → su 404 (por la comprobación previa).
     */
    @Test
    void laClaveForaneaDistingueUsuarioYTituloEnPostgres() {
        User ana = saveUser("rateana", Role.USER);
        Genre drama = saveGenre("Drama");
        Movie movie = saveMovie("Pelicula", 2000, drama);
        Series series = saveSeries("Serie", 2010, drama);
        saveEpisode(series, 1, 1);
        long missingUser = ana.getId() + 1_000_000;
        RatingRequest four = new RatingRequest(4);

        assertThrows(UserNotFoundException.class, () -> ratingService.rateMovie(missingUser, movie.getId(), four));
        assertThrows(UserNotFoundException.class, () -> ratingService.rateSeries(missingUser, series.getId(), four));
        assertThrows(MovieNotFoundException.class, () -> ratingService.rateMovie(ana.getId(), Long.MAX_VALUE, four));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM user_movie_ratings", Integer.class)
                + jdbc.queryForObject("SELECT COUNT(*) FROM user_series_ratings", Integer.class));
    }

    /** 4, 4 y 5 → 4,3 y, sin uno de los 4, 4,5: el mismo redondeo que en H2. */
    @Test
    void laMediaSeRedondeaIgualQueEnH2() throws Exception {
        Movie movie = saveMovie("Pelicula", 2000, saveGenre("Drama"));
        List<String> tokens = List.of(
                tokenFor(saveUser("ratepg1", Role.USER)),
                tokenFor(saveUser("ratepg2", Role.USER)),
                tokenFor(saveUser("ratepg3", Role.USER)));
        int[] ratings = { 4, 4, 5 };
        for (int i = 0; i < tokens.size(); i++) {
            assertEquals(200, putRating(tokens.get(i), movie.getId(), ratings[i]));
        }

        assertEquals("{\"average\":4.3,\"count\":3,\"userRating\":5}", read(tokens.get(2), movie.getId()));
        assertEquals(200, mockMvc.perform(delete(MY_RATINGS + "/movies/" + movie.getId())
                .header("Authorization", tokens.get(0))).andReturn().getResponse().getStatus());
        assertEquals("{\"average\":4.5,\"count\":2,\"userRating\":null}", read(tokens.get(0), movie.getId()));
    }

    /**
     * Ocho {@code PUT} simultáneos del primer voto del mismo usuario a la
     * misma película: todos 200 (ninguno pierde la carrera del {@code INSERT}
     * con un 500), una sola fila y un recuento de 1.
     */
    @Test
    void votosSimultaneosDelMismoUsuarioSonTodos200YUnaSolaFila() throws Exception {
        User ana = saveUser("rateconc", Role.USER);
        Movie movie = saveMovie("Pelicula", 2000, saveGenre("Drama"));
        String token = tokenFor(ana);
        int threads = 8;
        CyclicBarrier start = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int rating = 1 + i % 5;
                Callable<Integer> vote = () -> {
                    start.await(10, TimeUnit.SECONDS);
                    return putRating(token, movie.getId(), rating);
                };
                results.add(pool.submit(vote));
            }
            for (Future<Integer> result : results) {
                assertEquals(200, result.get(30, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_movie_ratings WHERE user_id = ?",
                Integer.class, ana.getId()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM user_movie_ratings", Integer.class));
    }

    private int putRating(String token, long movieId, int rating) throws Exception {
        return mockMvc.perform(put(MY_RATINGS + "/movies/" + movieId)
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"rating\":" + rating + "}"))
                .andReturn().getResponse().getStatus();
    }

    private String read(String token, long movieId) throws Exception {
        return mockMvc.perform(get("/api/movies/" + movieId + "/rating").header("Authorization", token))
                .andReturn().getResponse().getContentAsString();
    }
}
