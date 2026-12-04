package com.emilio.streambox.dto;

import java.math.BigDecimal;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Valoraciones de una película o de una serie, vistas por el usuario
 * autenticado: la nota media de todos, cuántos la han valorado y la nota
 * propia ({@code GET /api/movies/{id}/rating}, {@code GET /api/series/{id}/rating}
 * y la respuesta de {@code PUT}/{@code DELETE /api/users/me/ratings/...}).
 *
 * <p>
 * <b>Por qué {@link BigDecimal} y no {@code double}.</b> La media se redondea a
 * un decimal en el servidor ({@code HALF_UP}: 4, 4 y 5 dan 4,3; 4 y 5 dan 4,5).
 * Con {@code double}, valores como 4,45 no tienen representación exacta y el
 * redondeo podría bajar donde debe subir; con {@link BigDecimal} el cálculo es
 * exacto y Jackson lo escribe como número JSON ({@code 4.3}, nunca
 * {@code "4.3"}). El cliente solo lo formatea (con coma decimal).
 * </p>
 *
 * <p>
 * <b>{@code userRating} es siempre la del token</b>: no hay ninguna ruta con
 * el id de otro usuario, así que nadie puede ver la nota ajena; de los demás
 * solo se publica el agregado.
 * </p>
 *
 * @param average    nota media redondeada a un decimal, o {@code null} si nadie
 *                   lo ha valorado ({@code count == 0})
 * @param count      número de valoraciones
 * @param userRating nota del usuario autenticado (1..5), o {@code null} si no
 *                   lo ha valorado
 */
public record TitleRatingResponse(
        @Schema(types = { "number", "null" },
                description = "Nota media de todos los usuarios, de 1.0 a 5.0, redondeada a un decimal (la mitad "
                        + "hacia arriba: 4, 4 y 5 dan 4.3; 4 y 5 dan 4.5). null si nadie lo ha valorado (count = 0)",
                example = "4.3")
        BigDecimal average,
        @Schema(description = "Número de usuarios que lo han valorado", example = "3")
        long count,
        @Schema(types = { "integer", "null" }, format = "int32",
                description = "Nota que le ha puesto el usuario autenticado (de 1 a 5), o null si no lo ha "
                        + "valorado. Nunca es la de otro usuario", example = "4")
        Integer userRating) {
}
