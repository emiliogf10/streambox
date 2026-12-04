package com.emilio.streambox.service;

import java.time.Clock;
import java.util.function.Supplier;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.emilio.streambox.dto.RatingRequest;
import com.emilio.streambox.dto.TitleRatingResponse;
import com.emilio.streambox.exception.MovieNotFoundException;
import com.emilio.streambox.exception.SeriesNotFoundException;
import com.emilio.streambox.exception.UserNotFoundException;
import com.emilio.streambox.mapper.RatingMapper;
import com.emilio.streambox.repository.EpisodeRepository;
import com.emilio.streambox.repository.MovieRepository;
import com.emilio.streambox.repository.RatingRepository;

/**
 * Servicio de las <b>valoraciones de 1 a 5 estrellas</b> de películas y series:
 * la nota media que ven todos ({@code GET /api/movies/{id}/rating},
 * {@code GET /api/series/{id}/rating}) y la nota propia del usuario
 * autenticado ({@code PUT}/{@code DELETE /api/users/me/ratings/...}).
 *
 * <p><b>Contrato</b></p>
 * <ul>
 * <li><b>Las estrellas conviven con el «me gusta»</b> ({@link LikeService}) y no
 * lo sustituyen: votar no da ni quita «me gusta» y las recomendaciones no usan
 * las notas.</li>
 * <li><b>Leer, poner y quitar devuelven lo mismo</b>: el resumen del título
 * ({@link TitleRatingResponse}) ya actualizado, leído en la misma transacción
 * que la escritura. Así el cliente pinta la media nueva sin otra petición, y la
 * media que ve incluye su propio voto.</li>
 * <li><b>Poner es un <i>upsert</i></b> ({@code PUT}): la primera vez crea la
 * nota y después la cambia; repetirlo no es un error.</li>
 * <li><b>Quitar es idempotente</b>: 200 aunque no hubiera nota. A diferencia
 * del «me gusta», <b>sí da 404 si el título no existe</b>: la respuesta lleva
 * la media del título, y no hay media que dar de algo que no existe (ni de una
 * serie oculta, que no debe delatarse).</li>
 * <li><b>Series ocultas</b> (sin episodios): en las tres operaciones, el mismo
 * 404 y el mismo cuerpo que una serie inexistente, como en el resto de rutas
 * públicas ({@code existsBySeriesId}, igual que {@link SeriesService} y
 * {@link LikeService}). Sus valoraciones se conservan en la base de datos y
 * vuelven a verse si la serie recupera algún episodio.</li>
 * <li>El id del usuario sale siempre del token: no hay ninguna ruta con el id
 * de otro usuario, y de los demás solo se publica el agregado.</li>
 * </ul>
 *
 * <p><b>Coste.</b> Leer: tres consultas (existencia, resumen y nota propia),
 * todas por clave o por el índice {@code (título, nota)} de la {@code V17}.
 * Poner: existencia, {@code UPDATE} (y el {@code INSERT} solo la primera vez) y
 * resumen; la nota propia no se vuelve a leer porque es la que se acaba de
 * escribir (la fila queda bloqueada por esta transacción hasta el
 * {@code commit}, así que nadie puede cambiarla entre medias). Quitar:
 * existencia, {@code DELETE} y resumen.</p>
 *
 * <p><b>Carreras.</b> Si el título se borra entre la comprobación y el voto, la
 * clave foránea rechaza el {@code INSERT} y se traduce al mismo 404 (ver
 * {@link #translateSaveViolation}); si se borra después, la cascada de la
 * {@code V17} se lleva sus notas. Si a una serie le quitan el último episodio
 * justo entre la comprobación y el voto, la nota se guarda (como un «me gusta»
 * en el mismo caso) y queda oculta con la serie: no merece un bloqueo.</p>
 *
 * <p>La fecha de cada voto sale del {@link Clock} de la aplicación (el mismo
 * bean que usa el resto de servicios), no de la base de datos, para que los
 * tests la controlen.</p>
 */
@Service
public class RatingService {

    /** Mensaje del 404 de una película: el mismo que su detalle ({@code MovieService}). */
    static final String MOVIE_NOT_FOUND = "Película no encontrada";

    private final RatingRepository ratingRepository;
    private final MovieRepository movieRepository;
    private final EpisodeRepository episodeRepository;
    private final Clock clock;

    /**
     * Crea el servicio de valoraciones.
     *
     * @param ratingRepository  acceso a las tablas de valoraciones ({@code V17})
     * @param movieRepository   existencia de las películas
     * @param episodeRepository visibilidad de las series (una serie es visible si tiene algún episodio)
     * @param clock             reloj de la aplicación (fecha de cada voto)
     */
    public RatingService(
            RatingRepository ratingRepository,
            MovieRepository movieRepository,
            EpisodeRepository episodeRepository,
            Clock clock) {

        this.ratingRepository = ratingRepository;
        this.movieRepository = movieRepository;
        this.episodeRepository = episodeRepository;
        this.clock = clock;
    }

    // ------------------------------------------------------------------
    // Películas
    // ------------------------------------------------------------------

    /**
     * Valoraciones de una película: media, recuento y la nota del usuario.
     *
     * @param userId  identificador del usuario autenticado
     * @param movieId identificador de la película
     * @return el resumen, con {@code userRating = null} si no la ha valorado
     * @throws MovieNotFoundException si la película no existe
     */
    @Transactional(readOnly = true)
    public TitleRatingResponse getMovieRating(Long userId, Long movieId) {

        requireMovie(movieId);
        return RatingMapper.toResponse(ratingRepository.getMovieRatingSummary(movieId),
                ratingRepository.findMovieRating(userId, movieId).orElse(null));
    }

    /**
     * Pone o cambia la nota del usuario a una película.
     *
     * @param userId  identificador del usuario autenticado
     * @param movieId identificador de la película
     * @param request nota de 1 a 5 (ya validada)
     * @return el resumen ya actualizado, con {@code userRating} = la nota nueva
     * @throws MovieNotFoundException si la película no existe (o se borra durante la petición)
     * @throws UserNotFoundException  si la cuenta se borró durante la petición
     */
    @Transactional
    public TitleRatingResponse rateMovie(Long userId, Long movieId, RatingRequest request) {

        requireMovie(movieId);
        int rating = request.rating();
        try {
            ratingRepository.saveMovieRating(userId, movieId, rating, clock.instant());
        } catch (DataIntegrityViolationException e) {
            // Sin más consultas: en PostgreSQL la transacción ya está abortada.
            throw translateSaveViolation(e, RatingRepository.MOVIE_RATINGS_USER_FK, RatingService::movieNotFound);
        }
        return RatingMapper.toResponse(ratingRepository.getMovieRatingSummary(movieId), rating);
    }

    /**
     * Quita la nota del usuario a una película. Idempotente: si no tenía, no
     * cambia nada y responde igual.
     *
     * @param userId  identificador del usuario autenticado
     * @param movieId identificador de la película
     * @return el resumen ya actualizado, con {@code userRating = null}
     * @throws MovieNotFoundException si la película no existe
     */
    @Transactional
    public TitleRatingResponse removeMovieRating(Long userId, Long movieId) {

        requireMovie(movieId);
        ratingRepository.deleteMovieRating(userId, movieId);
        return RatingMapper.toResponse(ratingRepository.getMovieRatingSummary(movieId), null);
    }

    // ------------------------------------------------------------------
    // Series
    // ------------------------------------------------------------------

    /**
     * Valoraciones de una serie <b>visible</b>: media, recuento y la nota del
     * usuario.
     *
     * @param userId   identificador del usuario autenticado
     * @param seriesId identificador de la serie
     * @return el resumen, con {@code userRating = null} si no la ha valorado
     * @throws SeriesNotFoundException si la serie no existe o no tiene episodios
     */
    @Transactional(readOnly = true)
    public TitleRatingResponse getSeriesRating(Long userId, Long seriesId) {

        requireVisibleSeries(seriesId);
        return RatingMapper.toResponse(ratingRepository.getSeriesRatingSummary(seriesId),
                ratingRepository.findSeriesRating(userId, seriesId).orElse(null));
    }

    /**
     * Pone o cambia la nota del usuario a una serie visible.
     *
     * @param userId   identificador del usuario autenticado
     * @param seriesId identificador de la serie
     * @param request  nota de 1 a 5 (ya validada)
     * @return el resumen ya actualizado, con {@code userRating} = la nota nueva
     * @throws SeriesNotFoundException si la serie no existe, no tiene episodios o se borra durante la petición
     * @throws UserNotFoundException   si la cuenta se borró durante la petición
     */
    @Transactional
    public TitleRatingResponse rateSeries(Long userId, Long seriesId, RatingRequest request) {

        requireVisibleSeries(seriesId);
        int rating = request.rating();
        try {
            ratingRepository.saveSeriesRating(userId, seriesId, rating, clock.instant());
        } catch (DataIntegrityViolationException e) {
            // Sin más consultas: en PostgreSQL la transacción ya está abortada.
            throw translateSaveViolation(e, RatingRepository.SERIES_RATINGS_USER_FK, RatingService::seriesNotFound);
        }
        return RatingMapper.toResponse(ratingRepository.getSeriesRatingSummary(seriesId), rating);
    }

    /**
     * Quita la nota del usuario a una serie visible. Idempotente.
     *
     * <p>
     * Una serie oculta da 404 aunque el usuario la hubiera valorado: la
     * respuesta lleva su media, y responder 200 delataría que existe. Su nota
     * se conserva y podrá quitarla si la serie vuelve a ser visible.
     * </p>
     *
     * @param userId   identificador del usuario autenticado
     * @param seriesId identificador de la serie
     * @return el resumen ya actualizado, con {@code userRating = null}
     * @throws SeriesNotFoundException si la serie no existe o no tiene episodios
     */
    @Transactional
    public TitleRatingResponse removeSeriesRating(Long userId, Long seriesId) {

        requireVisibleSeries(seriesId);
        ratingRepository.deleteSeriesRating(userId, seriesId);
        return RatingMapper.toResponse(ratingRepository.getSeriesRatingSummary(seriesId), null);
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    /**
     * Comprueba que la película existe antes de leer o escribir: el
     * repositorio de valoraciones no lo hace (una película inexistente tendría
     * un resumen vacío, no un error).
     */
    private void requireMovie(Long movieId) {

        if (!movieRepository.existsById(movieId)) {
            throw movieNotFound();
        }
    }

    /**
     * Comprueba que la serie es visible. {@code existsBySeriesId} responde a la
     * vez si existe y si tiene episodios (un episodio implica su serie, por la
     * clave foránea), así que una serie oculta y una inexistente dan
     * exactamente la misma excepción con el mismo mensaje.
     */
    private void requireVisibleSeries(Long seriesId) {

        if (!episodeRepository.existsBySeriesId(seriesId)) {
            throw seriesNotFound();
        }
    }

    private static MovieNotFoundException movieNotFound() {
        return new MovieNotFoundException(MOVIE_NOT_FOUND);
    }

    private static SeriesNotFoundException seriesNotFound() {
        return new SeriesNotFoundException(SeriesService.SERIES_NOT_FOUND);
    }

    /**
     * Traduce la violación de integridad de un voto.
     *
     * <p>
     * Mismo criterio que {@link LikeService} y {@link WatchProgressService}: la
     * validación del DTO ya cumple el {@code CHECK} de la nota, así que lo
     * esperable es una <b>clave foránea</b> ({@code 23503}; {@code 23506} en
     * H2) porque algo se borró durante la petición. La del usuario es «Usuario
     * no encontrado» (decir «Película no encontrada» sería falso); cualquier
     * otra, el 404 del título. Lo demás se relanza y acaba en un 500 genérico
     * con la traza en el log, porque sería un fallo de programación.
     * </p>
     *
     * <p>
     * En PostgreSQL esa excepción deja la transacción abortada: aquí no se
     * consulta nada más, se decide solo con el {@code SQLSTATE} y el nombre de
     * la restricción (que con {@code JdbcClient} sale del mensaje del driver;
     * ver {@link SqlStates#isForeignKeyViolation}).
     * </p>
     *
     * @param error          excepción lanzada por el repositorio
     * @param userConstraint nombre de la clave foránea hacia {@code users}
     * @param titleNotFound  404 del título
     * @return la excepción a lanzar; si no es reconocida, el propio {@code error}
     */
    private static RuntimeException translateSaveViolation(DataIntegrityViolationException error,
            String userConstraint, Supplier<RuntimeException> titleNotFound) {

        if (SqlStates.isForeignKeyViolation(error, userConstraint)) {
            return new UserNotFoundException("Usuario no encontrado");
        }
        String sqlState = SqlStates.find(error);
        if (SqlStates.FOREIGN_KEY_VIOLATION.equals(sqlState)
                || SqlStates.H2_FOREIGN_KEY_PARENT_MISSING.equals(sqlState)) {
            return titleNotFound.get();
        }
        return error;
    }
}
