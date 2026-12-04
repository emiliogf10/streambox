package com.emilio.streambox.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.InvalidDataAccessApiUsageException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import com.emilio.streambox.service.SqlStates;

/**
 * Casos de prueba de las <b>valoraciones de 1 a 5 estrellas</b> ({@code V17}:
 * {@code user_movie_ratings} y {@code user_series_ratings}), escritos
 * <strong>una sola vez</strong> y ejecutados en los dos motores: H2
 * ({@link RatingRepositoryIntegrationTest}) y PostgreSQL real
 * ({@code PostgresRatingIntegrationTest}, que además prueba la carrera de dos
 * primeros votos). Mismo patrón que {@link WatchProgressQueryContract}.
 *
 * <p>
 * Qué se prueba de {@link RatingRepository}: el <i>upsert</i> (el primer voto
 * inserta, los siguientes cambian la nota y conservan {@code created_at}, sin
 * tocar a otros usuarios ni al otro tipo de título), el recorte de
 * {@code updated_at} cuando llega un voto con un instante anterior, el borrado
 * idempotente, la lectura de la nota propia, el resumen (recuento y suma
 * exactos, sin el truncado de {@code AVG} en H2), las notas fuera de rango, las
 * claves foráneas con su {@code SQLSTATE} y su nombre, y las cascadas al
 * borrar usuario, película y serie. Las fechas se pasan explícitas (el servicio
 * las tomará de su {@code Clock}).
 * </p>
 */
public interface RatingQueryContract {

    /** Instante base de las fechas fijadas a mano. */
    Instant BASE = Instant.parse("2026-12-01T00:00:00Z");

    // ------------------------------------------------------------------
    // Lo que aporta cada motor
    // ------------------------------------------------------------------

    /** @return el repositorio bajo prueba */
    RatingRepository ratings();

    /** @return acceso JDBC directo, para preparar datos y contar filas */
    JdbcTemplate jdbc();

    /** @return plantilla de transacción, como la que abrirá el servicio */
    TransactionTemplate tx();

    /** @return {@code SQLSTATE} de una clave foránea hacia una fila inexistente en este motor */
    String foreignKeyViolationState();

    // ------------------------------------------------------------------
    // Utilidades comunes (datos con SQL directo, confirmados de verdad)
    // ------------------------------------------------------------------

    /** Inserta un usuario y devuelve su id. */
    default long user(String name) {
        jdbc().update("INSERT INTO users (username, email, password, role, created_at)"
                + " VALUES (?, ?, 'p', 'USER', CURRENT_TIMESTAMP)", name, name + "@test.com");
        return jdbc().queryForObject("SELECT id FROM users WHERE username = ?", Long.class, name);
    }

    /** Inserta una película y devuelve su id. */
    default long movie(String title) {
        jdbc().update("INSERT INTO movies (title, description, duration, release_year, image_url, video_url,"
                + " created_at) VALUES (?, 'd', 100, 2000, 'https://example.com/p.jpg', NULL, CURRENT_TIMESTAMP)",
                title);
        return jdbc().queryForObject("SELECT id FROM movies WHERE title = ?", Long.class, title);
    }

    /** Inserta una serie (sin episodios) y devuelve su id. */
    default long serie(String title) {
        jdbc().update("INSERT INTO series (title, description, release_year, image_url, created_at)"
                + " VALUES (?, 'd', 2010, 'https://example.com/s.jpg', CURRENT_TIMESTAMP)", title);
        return jdbc().queryForObject("SELECT id FROM series WHERE title = ?", Long.class, title);
    }

    /** Vota una película en su propia transacción. */
    default boolean rateMovie(long userId, long movieId, int rating, Instant at) {
        return tx().execute(status -> ratings().saveMovieRating(userId, movieId, rating, at));
    }

    /** Vota una serie en su propia transacción. */
    default boolean rateSeries(long userId, long seriesId, int rating, Instant at) {
        return tx().execute(status -> ratings().saveSeriesRating(userId, seriesId, rating, at));
    }

    /** Quita la nota de una película en su propia transacción; devuelve las filas borradas. */
    default int unrateMovie(long userId, long movieId) {
        return tx().execute(status -> ratings().deleteMovieRating(userId, movieId));
    }

    /** Quita la nota de una serie en su propia transacción; devuelve las filas borradas. */
    default int unrateSeries(long userId, long seriesId) {
        return tx().execute(status -> ratings().deleteSeriesRating(userId, seriesId));
    }

    /** Filas de una tabla de valoraciones que cumplen {@code column = value}. */
    default int rows(String table, String column, long value) {
        return jdbc().queryForObject("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = ?",
                Integer.class, value);
    }

    /** Las dos fechas de una fila, como {@code [created_at, updated_at]}. */
    default List<Instant> dates(String table, String column, long userId, long titleId) {
        return jdbc().queryForObject("SELECT created_at, updated_at FROM " + table + " WHERE user_id = ? AND "
                + column + " = ?", (rs, row) -> List.of(rs.getObject(1, OffsetDateTime.class).toInstant(),
                        rs.getObject(2, OffsetDateTime.class).toInstant()), userId, titleId);
    }

    // ------------------------------------------------------------------
    // Votar y leer la nota propia
    // ------------------------------------------------------------------

    /**
     * El primer voto inserta ({@code true}) y los siguientes cambian la nota
     * ({@code false}) dejando una sola fila por usuario y título; la nota de
     * otro usuario no se mezcla.
     */
    @Test
    default void elPrimerVotoInsertaYLosSiguientesCambianLaNota() {
        long ana = user("ana");
        long bea = user("bea");
        long movie = movie("Pelicula");
        long serie = serie("Serie");

        assertTrue(rateMovie(ana, movie, 3, BASE));
        assertFalse(rateMovie(ana, movie, 5, BASE.plusSeconds(60)));
        assertTrue(rateMovie(bea, movie, 1, BASE));
        assertTrue(rateSeries(ana, serie, 4, BASE));
        assertFalse(rateSeries(ana, serie, 2, BASE.plusSeconds(5)));

        assertEquals(Optional.of(5), ratings().findMovieRating(ana, movie));
        assertEquals(Optional.of(1), ratings().findMovieRating(bea, movie));
        assertEquals(Optional.of(2), ratings().findSeriesRating(ana, serie));
        assertEquals(Optional.empty(), ratings().findSeriesRating(bea, serie));
        assertEquals(2, rows("user_movie_ratings", "movie_id", movie));
        assertEquals(1, rows("user_series_ratings", "series_id", serie));
    }

    /**
     * Cambiar la nota conserva {@code created_at} (la primera vez que lo
     * valoró) y mueve {@code updated_at} al instante del nuevo voto.
     */
    @Test
    default void cambiarLaNotaConservaLaFechaDeCreacionYMueveLaDeModificacion() {
        long ana = user("ana");
        long movie = movie("Pelicula");
        long serie = serie("Serie");

        rateMovie(ana, movie, 2, BASE);
        rateMovie(ana, movie, 4, BASE.plusSeconds(90));
        rateSeries(ana, serie, 2, BASE);

        assertEquals(List.of(BASE, BASE.plusSeconds(90)), dates("user_movie_ratings", "movie_id", ana, movie));
        assertEquals(List.of(BASE, BASE), dates("user_series_ratings", "series_id", ana, serie),
                "una nota recién creada tiene las dos fechas iguales");
    }

    /**
     * Un voto con un instante <b>anterior</b> a la creación de la fila (dos
     * pestañas cruzadas, o el reloj del servidor que retrocede) no falla por
     * {@code ck_*_ratings_created_at_not_after_updated_at}: la nota se cambia y
     * {@code updated_at} se queda en {@code created_at}.
     */
    @Test
    default void unVotoConUnInstanteAnteriorNoFallaYRecortaLaFecha() {
        long ana = user("ana");
        long movie = movie("Pelicula");
        long serie = serie("Serie");
        rateMovie(ana, movie, 2, BASE.plusSeconds(10));
        rateSeries(ana, serie, 2, BASE.plusSeconds(10));

        assertFalse(rateMovie(ana, movie, 5, BASE));
        assertFalse(rateSeries(ana, serie, 1, BASE));

        assertEquals(Optional.of(5), ratings().findMovieRating(ana, movie));
        assertEquals(Optional.of(1), ratings().findSeriesRating(ana, serie));
        assertEquals(List.of(BASE.plusSeconds(10), BASE.plusSeconds(10)),
                dates("user_movie_ratings", "movie_id", ana, movie));
        assertEquals(List.of(BASE.plusSeconds(10), BASE.plusSeconds(10)),
                dates("user_series_ratings", "series_id", ana, serie));
    }

    /**
     * Películas y series van en tablas distintas: una película y una serie con
     * el <b>mismo id</b> no comparten notas ni resumen.
     */
    @Test
    default void unaPeliculaYUnaSerieConElMismoIdNoSeMezclan() {
        long ana = user("ana");
        long movie = movie("Pelicula");
        long serie = serie("Serie");
        // Fuerza el mismo id: la serie recién creada pasa a tener el de la película
        jdbc().update("UPDATE series SET id = ? WHERE id = ?", movie, serie);

        rateMovie(ana, movie, 5, BASE);

        assertEquals(Optional.empty(), ratings().findSeriesRating(ana, movie));
        assertEquals(RatingSummary.EMPTY, ratings().getSeriesRatingSummary(movie));
        assertEquals(new RatingSummary(1, 5), ratings().getMovieRatingSummary(movie));
    }

    /** Leer la nota de algo que no se valoró (o que ni existe) da vacío, sin fallar. */
    @Test
    default void leerUnaNotaInexistenteDaVacio() {
        long ana = user("ana");

        assertEquals(Optional.empty(), ratings().findMovieRating(ana, movie("Sin votar")));
        assertEquals(Optional.empty(), ratings().findMovieRating(ana, Long.MAX_VALUE));
        assertEquals(Optional.empty(), ratings().findSeriesRating(ana, Long.MAX_VALUE));
        assertEquals(Optional.empty(), ratings().findMovieRating(Long.MAX_VALUE, Long.MAX_VALUE));
    }

    // ------------------------------------------------------------------
    // Resumen
    // ------------------------------------------------------------------

    /**
     * Sin valoraciones (o con un título que no existe), el resumen es
     * {@code (0, 0)}: el agregado devuelve siempre una fila y la suma nula se
     * convierte en 0.
     */
    @Test
    default void sinValoracionesElResumenEsCero() {
        assertEquals(RatingSummary.EMPTY, ratings().getMovieRatingSummary(movie("Sin votos")));
        assertEquals(RatingSummary.EMPTY, ratings().getSeriesRatingSummary(serie("Sin votos")));
        assertEquals(RatingSummary.EMPTY, ratings().getMovieRatingSummary(Long.MAX_VALUE));
    }

    /**
     * El resumen cuenta y suma solo las notas de ese título, con los cambios de
     * nota ya aplicados (una fila por usuario: cambiar de nota no cuenta dos
     * veces). 4 y 5 suman 9 en 2 valoraciones (media 4,5): la suma es exacta
     * en los dos motores, que es justo lo que {@code AVG} de un
     * {@code SMALLINT} no daría en H2 (truncaría a 4).
     */
    @Test
    default void elResumenCuentaYSumaSoloLasNotasDeEseTitulo() {
        long ana = user("ana");
        long bea = user("bea");
        long carla = user("carla");
        long movie = movie("Pelicula");
        long other = movie("Otra");
        long serie = serie("Serie");

        rateMovie(ana, movie, 1, BASE);
        rateMovie(ana, movie, 4, BASE.plusSeconds(1));
        rateMovie(bea, movie, 5, BASE);
        rateMovie(carla, other, 2, BASE);
        rateSeries(ana, serie, 3, BASE);
        rateSeries(bea, serie, 4, BASE);
        rateSeries(carla, serie, 4, BASE);

        assertEquals(new RatingSummary(2, 9), ratings().getMovieRatingSummary(movie));
        assertEquals(new RatingSummary(1, 2), ratings().getMovieRatingSummary(other));
        assertEquals(new RatingSummary(3, 11), ratings().getSeriesRatingSummary(serie));
    }

    /**
     * Con muchas notas, el resumen sigue siendo exacto: 40 usuarios votan del
     * 1 al 5 en ciclo (8 de cada), así que la suma es {@code 8 × 15 = 120}.
     */
    @Test
    default void elResumenEsExactoConMuchasNotas() {
        long movie = movie("Popular");
        for (int i = 0; i < 40; i++) {
            rateMovie(user("votante" + i), movie, i % 5 + 1, BASE.plusSeconds(i));
        }

        assertEquals(new RatingSummary(40, 120), ratings().getMovieRatingSummary(movie));
    }

    // ------------------------------------------------------------------
    // Quitar la valoración
    // ------------------------------------------------------------------

    /**
     * Quitar una nota que no existe (de un título que no valoró o que ni
     * existe) no falla: devuelve 0. Quitar una que existe devuelve 1, no toca
     * las de otros usuarios y el resumen deja de contarla.
     */
    @Test
    default void quitarLaNotaEsIdempotenteYSoloTocaLaDelUsuario() {
        long ana = user("ana");
        long bea = user("bea");
        long movie = movie("Pelicula");
        long serie = serie("Serie");
        rateMovie(ana, movie, 5, BASE);
        rateMovie(bea, movie, 3, BASE);
        rateSeries(bea, serie, 2, BASE);

        assertEquals(0, unrateSeries(ana, serie));
        assertEquals(0, unrateMovie(ana, Long.MAX_VALUE));
        assertEquals(1, unrateMovie(ana, movie));
        assertEquals(0, unrateMovie(ana, movie));

        assertEquals(Optional.empty(), ratings().findMovieRating(ana, movie));
        assertEquals(new RatingSummary(1, 3), ratings().getMovieRatingSummary(movie));
        assertEquals(Optional.of(2), ratings().findSeriesRating(bea, serie));
        assertEquals(1, unrateSeries(bea, serie));
        assertEquals(RatingSummary.EMPTY, ratings().getSeriesRatingSummary(serie));
    }

    // ------------------------------------------------------------------
    // Errores
    // ------------------------------------------------------------------

    /**
     * Las notas límite (1 y 5) se guardan; fuera de rango (0, 6, negativas o
     * enormes) el repositorio las rechaza <b>antes</b> de ir a la base de datos
     * con {@link InvalidDataAccessApiUsageException} (la
     * {@link IllegalArgumentException} original traducida por
     * {@code @Repository}), sin dejar fila.
     */
    @Test
    default void lasNotasFueraDeRangoSeRechazanSinTocarLaBaseDeDatos() {
        long ana = user("ana");
        long movie = movie("Pelicula");
        long serie = serie("Serie");

        assertTrue(rateMovie(ana, movie, RatingRepository.MIN_RATING, BASE));
        assertFalse(rateMovie(ana, movie, RatingRepository.MAX_RATING, BASE));
        assertEquals(Optional.of(5), ratings().findMovieRating(ana, movie));

        for (int invalid : new int[] { 0, 6, -1, 40_000, Integer.MIN_VALUE, Integer.MAX_VALUE }) {
            assertThrows(InvalidDataAccessApiUsageException.class, () -> rateMovie(ana, movie, invalid, BASE),
                    "nota " + invalid);
            assertThrows(InvalidDataAccessApiUsageException.class, () -> rateSeries(ana, serie, invalid, BASE),
                    "nota " + invalid);
        }
        assertEquals(Optional.of(5), ratings().findMovieRating(ana, movie), "la nota buena no cambia");
        assertEquals(0, rows("user_series_ratings", "series_id", serie));
    }

    /**
     * {@code ON CONFLICT DO NOTHING} solo ignora el duplicado: votar un título
     * (o con un usuario) que no existe falla con la violación de clave foránea
     * ({@code 23503} en PostgreSQL, {@code 23506} en H2) y el nombre de la
     * restricción, que es lo que usará el servicio para distinguir «el título
     * ya no existe» (404) de «la cuenta ya no existe».
     */
    @Test
    default void votarUnTituloOConUnUsuarioInexistenteFallaPorSuClaveForanea() {
        long ana = user("ana");
        long movie = movie("Pelicula");
        long serie = serie("Serie");

        assertForeignKey(RatingRepository.MOVIE_RATINGS_MOVIE_FK, () -> rateMovie(ana, Long.MAX_VALUE, 3, BASE));
        assertForeignKey(RatingRepository.MOVIE_RATINGS_USER_FK, () -> rateMovie(Long.MAX_VALUE, movie, 3, BASE));
        assertForeignKey(RatingRepository.SERIES_RATINGS_SERIES_FK, () -> rateSeries(ana, Long.MAX_VALUE, 3, BASE));
        assertForeignKey(RatingRepository.SERIES_RATINGS_USER_FK, () -> rateSeries(Long.MAX_VALUE, serie, 3, BASE));
        assertEquals(0, rows("user_movie_ratings", "user_id", ana));
        assertEquals(0, rows("user_series_ratings", "user_id", ana));
    }

    /**
     * Lanza el voto y comprueba que lo rechaza la clave foránea indicada, con
     * su {@code SQLSTATE} y su nombre en el mensaje del driver (con
     * {@code JdbcClient} no hay excepción de Hibernate que traiga el nombre:
     * es lo que mira {@code SqlStates.isForeignKeyViolation}).
     */
    private void assertForeignKey(String constraint, Runnable vote) {
        DataIntegrityViolationException error = assertThrows(DataIntegrityViolationException.class, vote::run,
                constraint);
        assertEquals(foreignKeyViolationState(), SqlStates.find(error), constraint + ": " + error.getMessage());
        assertTrue(error.getMessage().toLowerCase(Locale.ROOT).contains(constraint), error.getMessage());
    }

    // ------------------------------------------------------------------
    // Borrado en cascada
    // ------------------------------------------------------------------

    /**
     * Borrar una película o una serie borra sus valoraciones por la cascada de
     * la base de datos, sin tocar las de otros títulos; borrar un usuario
     * borra todas las suyas y ninguna de otro usuario (y el resumen de los
     * títulos que votó se recalcula solo).
     */
    @Test
    default void borrarUnTituloOUnUsuarioBorraSusValoraciones() {
        long ana = user("ana");
        long bea = user("bea");
        long keptMovie = movie("Se queda");
        long doomedMovie = movie("Se borra");
        long keptSeries = serie("Serie que se queda");
        long doomedSeries = serie("Serie que se borra");
        for (long user : new long[] { ana, bea }) {
            rateMovie(user, keptMovie, 4, BASE);
            rateMovie(user, doomedMovie, 4, BASE);
            rateSeries(user, keptSeries, 2, BASE);
            rateSeries(user, doomedSeries, 2, BASE);
        }

        jdbc().update("DELETE FROM movies WHERE id = ?", doomedMovie);
        jdbc().update("DELETE FROM series WHERE id = ?", doomedSeries);

        assertEquals(0, rows("user_movie_ratings", "movie_id", doomedMovie));
        assertEquals(0, rows("user_series_ratings", "series_id", doomedSeries));
        assertEquals(new RatingSummary(2, 8), ratings().getMovieRatingSummary(keptMovie));
        assertEquals(new RatingSummary(2, 4), ratings().getSeriesRatingSummary(keptSeries));

        jdbc().update("DELETE FROM users WHERE id = ?", ana);

        assertEquals(0, rows("user_movie_ratings", "user_id", ana));
        assertEquals(0, rows("user_series_ratings", "user_id", ana));
        assertEquals(new RatingSummary(1, 4), ratings().getMovieRatingSummary(keptMovie));
        assertEquals(new RatingSummary(1, 2), ratings().getSeriesRatingSummary(keptSeries));
        assertEquals(Optional.of(4), ratings().findMovieRating(bea, keptMovie));
    }
}
