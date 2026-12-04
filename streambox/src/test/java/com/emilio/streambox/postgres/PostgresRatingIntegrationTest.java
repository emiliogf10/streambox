package com.emilio.streambox.postgres;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.emilio.streambox.repository.RatingQueryContract;
import com.emilio.streambox.repository.RatingRepository;
import com.emilio.streambox.repository.RatingSummary;

/**
 * Valoraciones de 1 a 5 estrellas ({@code V17}) contra <strong>PostgreSQL
 * real</strong> (Testcontainers). Ejecuta los mismos casos que la versión H2
 * ({@code RatingRepositoryIntegrationTest}), definidos en
 * {@link RatingQueryContract}.
 *
 * <p>
 * Qué puede cambiar el motor y por eso se repite: {@code INSERT ... ON
 * CONFLICT DO NOTHING} (no es SQL estándar), el enlace de un {@code int} de
 * Java a una columna {@code SMALLINT}, el tipo de {@code SUM} de un
 * {@code SMALLINT} y el {@code COALESCE} sin filas, el {@code CASE} con
 * {@code OffsetDateTime} que recorta {@code updated_at}, el {@code SQLSTATE}
 * de clave foránea ({@code 23503}) con el nombre de cada restricción y las
 * cascadas reales.
 * </p>
 *
 * <p>
 * Además, lo que H2 no puede demostrar: la <b>carrera de dos primeros
 * votos</b> del mismo usuario al mismo título (doble clic, dos pestañas). Es la
 * razón por la que el <i>upsert</i> es «{@code UPDATE} y, si no había fila,
 * {@code INSERT ... ON CONFLICT DO NOTHING}, y otra vuelta si se pierde» y no
 * un {@code MERGE} (que aquí fallaría con {@code 23505}).
 * </p>
 */
class PostgresRatingIntegrationTest extends PostgresIntegrationTestSupport implements RatingQueryContract {

    /** PostgreSQL: violación de clave foránea. */
    private static final String FOREIGN_KEY_VIOLATION = "23503";

    @Autowired private RatingRepository ratingRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    @BeforeEach
    void setUp() {
        cleanDatabase();
    }

    @AfterEach
    void tearDown() {
        cleanDatabase();
    }

    @Override
    public RatingRepository ratings() {
        return ratingRepository;
    }

    @Override
    public JdbcTemplate jdbc() {
        return jdbc;
    }

    @Override
    public TransactionTemplate tx() {
        return new TransactionTemplate(transactionManager);
    }

    @Override
    public String foreignKeyViolationState() {
        return FOREIGN_KEY_VIOLATION;
    }

    /**
     * La carrera exacta, paso a paso: la transacción A inserta la nota y,
     * <b>sin confirmar</b>, espera a que B quede bloqueada en su
     * {@code INSERT ... ON CONFLICT DO NOTHING} (B no ve la fila sin confirmar:
     * su {@code UPDATE} no actualizó nada). Al confirmar A, el {@code INSERT}
     * de B no inserta ni falla, y B vuelve al {@code UPDATE}, que ahora sí ve
     * la fila: B devuelve {@code false} («cambiada») y gana su nota, la última
     * en escribirse. Con un {@code INSERT} normal, o con {@code MERGE}, B
     * acabaría en {@code 23505}.
     */
    @Test
    void dosPrimerosVotosCruzadosNoFallanYGanaElUltimo() throws Exception {
        long ana = user("ana");
        long movie = movie("Pelicula");
        CountDownLatch aInserted = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> a = pool.submit(() -> tx().execute(status -> {
                boolean created = ratings().saveMovieRating(ana, movie, 2, BASE);
                aInserted.countDown();
                waitUntilSomeoneWaitsForALock();
                return created;
            }));
            assertTrue(aInserted.await(10, TimeUnit.SECONDS), "A no llegó a insertar");
            Future<Boolean> b = pool.submit(() -> tx().execute(
                    status -> ratings().saveMovieRating(ana, movie, 5, BASE.plusSeconds(1))));

            assertTrue(a.get(20, TimeUnit.SECONDS), "A crea la nota");
            assertFalse(b.get(20, TimeUnit.SECONDS), "B la encuentra hecha y la cambia");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(Optional.of(5), ratings().findMovieRating(ana, movie));
        assertEquals(new RatingSummary(1, 5), ratings().getMovieRatingSummary(movie));
        assertEquals(List.of(BASE, BASE.plusSeconds(1)), dates("user_movie_ratings", "movie_id", ana, movie),
                "created_at es el de A y updated_at el de B");
    }

    /**
     * La misma carrera al revés de fechas: A crea la nota con un instante
     * <b>posterior</b> al de B (cada petición toma su instante antes de su
     * transacción y B confirma última). B no falla por
     * {@code ck_series_ratings_created_at_not_after_updated_at}: su nota gana y
     * {@code updated_at} se queda en el {@code created_at} de A.
     */
    @Test
    void laCarreraConUnInstanteAnteriorNoRompeElCheckDeFechas() throws Exception {
        long ana = user("ana");
        long serie = serie("Serie");
        CountDownLatch aInserted = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Boolean> a = pool.submit(() -> tx().execute(status -> {
                boolean created = ratings().saveSeriesRating(ana, serie, 4, BASE.plusSeconds(10));
                aInserted.countDown();
                waitUntilSomeoneWaitsForALock();
                return created;
            }));
            assertTrue(aInserted.await(10, TimeUnit.SECONDS), "A no llegó a insertar");
            Future<Boolean> b = pool.submit(() -> tx().execute(
                    status -> ratings().saveSeriesRating(ana, serie, 1, BASE)));

            assertTrue(a.get(20, TimeUnit.SECONDS), "A crea la nota");
            assertFalse(b.get(20, TimeUnit.SECONDS), "B la encuentra hecha y la cambia");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(Optional.of(1), ratings().findSeriesRating(ana, serie));
        assertEquals(List.of(BASE.plusSeconds(10), BASE.plusSeconds(10)),
                dates("user_series_ratings", "series_id", ana, serie));
    }

    /**
     * Carga real: en cada ronda, ocho transacciones votan a la vez por
     * <b>primera</b> vez el mismo título con el mismo usuario (cada una con una
     * nota). Ninguna falla, exactamente una dice haberla creado, queda una
     * sola fila y su nota es una de las enviadas; el resumen cuenta una
     * valoración.
     */
    @Test
    void ochoPrimerosVotosSimultaneosDejanUnaSolaFila() throws Exception {
        int threads = 8;
        long ana = user("ana");
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int round = 1; round <= 10; round++) {
                long movie = movie("Pelicula " + round);
                CyclicBarrier start = new CyclicBarrier(threads);
                List<Future<Boolean>> results = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    int rating = t % RatingRepository.MAX_RATING + 1;
                    int offset = t;
                    Callable<Boolean> vote = () -> {
                        start.await(10, TimeUnit.SECONDS);
                        return tx().execute(status -> ratings().saveMovieRating(ana, movie, rating,
                                BASE.plusSeconds(offset)));
                    };
                    results.add(pool.submit(vote));
                }
                int created = 0;
                for (Future<Boolean> result : results) {
                    if (result.get(30, TimeUnit.SECONDS)) {
                        created++;
                    }
                }

                assertEquals(1, created, "ronda " + round);
                assertEquals(1, rows("user_movie_ratings", "movie_id", movie), "ronda " + round);
                int rating = ratings().findMovieRating(ana, movie).orElseThrow();
                assertTrue(rating >= 1 && rating <= 5, "ronda " + round + ": " + rating);
                assertEquals(new RatingSummary(1, rating), ratings().getMovieRatingSummary(movie), "ronda " + round);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Muchos usuarios distintos votando a la vez el mismo título (el caso de
     * un estreno): cada uno deja su fila, ninguno bloquea ni pisa a otro y el
     * resumen cuenta y suma exactamente lo enviado.
     */
    @Test
    void muchosUsuariosVotandoALaVezElMismoTituloSeSumanTodos() throws Exception {
        int threads = 16;
        long movie = movie("Estreno");
        List<Long> users = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            users.add(user("votante" + i));
        }
        CyclicBarrier start = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        long expectedSum = 0;
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                long userId = users.get(t);
                int rating = t % RatingRepository.MAX_RATING + 1;
                expectedSum += rating;
                results.add(pool.submit(() -> {
                    start.await(10, TimeUnit.SECONDS);
                    return tx().execute(status -> ratings().saveMovieRating(userId, movie, rating, BASE));
                }));
            }
            Set<Boolean> outcomes = new HashSet<>();
            for (Future<Boolean> result : results) {
                outcomes.add(result.get(30, TimeUnit.SECONDS));
            }
            assertEquals(Set.of(true), outcomes, "cada usuario crea su propia nota");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(new RatingSummary(threads, expectedSum), ratings().getMovieRatingSummary(movie));
    }

    /**
     * Espera (como mucho 10 s) a que alguna sesión de esta base de datos esté
     * bloqueada esperando un cerrojo: la señal de que B ya está detenida en su
     * {@code INSERT}. Se ejecuta en el hilo de A, así que consulta por la
     * conexión de A (que no espera a nadie); como PostgreSQL congela la vista
     * de {@code pg_stat_activity} durante la transacción, cada vuelta la
     * refresca con {@code pg_stat_clear_snapshot()}. Copia de la de
     * {@code PostgresWatchProgressIntegrationTest}.
     */
    private void waitUntilSomeoneWaitsForALock() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            jdbc.execute("SELECT pg_stat_clear_snapshot()");
            Integer waiting = jdbc.queryForObject("SELECT COUNT(*) FROM pg_stat_activity"
                    + " WHERE datname = current_database() AND wait_event_type = 'Lock'", Integer.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw new IllegalStateException("B no llegó a bloquearse esperando a A");
    }
}
