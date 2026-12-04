/**
 * Tests de los textos y rutas de las valoraciones (`lib/ratings.ts`).
 *
 * Protegen el formato que ve el usuario (coma decimal, singular/plural, «la
 * tuya»), las rutas del contrato con el backend (película y serie) y que la
 * línea de estado nombra exactamente el botón que hay que pulsar.
 */
import { describe, expect, it } from 'vitest';
import {
  SAVE_RATING_LABEL,
  formatRatingAverage,
  formatRatingCount,
  myRatingPath,
  ratingGoneOnSaveMessage,
  ratingStatusText,
  starLabel,
  titleRatingPath,
} from './ratings';

describe('rutas', () => {
  it('lectura pública por título y escritura bajo /users/me (id del token, nunca otro usuario)', () => {
    expect(titleRatingPath('movie', 7)).toBe('/movies/7/rating');
    expect(titleRatingPath('series', 7)).toBe('/series/7/rating');
    expect(myRatingPath('movie', 7)).toBe('/users/me/ratings/movies/7');
    expect(myRatingPath('series', 7)).toBe('/users/me/ratings/series/7');
  });
});

describe('formatRatingAverage', () => {
  it.each([
    [4.2, '4,2'],
    [4, '4,0'],
    [5, '5,0'],
    [1, '1,0'],
    [3.5, '3,5'],
  ])('%s → «%s» (coma decimal y siempre un decimal)', (average, text) => {
    expect(formatRatingAverage(average)).toBe(text);
  });
});

describe('formatRatingCount', () => {
  it('singular y plural', () => {
    expect(formatRatingCount(1)).toBe('1 valoración');
    expect(formatRatingCount(2)).toBe('2 valoraciones');
    expect(formatRatingCount(12)).toBe('12 valoraciones');
  });

  it('«(la tuya)» solo si la única valoración es la del usuario', () => {
    expect(formatRatingCount(1, true)).toBe('1 valoración (la tuya)');
    expect(formatRatingCount(3, true)).toBe('3 valoraciones');
  });

  it('los miles con el separador español', () => {
    expect(formatRatingCount(12345)).toBe('12.345 valoraciones');
  });
});

describe('starLabel', () => {
  it('«1 estrella» en singular y el resto en plural', () => {
    expect([1, 2, 3, 4, 5].map(starLabel)).toEqual(['1 estrella', '2 estrellas', '3 estrellas', '4 estrellas', '5 estrellas']);
  });
});

describe('ratingStatusText', () => {
  it('sin nota: dice cómo ponerla', () => {
    expect(ratingStatusText(null, undefined)).toBe('Aún no le has puesto nota: elige de 1 a 5 estrellas.');
  });

  it('con nota: la dice', () => {
    expect(ratingStatusText(4, undefined)).toBe('Tu nota: 4 de 5.');
  });

  it('con una estrella elegida sin guardar: nombra el botón exacto', () => {
    expect(ratingStatusText(null, 2)).toBe(`Has elegido 2 de 5. Pulsa «${SAVE_RATING_LABEL}» para que cuente en la media.`);
    expect(ratingStatusText(4, 2)).toBe(
      `Has elegido 2 de 5 (tu nota guardada es 4). Pulsa «${SAVE_RATING_LABEL}» para cambiarla.`,
    );
    expect(SAVE_RATING_LABEL).toBe('Guardar valoración');
  });
});

describe('avisos de 404', () => {
  it('una película «ya no está en el catálogo»; una serie, «ya no está disponible» (puede estar oculta)', () => {
    expect(ratingGoneOnSaveMessage('movie')).toBe(
      'Esta película ya no está en el catálogo, así que no se ha guardado tu valoración.',
    );
    expect(ratingGoneOnSaveMessage('series')).toBe(
      'Esta serie ya no está disponible, así que no se ha guardado tu valoración.',
    );
  });
});
