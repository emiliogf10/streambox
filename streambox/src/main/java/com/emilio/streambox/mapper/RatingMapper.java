package com.emilio.streambox.mapper;

import java.math.BigDecimal;
import java.math.RoundingMode;

import com.emilio.streambox.dto.TitleRatingResponse;
import com.emilio.streambox.repository.RatingSummary;

/**
 * Convierte el resumen de valoraciones de un título ({@link RatingSummary}) y
 * la nota del usuario en el DTO de la API ({@link TitleRatingResponse}).
 *
 * <p>
 * Aquí se calcula la <b>nota media</b>, en un único sitio para películas y
 * series. La base de datos solo devuelve recuento y suma (ver
 * {@link RatingSummary}: {@code AVG} trunca en H2), así que la media es
 * {@code suma / recuento} con {@link BigDecimal}, redondeada a
 * {@value #AVERAGE_SCALE} decimal con {@link RoundingMode#HALF_UP} (el redondeo
 * «de toda la vida»: 4,45 → 4,5). Nada de {@code double}: con él, 4,45 se
 * guarda como 4,4499999… y redondearía hacia abajo.
 * </p>
 */
public final class RatingMapper {

    /** Decimales de la media: los que muestra la interfaz («4,3 de 5»). */
    public static final int AVERAGE_SCALE = 1;

    private RatingMapper() {
        // Clase de utilidad: no se instancia
    }

    /**
     * Valoraciones de un título vistas por un usuario.
     *
     * @param summary    recuento y suma de las notas del título
     * @param userRating nota del usuario autenticado, o {@code null} si no lo ha valorado
     * @return el DTO, con {@code average = null} si no hay valoraciones
     */
    public static TitleRatingResponse toResponse(RatingSummary summary, Integer userRating) {

        return new TitleRatingResponse(average(summary), summary.count(), userRating);
    }

    /**
     * Nota media redondeada a {@value #AVERAGE_SCALE} decimal ({@code HALF_UP}).
     * Siempre con esa escala, también si es exacta (5 → {@code 5.0}), para que
     * el JSON tenga siempre la misma forma.
     *
     * @param summary recuento y suma de las notas
     * @return la media, o {@code null} si el recuento es cero (no hay media que
     *         mostrar; un 0 se leería como «lo han puesto fatal»)
     */
    public static BigDecimal average(RatingSummary summary) {

        if (summary.isEmpty()) {
            return null;
        }
        return BigDecimal.valueOf(summary.sum())
                .divide(BigDecimal.valueOf(summary.count()), AVERAGE_SCALE, RoundingMode.HALF_UP);
    }
}
