package com.emilio.streambox.dto;

import com.emilio.streambox.repository.RatingRepository;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

/**
 * Nota que el usuario autenticado pone (o cambia) a una película o a una serie
 * ({@code PUT /api/users/me/ratings/movies/{id}} y
 * {@code PUT /api/users/me/ratings/series/{id}}).
 *
 * <p>
 * <b>Solo un número entero de 1 a 5.</b> Los límites salen de
 * {@link RatingRepository#MIN_RATING} y {@link RatingRepository#MAX_RATING},
 * que son los del {@code CHECK} de la {@code V17}: así la validación del DTO y
 * la base de datos no pueden quedar desalineadas. Un decimal ({@code 4.5}), un
 * texto ({@code "5"}) o un booleano se rechazan antes de llegar aquí con 400
 * {@code MALFORMED_REQUEST} (ver {@code StrictJsonScalarsConfig} y
 * {@code spring.jackson.deserialization.accept-float-as-int=false}): Jackson no
 * los convierte. No hay medias estrellas.
 * </p>
 *
 * <p>
 * <b>Por qué {@code Integer} y no {@code int}.</b> Con un primitivo, un cuerpo
 * {@code {}} o {@code {"rating": null}} llegaría como {@code 0} y el mensaje
 * sería «la nota mínima es 1», engañoso; con {@code Integer} el
 * {@code @NotNull} responde «La nota es obligatoria».
 * </p>
 *
 * @param rating nota de 1 a 5 estrellas
 */
public record RatingRequest(

        @Schema(description = "Nota de 1 a 5 estrellas, número entero (sin medias estrellas)", example = "4",
                minimum = "" + RatingRepository.MIN_RATING, maximum = "" + RatingRepository.MAX_RATING,
                requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull(message = RatingRequest.RATING_REQUIRED_MESSAGE)
        @Min(value = RatingRepository.MIN_RATING, message = RatingRequest.RATING_RANGE_MESSAGE)
        @Max(value = RatingRepository.MAX_RATING, message = RatingRequest.RATING_RANGE_MESSAGE)
        Integer rating) {

    /** Mensaje de error si falta la nota. Público para que los tests comparen el texto exacto. */
    public static final String RATING_REQUIRED_MESSAGE = "La nota es obligatoria";

    /**
     * Mensaje de error de una nota fuera de rango. El mismo para el mínimo y el
     * máximo: al usuario le sirve saber el rango entero, no qué extremo ha
     * cruzado.
     */
    public static final String RATING_RANGE_MESSAGE = "La nota debe estar entre " + RatingRepository.MIN_RATING
            + " y " + RatingRepository.MAX_RATING + " estrellas";
}
