package com.emilio.streambox.controller;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.emilio.streambox.dto.RatingRequest;
import com.emilio.streambox.dto.TitleRatingResponse;
import com.emilio.streambox.security.AuthenticatedUser;
import com.emilio.streambox.service.RatingService;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import jakarta.validation.Valid;

/**
 * Controlador REST de la nota propia del usuario autenticado
 * ({@code /api/users/me/ratings}): poner, cambiar y quitar sus estrellas a una
 * película o a una serie. La lectura de la media (con su nota) está en el
 * catálogo: {@code GET /api/movies/{id}/rating} ({@link MovieController}) y
 * {@code GET /api/series/{id}/rating} ({@link SeriesController}).
 *
 * <p>
 * Todas las operaciones usan el id del token ({@code @AuthenticationPrincipal});
 * no hay ninguna ruta con el id de otro usuario, así que nadie puede ver ni
 * tocar la nota ajena. {@code SecurityConfig} no tiene una regla propia para
 * estas rutas: caen en {@code anyRequest().authenticated()}, como el resto de
 * {@code /api/users/me/**}. Las dos son escrituras: con la cookie de sesión
 * exigen {@code X-Requested-With} (403 {@code CSRF_REJECTED}; lo documenta en
 * OpenAPI {@code CookieAuthOperationCustomizer}).
 * </p>
 *
 * <p>
 * <b>Por qué {@code PUT} y {@code DELETE} con 200 y cuerpo.</b> La nota es un
 * estado («le pongo un 4») que cada envío sustituye: repetir la misma petición
 * deja el mismo resultado, que es la semántica de {@code PUT}; quitarla, la de
 * {@code DELETE}. A diferencia del «me gusta» (204), responden con el resumen
 * del título ya actualizado ({@link TitleRatingResponse}): la media cambia con
 * el voto, y así el cliente la pinta sin pedirla otra vez.
 * </p>
 */
@SecurityRequirement(name = "bearerAuth")
@RestController
@RequestMapping("/api/users/me/ratings")
public class RatingController {

    /** Respuesta 400 de los votos. */
    private static final String INVALID_RATING_DESCRIPTION = "Id no válido, o nota ausente o fuera de 1..5 "
            + "(VALIDATION_ERROR, con el detalle en validationErrors.rating: «" + RatingRequest.RATING_REQUIRED_MESSAGE
            + "» o «" + RatingRequest.RATING_RANGE_MESSAGE + "»), o una nota que no es un número entero (un "
            + "decimal como 4.5, un texto como \"5\" o un booleano: MALFORMED_REQUEST)";

    /** Respuesta 400 de las rutas con un id en la ruta y sin cuerpo. */
    private static final String INVALID_ID_DESCRIPTION = "El id no es un número entero válido";

    /** Respuesta 200 de los votos. */
    private static final String RATED_DESCRIPTION = "Nota guardada: el resumen del título ya actualizado, con "
            + "userRating = la nota nueva";

    /** Respuesta 200 de quitar la nota. */
    private static final String REMOVED_DESCRIPTION = "Nota quitada (o no había ninguna): el resumen del título "
            + "ya actualizado, con userRating = null";

    /** Respuesta 404 de las series (las ocultas son indistinguibles de las inexistentes). */
    private static final String SERIES_NOT_FOUND_DESCRIPTION = "Serie no encontrada: no existe o no tiene "
            + "episodios, sin distinguir entre ambos casos";

    private final RatingService ratingService;

    /**
     * Crea el controlador de valoraciones.
     *
     * @param ratingService servicio con la lógica de las valoraciones
     */
    public RatingController(RatingService ratingService) {
        this.ratingService = ratingService;
    }

    /**
     * Pone o cambia la nota del usuario a una película.
     *
     * @param movieId   identificador de la película
     * @param request   nota de 1 a 5
     * @param principal usuario autenticado
     * @return el resumen de la película ya actualizado
     */
    @PutMapping("/movies/{movieId}")
    @Operation(summary = "Pone o cambia mi nota a una película", description = "Guarda la nota (de 1 a 5 "
            + "estrellas) del usuario autenticado a la película, sustituyendo la anterior si la había. Es "
            + "idempotente. Responde con la nota media, el recuento y la nota propia ya actualizados. Las "
            + "estrellas son independientes del «me gusta»: votar no lo da ni lo quita y no cambia las "
            + "recomendaciones.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = RATED_DESCRIPTION),
            @ApiResponse(responseCode = "400", description = INVALID_RATING_DESCRIPTION),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "404", description = "Película no encontrada")
    })
    public TitleRatingResponse rateMovie(
            @PathVariable Long movieId,
            @Valid @RequestBody RatingRequest request,
            @AuthenticationPrincipal AuthenticatedUser principal) {

        return ratingService.rateMovie(principal.id(), movieId, request);
    }

    /**
     * Quita la nota del usuario a una película.
     *
     * @param movieId   identificador de la película
     * @param principal usuario autenticado
     * @return el resumen de la película ya actualizado
     */
    @DeleteMapping("/movies/{movieId}")
    @Operation(summary = "Quita mi nota a una película", description = "Borra la nota del usuario autenticado "
            + "a la película, que deja de contar en la media. Es idempotente: si no tenía nota, responde igual. "
            + "Una película inexistente da 404 (la respuesta lleva su media).")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = REMOVED_DESCRIPTION),
            @ApiResponse(responseCode = "400", description = INVALID_ID_DESCRIPTION),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "404", description = "Película no encontrada")
    })
    public TitleRatingResponse removeMovieRating(
            @PathVariable Long movieId,
            @AuthenticationPrincipal AuthenticatedUser principal) {

        return ratingService.removeMovieRating(principal.id(), movieId);
    }

    /**
     * Pone o cambia la nota del usuario a una serie con episodios.
     *
     * @param seriesId  identificador de la serie
     * @param request   nota de 1 a 5
     * @param principal usuario autenticado
     * @return el resumen de la serie ya actualizado
     */
    @PutMapping("/series/{seriesId}")
    @Operation(summary = "Pone o cambia mi nota a una serie", description = "Guarda la nota (de 1 a 5 "
            + "estrellas) del usuario autenticado a la serie, sustituyendo la anterior si la había. Es "
            + "idempotente. Responde con la nota media, el recuento y la nota propia ya actualizados. Solo se "
            + "admiten series con episodios. Las estrellas son independientes del «me gusta».")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = RATED_DESCRIPTION),
            @ApiResponse(responseCode = "400", description = INVALID_RATING_DESCRIPTION),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "404", description = SERIES_NOT_FOUND_DESCRIPTION)
    })
    public TitleRatingResponse rateSeries(
            @PathVariable Long seriesId,
            @Valid @RequestBody RatingRequest request,
            @AuthenticationPrincipal AuthenticatedUser principal) {

        return ratingService.rateSeries(principal.id(), seriesId, request);
    }

    /**
     * Quita la nota del usuario a una serie con episodios.
     *
     * @param seriesId  identificador de la serie
     * @param principal usuario autenticado
     * @return el resumen de la serie ya actualizado
     */
    @DeleteMapping("/series/{seriesId}")
    @Operation(summary = "Quita mi nota a una serie", description = "Borra la nota del usuario autenticado a la "
            + "serie, que deja de contar en la media. Es idempotente: si no tenía nota, responde igual. Una serie "
            + "inexistente o sin episodios da el mismo 404.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = REMOVED_DESCRIPTION),
            @ApiResponse(responseCode = "400", description = INVALID_ID_DESCRIPTION),
            @ApiResponse(responseCode = "401", description = "El usuario no está autenticado"),
            @ApiResponse(responseCode = "404", description = SERIES_NOT_FOUND_DESCRIPTION)
    })
    public TitleRatingResponse removeSeriesRating(
            @PathVariable Long seriesId,
            @AuthenticationPrincipal AuthenticatedUser principal) {

        return ratingService.removeSeriesRating(principal.id(), seriesId);
    }
}
