package com.emilio.streambox.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;

import com.emilio.streambox.dto.RatingRequest;
import com.emilio.streambox.dto.TitleRatingResponse;
import com.emilio.streambox.exception.MovieNotFoundException;
import com.emilio.streambox.exception.SeriesNotFoundException;
import com.emilio.streambox.exception.UserNotFoundException;
import com.emilio.streambox.repository.EpisodeRepository;
import com.emilio.streambox.repository.MovieRepository;
import com.emilio.streambox.repository.RatingRepository;
import com.emilio.streambox.repository.RatingSummary;

/**
 * Tests unitarios de {@link RatingService} con los repositorios simulados.
 *
 * <p>
 * Fijan lo que con una base de datos real es difícil de provocar o de ver: que
 * sin título (o con una serie oculta) no se toca la tabla de valoraciones, que
 * la fecha sale del {@link Clock}, que tras votar no se vuelve a leer la nota
 * propia (es la que se acaba de escribir) y la traducción de cada violación de
 * integridad del voto (la del usuario borrado durante la petición, la del
 * título y una inesperada), <b>sin ninguna consulta más</b> después (en
 * PostgreSQL la transacción ya está abortada). Las violaciones se fabrican
 * como las entrega Spring con {@code JdbcClient}, sin Hibernate: el
 * {@link SQLException} del driver directamente, con la restricción en el
 * mensaje.
 * </p>
 */
class RatingServiceTest {

    private static final Long USER = 7L;
    private static final Long TITLE = 42L;
    private static final Instant NOW = Instant.parse("2026-12-02T10:15:30Z");

    /** 4, 4 y 5: media 4,3. */
    private static final RatingSummary THREE_VOTES = new RatingSummary(3, 13);

    private RatingRepository ratingRepository;
    private MovieRepository movieRepository;
    private EpisodeRepository episodeRepository;
    private RatingService service;

    @BeforeEach
    void setUp() {
        ratingRepository = mock(RatingRepository.class);
        movieRepository = mock(MovieRepository.class);
        episodeRepository = mock(EpisodeRepository.class);
        service = new RatingService(ratingRepository, movieRepository, episodeRepository,
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    // ------------------------------------------------------------------
    // Películas
    // ------------------------------------------------------------------

    @Test
    void leerLasValoracionesDeUnaPeliculaDevuelveMediaRecuentoYNotaPropia() {
        when(movieRepository.existsById(TITLE)).thenReturn(true);
        when(ratingRepository.getMovieRatingSummary(TITLE)).thenReturn(THREE_VOTES);
        when(ratingRepository.findMovieRating(USER, TITLE)).thenReturn(Optional.of(5));

        assertEquals(new TitleRatingResponse(new BigDecimal("4.3"), 3, 5), service.getMovieRating(USER, TITLE));
    }

    @Test
    void sinNotaPropiaUserRatingEsNull() {
        when(movieRepository.existsById(TITLE)).thenReturn(true);
        when(ratingRepository.getMovieRatingSummary(TITLE)).thenReturn(RatingSummary.EMPTY);
        when(ratingRepository.findMovieRating(USER, TITLE)).thenReturn(Optional.empty());

        assertEquals(new TitleRatingResponse(null, 0, null), service.getMovieRating(USER, TITLE));
    }

    /** Una película inexistente da 404 en las tres operaciones sin tocar las valoraciones. */
    @Test
    void unaPeliculaInexistenteDa404EnTodoSinTocarLasValoraciones() {
        for (Runnable operation : new Runnable[] {
                () -> service.getMovieRating(USER, TITLE),
                () -> service.rateMovie(USER, TITLE, new RatingRequest(4)),
                () -> service.removeMovieRating(USER, TITLE) }) {
            MovieNotFoundException error = assertThrows(MovieNotFoundException.class, operation::run);
            assertEquals("Película no encontrada", error.getMessage());
        }
        verifyNoInteractions(ratingRepository);
    }

    /**
     * Votar guarda la nota con la hora del reloj y devuelve el resumen leído
     * después; la nota propia es la recién escrita, sin volver a leerla.
     */
    @Test
    void votarUnaPeliculaGuardaConLaHoraDelRelojYDevuelveElResumenActualizado() {
        when(movieRepository.existsById(TITLE)).thenReturn(true);
        when(ratingRepository.getMovieRatingSummary(TITLE)).thenReturn(THREE_VOTES);

        TitleRatingResponse response = service.rateMovie(USER, TITLE, new RatingRequest(4));

        assertEquals(new TitleRatingResponse(new BigDecimal("4.3"), 3, 4), response);
        verify(ratingRepository).saveMovieRating(USER, TITLE, 4, NOW);
        verify(ratingRepository).getMovieRatingSummary(TITLE);
        verifyNoMoreInteractions(ratingRepository);
    }

    /** Quitar borra y devuelve el resumen con {@code userRating = null}, hubiera nota o no. */
    @ParameterizedTest
    @ValueSource(ints = { 0, 1 })
    void quitarLaNotaDeUnaPeliculaDevuelveElResumenSinNotaPropia(int deletedRows) {
        when(movieRepository.existsById(TITLE)).thenReturn(true);
        when(ratingRepository.deleteMovieRating(USER, TITLE)).thenReturn(deletedRows);
        when(ratingRepository.getMovieRatingSummary(TITLE)).thenReturn(new RatingSummary(2, 9));

        assertEquals(new TitleRatingResponse(new BigDecimal("4.5"), 2, null), service.removeMovieRating(USER, TITLE));
        verify(ratingRepository).deleteMovieRating(USER, TITLE);
    }

    /** La película se borra entre la comprobación y el {@code INSERT} (PostgreSQL y H2). */
    @ParameterizedTest
    @ValueSource(strings = { "23503", "23506" })
    void laClaveForaneaDeLaPeliculaSeTraduceA404SinMasConsultas(String sqlState) {
        when(movieRepository.existsById(TITLE)).thenReturn(true);
        when(ratingRepository.saveMovieRating(USER, TITLE, 4, NOW))
                .thenThrow(violation(sqlState, RatingRepository.MOVIE_RATINGS_MOVIE_FK));

        MovieNotFoundException error = assertThrows(MovieNotFoundException.class,
                () -> service.rateMovie(USER, TITLE, new RatingRequest(4)));

        assertEquals("Película no encontrada", error.getMessage());
        verify(ratingRepository, never()).getMovieRatingSummary(anyLong());
    }

    /** La cuenta se borró durante la petición: decir «Película no encontrada» sería falso. */
    @ParameterizedTest
    @ValueSource(strings = { "23503", "23506" })
    void laClaveForaneaDelUsuarioSeTraduceAUsuarioNoEncontrado(String sqlState) {
        when(movieRepository.existsById(TITLE)).thenReturn(true);
        when(ratingRepository.saveMovieRating(USER, TITLE, 4, NOW))
                .thenThrow(violation(sqlState, RatingRepository.MOVIE_RATINGS_USER_FK));

        UserNotFoundException error = assertThrows(UserNotFoundException.class,
                () -> service.rateMovie(USER, TITLE, new RatingRequest(4)));

        assertEquals("Usuario no encontrado", error.getMessage());
        verify(ratingRepository, never()).getMovieRatingSummary(anyLong());
    }

    /** Una violación inesperada (aquí un CHECK) no se disfraza de 404: sale tal cual (500). */
    @Test
    void otraViolacionSeRelanzaTalCual() {
        DataIntegrityViolationException unexpected = violation("23514", "ck_movie_ratings_rating");
        when(movieRepository.existsById(TITLE)).thenReturn(true);
        when(ratingRepository.saveMovieRating(USER, TITLE, 4, NOW)).thenThrow(unexpected);

        assertSame(unexpected, assertThrows(DataIntegrityViolationException.class,
                () -> service.rateMovie(USER, TITLE, new RatingRequest(4))));
    }

    // ------------------------------------------------------------------
    // Series
    // ------------------------------------------------------------------

    @Test
    void leerLasValoracionesDeUnaSerieVisible() {
        when(episodeRepository.existsBySeriesId(TITLE)).thenReturn(true);
        when(ratingRepository.getSeriesRatingSummary(TITLE)).thenReturn(new RatingSummary(1, 3));
        when(ratingRepository.findSeriesRating(USER, TITLE)).thenReturn(Optional.empty());

        assertEquals(new TitleRatingResponse(new BigDecimal("3.0"), 1, null), service.getSeriesRating(USER, TITLE));
    }

    /**
     * Sin episodios = inexistente: el mismo mensaje que el detalle en las tres
     * operaciones, sin tocar las valoraciones (ni siquiera leerlas: el resumen
     * de una serie oculta no debe salir).
     */
    @Test
    void unaSerieOcultaOInexistenteDa404EnTodoSinTocarLasValoraciones() {
        for (Runnable operation : new Runnable[] {
                () -> service.getSeriesRating(USER, TITLE),
                () -> service.rateSeries(USER, TITLE, new RatingRequest(4)),
                () -> service.removeSeriesRating(USER, TITLE) }) {
            SeriesNotFoundException error = assertThrows(SeriesNotFoundException.class, operation::run);
            assertEquals(SeriesService.SERIES_NOT_FOUND, error.getMessage());
        }
        verifyNoInteractions(ratingRepository);
    }

    @Test
    void votarUnaSerieGuardaConLaHoraDelRelojYDevuelveElResumenActualizado() {
        when(episodeRepository.existsBySeriesId(TITLE)).thenReturn(true);
        when(ratingRepository.getSeriesRatingSummary(TITLE)).thenReturn(new RatingSummary(2, 9));

        assertEquals(new TitleRatingResponse(new BigDecimal("4.5"), 2, 5),
                service.rateSeries(USER, TITLE, new RatingRequest(5)));
        verify(ratingRepository).saveSeriesRating(USER, TITLE, 5, NOW);
        verify(ratingRepository).getSeriesRatingSummary(TITLE);
        verifyNoMoreInteractions(ratingRepository);
    }

    @Test
    void quitarLaNotaDeUnaSerieDevuelveElResumenSinNotaPropia() {
        when(episodeRepository.existsBySeriesId(TITLE)).thenReturn(true);
        when(ratingRepository.getSeriesRatingSummary(TITLE)).thenReturn(RatingSummary.EMPTY);

        assertEquals(new TitleRatingResponse(null, 0, null), service.removeSeriesRating(USER, TITLE));
        verify(ratingRepository).deleteSeriesRating(USER, TITLE);
    }

    @ParameterizedTest
    @ValueSource(strings = { "23503", "23506" })
    void laClaveForaneaDeLaSerieSeTraduceA404(String sqlState) {
        when(episodeRepository.existsBySeriesId(TITLE)).thenReturn(true);
        when(ratingRepository.saveSeriesRating(USER, TITLE, 3, NOW))
                .thenThrow(violation(sqlState, RatingRepository.SERIES_RATINGS_SERIES_FK));

        SeriesNotFoundException error = assertThrows(SeriesNotFoundException.class,
                () -> service.rateSeries(USER, TITLE, new RatingRequest(3)));

        assertEquals(SeriesService.SERIES_NOT_FOUND, error.getMessage());
        verify(ratingRepository, never()).getSeriesRatingSummary(anyLong());
    }

    @Test
    void laClaveForaneaDelUsuarioEnSeriesSeTraduceAUsuarioNoEncontrado() {
        when(episodeRepository.existsBySeriesId(TITLE)).thenReturn(true);
        when(ratingRepository.saveSeriesRating(USER, TITLE, 3, NOW))
                .thenThrow(violation("23503", RatingRepository.SERIES_RATINGS_USER_FK));

        assertThrows(UserNotFoundException.class, () -> service.rateSeries(USER, TITLE, new RatingRequest(3)));
        verify(ratingRepository, never()).getSeriesRatingSummary(anyLong());
    }

    /**
     * Votar no toca el «me gusta»: las estrellas conviven con él. Del
     * repositorio de películas (que también da y quita los «me gusta») solo se
     * usa la comprobación de existencia.
     */
    @Test
    void votarSoloConsultaLaExistenciaDelTitulo() {
        when(movieRepository.existsById(TITLE)).thenReturn(true);
        when(ratingRepository.getMovieRatingSummary(TITLE)).thenReturn(new RatingSummary(1, 4));

        service.rateMovie(USER, TITLE, new RatingRequest(4));

        verify(movieRepository).existsById(TITLE);
        verifyNoMoreInteractions(movieRepository);
        verifyNoInteractions(episodeRepository);
        verify(ratingRepository, never()).saveSeriesRating(anyLong(), anyLong(), anyInt(), any());
    }

    /**
     * Fabrica la violación como la entrega Spring para una sentencia de
     * {@code JdbcClient}: el {@link SQLException} del driver directamente
     * (sin Hibernate), con el nombre de la restricción en el mensaje, como lo
     * escriben PostgreSQL y H2.
     */
    private static DataIntegrityViolationException violation(String sqlState, String constraintName) {
        SQLException driver = new SQLException("violación de la restricción \"" + constraintName + "\"", sqlState);
        return new DataIntegrityViolationException("PreparedStatementCallback; SQL [INSERT ...]", driver);
    }
}
