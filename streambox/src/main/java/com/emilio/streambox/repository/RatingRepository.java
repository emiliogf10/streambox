package com.emilio.streambox.repository;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * Acceso a datos de las <b>valoraciones de 1 a 5 estrellas</b> (tablas
 * {@code user_movie_ratings} y {@code user_series_ratings}, migración
 * {@code V17}): la nota de cada usuario a cada película o serie y el resumen
 * (recuento y suma) con el que el servicio calcula la nota media.
 *
 * <h2>Modelo</h2>
 * <ul>
 *   <li>Una fila por (usuario, título) que se <b>sobrescribe</b> al cambiar de
 *       nota ({@link #saveMovieRating}, {@link #saveSeriesRating}):
 *       {@code created_at} es la primera vez que lo valoró y
 *       {@code updated_at}, la última vez que cambió la nota.</li>
 *   <li>Quien no ha valorado un título no tiene fila: «quitar mi valoración»
 *       es borrarla ({@link #deleteMovieRating}, {@link #deleteSeriesRating}).</li>
 *   <li>Borrar el usuario, la película o la serie borra sus valoraciones
 *       (cascadas de la {@code V17}). Una serie que se queda sin episodios
 *       conserva las suyas: ocultarlas es cosa del servicio.</li>
 *   <li>Son independientes del «me gusta» ({@code V8}): ni lo crean ni lo
 *       borran, y las recomendaciones no las usan.</li>
 * </ul>
 *
 * <h2>Por qué SQL con {@link JdbcClient} y no una entidad JPA</h2>
 * <p>
 * Igual que el progreso de visionado ({@link WatchProgressRepository}) y las
 * reservas de nombre ({@link UsernameReservationRepository}): nadie necesita
 * cargar una valoración como objeto gestionado por Hibernate. La escritura es
 * un <i>upsert</i> que tiene que ser seguro con dos votos simultáneos y las
 * lecturas son un número o un agregado, algo que una entidad no aporta (y que
 * con una colección {@code @OneToMany} obligaría a cargar todas las notas de un
 * título para contarlas). {@link JdbcClient} usa la conexión de la transacción
 * en curso, así que un voto hecho dentro de un servicio {@code @Transactional}
 * se confirma o se deshace con él.
 * </p>
 *
 * <h2>Upsert portable: UPDATE y, si no había fila, INSERT ... ON CONFLICT DO NOTHING</h2>
 * <p>
 * Lo natural en PostgreSQL sería {@code INSERT ... ON CONFLICT (...) DO
 * UPDATE}, pero <b>H2 no lo admite</b> ni en modo PostgreSQL (solo
 * {@code ON CONFLICT DO NOTHING}). {@code MERGE} funciona en los dos, pero en
 * PostgreSQL <b>no es seguro con concurrencia</b>: si dos primeros votos del
 * mismo usuario al mismo título se cruzan (doble clic, dos pestañas), los dos
 * ven «no existe», los dos insertan y uno falla con {@code 23505}. Por eso cada
 * voto hace (mismo algoritmo que {@link WatchProgressRepository}):
 * </p>
 * <ol>
 *   <li>{@code UPDATE}: si ya había nota, la cambia en <b>una sola
 *       sentencia</b> y conserva {@code created_at}.</li>
 *   <li>Si no actualizó nada, {@code INSERT ... ON CONFLICT DO NOTHING}. Si
 *       otra transacción está insertando la misma fila, PostgreSQL espera a que
 *       termine y, si confirma, no inserta nada (ni falla).</li>
 *   <li>Si tampoco insertó (perdió esa carrera), vuelve al paso 1, que ahora sí
 *       ve la fila confirmada por la otra (nivel {@code READ COMMITTED}, el de
 *       PostgreSQL y H2 por defecto). Gana el último en escribir.</li>
 * </ol>
 *
 * <h2>Seguridad: nada del usuario se concatena en el SQL</h2>
 * <p>
 * Película y serie comparten el SQL; lo único que cambia es la tabla y la
 * columna del título, que salen de un {@code enum} privado ({@link Target}) con
 * constantes. Los ids y la nota van siempre como parámetros.
 * </p>
 *
 * <h2>Errores que debe traducir el servicio</h2>
 * <ul>
 *   <li><b>Clave foránea</b> ({@code 23503}; {@code 23506} en H2) al votar: el
 *       título (o la cuenta) se borró entre la comprobación del servicio y el
 *       {@code INSERT}, o nunca existió. El nombre de la restricción
 *       ({@link #MOVIE_RATINGS_USER_FK}, {@link #SERIES_RATINGS_USER_FK}, con
 *       {@code SqlStates.isForeignKeyViolation}, que con {@code JdbcClient}
 *       lo busca en el mensaje del driver) distingue la del usuario, como en
 *       {@code WatchProgressService}. En PostgreSQL deja la transacción abortada: el
 *       servicio no debe hacer más consultas en ella tras capturarla.</li>
 *   <li>Una nota fuera de {@value #MIN_RATING}..{@value #MAX_RATING} no llega
 *       a la base de datos: este repositorio la rechaza antes (ver
 *       {@link #saveMovieRating}). El servicio debe validarla antes y responder
 *       400.</li>
 * </ul>
 *
 * <h2>«Ahora» lo pasa el llamador</h2>
 * <p>
 * {@code created_at} y {@code updated_at} son el instante del {@code Clock} de
 * la aplicación (que los tests controlan), nunca {@code now()} de la base de
 * datos.
 * </p>
 */
@Repository
public class RatingRepository {

    /** Nota mínima (una estrella). Es la del {@code CHECK} de la {@code V17}; úsala también en la validación del DTO. */
    public static final int MIN_RATING = 1;

    /** Nota máxima (cinco estrellas). Es la del {@code CHECK} de la {@code V17}; úsala también en la validación del DTO. */
    public static final int MAX_RATING = 5;

    /** Clave foránea de las valoraciones de películas hacia {@code users} (para traducir su violación). */
    public static final String MOVIE_RATINGS_USER_FK = "fk_movie_ratings_user";

    /** Clave foránea de las valoraciones de películas hacia {@code movies}. */
    public static final String MOVIE_RATINGS_MOVIE_FK = "fk_movie_ratings_movie";

    /** Clave foránea de las valoraciones de series hacia {@code users}. */
    public static final String SERIES_RATINGS_USER_FK = "fk_series_ratings_user";

    /** Clave foránea de las valoraciones de series hacia {@code series}. */
    public static final String SERIES_RATINGS_SERIES_FK = "fk_series_ratings_series";

    /**
     * Vueltas del <i>upsert</i> antes de rendirse. La segunda solo hace falta
     * si se pierde la carrera del {@code INSERT}; una tercera, si además la
     * fila ganadora se borra («Quitar mi valoración» en otra pestaña) justo
     * entre medias. Una cuarta seguida no debería ocurrir nunca.
     */
    private static final int MAX_UPSERT_ATTEMPTS = 3;

    /**
     * Tabla y columna de cada tipo de título. Es la <b>única</b> fuente de los
     * nombres que se concatenan en el SQL: son constantes, nunca datos del
     * usuario.
     */
    private enum Target {
        MOVIE("user_movie_ratings", "movie_id"),
        SERIES("user_series_ratings", "series_id");

        private final String table;
        private final String titleColumn;

        Target(String table, String titleColumn) {
            this.table = table;
            this.titleColumn = titleColumn;
        }
    }

    private final JdbcClient jdbc;

    /**
     * Crea el repositorio.
     *
     * @param jdbc cliente JDBC de Spring (autoconfigurado sobre el
     *             {@code DataSource} de la aplicación)
     */
    public RatingRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    // ------------------------------------------------------------------
    // Votar (upsert)
    // ------------------------------------------------------------------

    /**
     * Guarda la nota del usuario a una película, creándola o cambiándola.
     * Seguro con votos simultáneos (ver la clase).
     *
     * @param userId  identificador del usuario (el del token)
     * @param movieId identificador de la película
     * @param rating  nota de {@value #MIN_RATING} a {@value #MAX_RATING}
     * @param at      instante del voto (del {@code Clock} del servicio): es el
     *                {@code created_at} si la nota es nueva y el
     *                {@code updated_at} en todo caso (ver {@link #upsert})
     * @return {@code true} si la nota es nueva (primera vez que la valora);
     *         {@code false} si ya tenía una y se ha cambiado
     * @throws org.springframework.dao.InvalidDataAccessApiUsageException si la
     *         nota está fuera de rango (es la {@link IllegalArgumentException}
     *         original, traducida por {@code @Repository}; el servicio debe
     *         haberla validado antes: es un error de programación)
     * @throws org.springframework.dao.DataIntegrityViolationException si la
     *         película o el usuario no existen (clave foránea)
     */
    @Transactional
    public boolean saveMovieRating(long userId, long movieId, int rating, Instant at) {
        return upsert(Target.MOVIE, userId, movieId, rating, at);
    }

    /**
     * Guarda la nota del usuario a una serie, creándola o cambiándola. Seguro
     * con votos simultáneos (ver la clase). No comprueba si la serie tiene
     * episodios: eso lo decide el servicio antes de llamar.
     *
     * @param userId   identificador del usuario (el del token)
     * @param seriesId identificador de la serie
     * @param rating   nota de {@value #MIN_RATING} a {@value #MAX_RATING}
     * @param at       instante del voto (del {@code Clock} del servicio)
     * @return {@code true} si la nota es nueva; {@code false} si se ha cambiado
     * @throws org.springframework.dao.InvalidDataAccessApiUsageException si la
     *         nota está fuera de rango (error de programación, ver
     *         {@link #saveMovieRating})
     * @throws org.springframework.dao.DataIntegrityViolationException si la
     *         serie o el usuario no existen (clave foránea)
     */
    @Transactional
    public boolean saveSeriesRating(long userId, long seriesId, int rating, Instant at) {
        return upsert(Target.SERIES, userId, seriesId, rating, at);
    }

    /**
     * {@code UPDATE} y, si no había fila, {@code INSERT ... ON CONFLICT DO
     * NOTHING}, repetido si se pierde la carrera (ver la clase).
     *
     * <p><b>Fechas</b></p>
     * <ul>
     *   <li>{@code INSERT}: {@code created_at} y {@code updated_at} reciben
     *       {@code at}.</li>
     *   <li>{@code UPDATE}: {@code created_at} no se toca y {@code updated_at}
     *       recibe {@code at}, salvo que {@code at} sea <b>anterior</b> a
     *       {@code created_at}: entonces se queda en {@code created_at}. Pasa si
     *       dos votos se cruzan (cada uno toma su instante antes de su
     *       transacción y puede confirmar último el de instante más antiguo) o
     *       si el reloj del servidor retrocede. Sin el recorte, el voto
     *       fallaría con {@code ck_*_ratings_created_at_not_after_updated_at};
     *       con él, la nota se guarda igual (gana el último en escribir).</li>
     * </ul>
     *
     * @return {@code true} si ha insertado; {@code false} si ha actualizado
     */
    private boolean upsert(Target target, long userId, long titleId, int rating, Instant at) {
        if (rating < MIN_RATING || rating > MAX_RATING) {
            // Error de programación: el servicio valida antes. Se corta aquí para no depender del
            // tipo de error de cada motor (un 6 lo para el CHECK, pero un 40000 ni cabe en un SMALLINT).
            throw new IllegalArgumentException("La nota debe estar entre " + MIN_RATING + " y " + MAX_RATING
                    + ": " + rating);
        }
        OffsetDateTime when = utc(at);
        for (int attempt = 1; attempt <= MAX_UPSERT_ATTEMPTS; attempt++) {
            int updated = jdbc.sql("UPDATE " + target.table
                    + " SET rating = :rating,"
                    + " updated_at = CASE WHEN created_at > :at THEN created_at ELSE :at END"
                    + " WHERE user_id = :userId AND " + target.titleColumn + " = :titleId")
                    .param("rating", rating)
                    .param("at", when)
                    .param("userId", userId)
                    .param("titleId", titleId)
                    .update();
            if (updated == 1) {
                return false;
            }

            int inserted = jdbc.sql("INSERT INTO " + target.table
                    + " (user_id, " + target.titleColumn + ", rating, created_at, updated_at)"
                    + " VALUES (:userId, :titleId, :rating, :at, :at)"
                    + " ON CONFLICT DO NOTHING")
                    .param("userId", userId)
                    .param("titleId", titleId)
                    .param("rating", rating)
                    .param("at", when)
                    .update();
            if (inserted == 1) {
                return true;
            }
        }
        throw new IllegalStateException("No se ha podido guardar la valoración en " + target.table + " tras "
                + MAX_UPSERT_ATTEMPTS + " intentos");
    }

    // ------------------------------------------------------------------
    // Quitar la valoración
    // ------------------------------------------------------------------

    /**
     * Borra la nota del usuario a una película. Idempotente: si no tenía (o la
     * película no existe) no borra nada y no falla.
     *
     * @param userId  identificador del usuario
     * @param movieId identificador de la película
     * @return filas borradas (0 o 1)
     */
    @Transactional
    public int deleteMovieRating(long userId, long movieId) {
        return delete(Target.MOVIE, userId, movieId);
    }

    /**
     * Borra la nota del usuario a una serie. Idempotente.
     *
     * @param userId   identificador del usuario
     * @param seriesId identificador de la serie
     * @return filas borradas (0 o 1)
     */
    @Transactional
    public int deleteSeriesRating(long userId, long seriesId) {
        return delete(Target.SERIES, userId, seriesId);
    }

    /** {@code DELETE} por la clave primaria. */
    private int delete(Target target, long userId, long titleId) {
        return jdbc.sql("DELETE FROM " + target.table
                + " WHERE user_id = :userId AND " + target.titleColumn + " = :titleId")
                .param("userId", userId)
                .param("titleId", titleId)
                .update();
    }

    // ------------------------------------------------------------------
    // Leer
    // ------------------------------------------------------------------

    /**
     * Nota del usuario a una película.
     *
     * @param userId  identificador del usuario
     * @param movieId identificador de la película
     * @return la nota ({@value #MIN_RATING}..{@value #MAX_RATING}), o vacío si
     *         no la ha valorado (o la película no existe)
     */
    public Optional<Integer> findMovieRating(long userId, long movieId) {
        return findRating(Target.MOVIE, userId, movieId);
    }

    /**
     * Nota del usuario a una serie.
     *
     * @param userId   identificador del usuario
     * @param seriesId identificador de la serie
     * @return la nota, o vacío si no la ha valorado (o la serie no existe)
     */
    public Optional<Integer> findSeriesRating(long userId, long seriesId) {
        return findRating(Target.SERIES, userId, seriesId);
    }

    /** Búsqueda exacta por la clave primaria. */
    private Optional<Integer> findRating(Target target, long userId, long titleId) {
        return jdbc.sql("SELECT rating FROM " + target.table
                + " WHERE user_id = :userId AND " + target.titleColumn + " = :titleId")
                .param("userId", userId)
                .param("titleId", titleId)
                .query((rs, row) -> rs.getInt("rating"))
                .optional();
    }

    /**
     * Resumen de las valoraciones de una película: recuento y suma, de las que
     * el servicio saca la media (ver {@link RatingSummary} para el porqué de
     * no usar {@code AVG}).
     *
     * @param movieId identificador de la película
     * @return el resumen; {@link RatingSummary#EMPTY} si no tiene valoraciones
     *         (o la película no existe)
     */
    public RatingSummary getMovieRatingSummary(long movieId) {
        return summary(Target.MOVIE, movieId);
    }

    /**
     * Resumen de las valoraciones de una serie (también de una serie oculta:
     * decidir si se muestra es cosa del servicio).
     *
     * @param seriesId identificador de la serie
     * @return el resumen; {@link RatingSummary#EMPTY} si no tiene valoraciones
     */
    public RatingSummary getSeriesRatingSummary(long seriesId) {
        return summary(Target.SERIES, seriesId);
    }

    /**
     * Un agregado sin {@code GROUP BY}: devuelve siempre una fila, también sin
     * valoraciones ({@code COUNT} 0 y {@code SUM} nulo, de ahí el
     * {@code COALESCE}). Se resuelve con el índice
     * {@code idx_*_ratings_*_rating} (título y nota): en PostgreSQL, sin
     * visitar la tabla. El {@code CAST} deja escrito el tipo de la suma, que ya
     * es {@code BIGINT} en los dos motores.
     */
    private RatingSummary summary(Target target, long titleId) {
        return jdbc.sql("SELECT COUNT(*) AS rating_count, CAST(COALESCE(SUM(rating), 0) AS BIGINT) AS rating_sum"
                + " FROM " + target.table + " WHERE " + target.titleColumn + " = :titleId")
                .param("titleId", titleId)
                .query((rs, row) -> new RatingSummary(rs.getLong("rating_count"), rs.getLong("rating_sum")))
                .single();
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    /**
     * Pasa un {@link Instant} a {@link OffsetDateTime} en UTC: el driver de
     * PostgreSQL no admite {@code Instant} como parámetro JDBC y los dos
     * motores aceptan {@code OffsetDateTime} para {@code TIMESTAMP WITH TIME ZONE}.
     */
    private static OffsetDateTime utc(Instant instant) {
        return OffsetDateTime.ofInstant(Objects.requireNonNull(instant, "at"), ZoneOffset.UTC);
    }
}
