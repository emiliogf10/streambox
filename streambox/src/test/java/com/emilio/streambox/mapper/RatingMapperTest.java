package com.emilio.streambox.mapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigDecimal;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.emilio.streambox.dto.TitleRatingResponse;
import com.emilio.streambox.repository.RatingSummary;

/**
 * Tests unitarios de {@link RatingMapper}: el cálculo de la nota media (el
 * único sitio donde se hace, para películas y series).
 *
 * <p>
 * Se compara con {@link BigDecimal#equals}, que también exige la escala: así
 * se comprueba a la vez el valor y que siempre lleva un decimal ({@code 5.0},
 * no {@code 5}).
 * </p>
 */
class RatingMapperTest {

    /** Sin valoraciones no hay media: {@code null}, nunca un 0 que se leería como «muy mala». */
    @Test
    void sinValoracionesLaMediaEsNull() {
        TitleRatingResponse response = RatingMapper.toResponse(RatingSummary.EMPTY, null);

        assertNull(response.average());
        assertEquals(0, response.count());
        assertNull(response.userRating());
    }

    /**
     * Media = suma / recuento, a un decimal y con la mitad hacia arriba. El caso
     * 89/20 = 4,45 es el que fallaría con {@code double} (4,4499999… bajaría a
     * 4,4).
     */
    @ParameterizedTest(name = "{0} valoraciones que suman {1} → {2}")
    @CsvSource({
            "1, 5, 5.0",     // una sola nota: con su decimal
            "2, 9, 4.5",     // 4 y 5: la mitad exacta sube
            "3, 13, 4.3",    // 4, 4 y 5 = 4,333…
            "3, 14, 4.7",    // 4, 5 y 5 = 4,666…
            "3, 10, 3.3",    // 3, 3 y 4 = 3,333…
            "20, 89, 4.5",   // 4,45: HALF_UP exacto con BigDecimal
            "20, 87, 4.4",   // 4,35 → 4,4
            "4, 4, 1.0",     // todas de una estrella
            "7, 35, 5.0"     // todas de cinco
    })
    void laMediaSeRedondeaAUnDecimalConLaMitadHaciaArriba(long count, long sum, String expected) {
        TitleRatingResponse response = RatingMapper.toResponse(new RatingSummary(count, sum), null);

        assertEquals(new BigDecimal(expected), response.average());
        assertEquals(count, response.count());
    }

    /** La nota propia pasa tal cual: el mapper no la mezcla con la media. */
    @Test
    void laNotaDelUsuarioPasaTalCual() {
        TitleRatingResponse response = RatingMapper.toResponse(new RatingSummary(3, 13), 2);

        assertEquals(2, response.userRating());
        assertEquals(new BigDecimal("4.3"), response.average());
        assertEquals(3, response.count());
    }
}
