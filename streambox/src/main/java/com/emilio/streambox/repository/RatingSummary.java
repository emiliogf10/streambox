package com.emilio.streambox.repository;

/**
 * Resumen de las valoraciones de un título (película o serie): cuántas tiene
 * y la suma de sus notas. Lo devuelven
 * {@link RatingRepository#getMovieRatingSummary(long)} y
 * {@link RatingRepository#getSeriesRatingSummary(long)}.
 *
 * <h2>Por qué la suma y no la media</h2>
 * <p>
 * La media la calcula el servicio ({@code sum / count}, redondeada a un
 * decimal) y no la base de datos, porque {@code AVG} no da lo mismo en los dos
 * motores: en H2, {@code AVG} de una columna {@code SMALLINT} devuelve un
 * {@code SMALLINT} y <b>trunca</b> (4 y 5 darían 4, no 4,5), mientras que
 * PostgreSQL devuelve un {@code numeric} con decimales. Con la suma y el
 * recuento enteros, el resultado es exacto en los dos y el redondeo se decide
 * en un único sitio (Java).
 * </p>
 *
 * <p>
 * Son {@code long} porque la suma de un {@code SMALLINT} es {@code BIGINT} en
 * los dos motores; con notas de 1 a 5, un {@code int} bastaría hasta unos 400
 * millones de valoraciones, pero así no hay que pensarlo.
 * </p>
 *
 * @param count número de valoraciones del título ({@code 0} si no tiene ninguna,
 *              o si el título no existe)
 * @param sum   suma de las notas ({@code 0} si no hay ninguna); siempre entre
 *              {@code count × }{@value RatingRepository#MIN_RATING} y
 *              {@code count × }{@value RatingRepository#MAX_RATING}, porque la
 *              base de datos solo admite notas de ese rango
 */
public record RatingSummary(long count, long sum) {

    /** El resumen de un título sin valoraciones. */
    public static final RatingSummary EMPTY = new RatingSummary(0, 0);

    /**
     * Comprueba que la suma es coherente con el recuento (lo que sale de la
     * base de datos siempre lo cumple: el {@code CHECK} de la {@code V17} solo
     * admite notas de {@value RatingRepository#MIN_RATING} a
     * {@value RatingRepository#MAX_RATING}). Así un error al construirlo a mano
     * (en un test o en un servicio) salta aquí y no como una media imposible.
     *
     * @throws IllegalArgumentException si el recuento es negativo o la suma no
     *                                  cabe en ese rango
     */
    public RatingSummary {
        if (count < 0 || sum < count * RatingRepository.MIN_RATING || sum > count * RatingRepository.MAX_RATING) {
            throw new IllegalArgumentException("Resumen de valoraciones imposible: " + count + " valoraciones que suman "
                    + sum);
        }
    }

    /**
     * Si el título no tiene ninguna valoración (el servicio responde
     * {@code average: null}).
     *
     * @return {@code true} si {@link #count()} es cero
     */
    public boolean isEmpty() {
        return count == 0;
    }
}
