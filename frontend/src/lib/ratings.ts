/**
 * Valoraciones de 1 a 5 estrellas: rutas de la API y textos que comparten el
 * hook (`useTitleRating`) y el componente (`TitleRatingSection`).
 *
 * Están aquí, y no dentro del componente, para probarlos sin montar nada y para
 * que los avisos del hook y los textos de la sección no se contradigan.
 */
import type { RatingValue } from './types';
import type { TitleKind } from './titleLists';

/** Las cinco notas posibles, de menor a mayor (el orden de las estrellas). */
export const RATING_VALUES: readonly RatingValue[] = [1, 2, 3, 4, 5];

/** Segmento de la ruta de cada tipo de título (`/movies/…`, `/series/…`). */
const SEGMENT: Record<TitleKind, string> = { movie: 'movies', series: 'series' };

/** `GET` de las valoraciones de un título (relativo a `/api`). */
export function titleRatingPath(kind: TitleKind, id: number): string {
  return `/${SEGMENT[kind]}/${id}/rating`;
}

/** `PUT` (poner o cambiar) y `DELETE` (quitar) de la nota del usuario de la sesión (relativo a `/api`). */
export function myRatingPath(kind: TitleKind, id: number): string {
  return `/users/me/ratings/${SEGMENT[kind]}/${id}`;
}

/**
 * Un decimal con coma, como se escribe en español («4,2», «5,0»). Siempre con
 * un decimal, aunque sea cero: así «4,0» y «4,2» se leen como la misma clase de
 * dato y la cifra no cambia de ancho al llegar una valoración nueva.
 */
const AVERAGE_FORMAT = new Intl.NumberFormat('es-ES', { minimumFractionDigits: 1, maximumFractionDigits: 1 });

/** Nota media con coma decimal: `4.2` → «4,2». */
export function formatRatingAverage(average: number): string {
  return AVERAGE_FORMAT.format(average);
}

/**
 * Cuántas valoraciones hay, en singular o plural: «1 valoración», «12 valoraciones».
 * Si la única es la del usuario, lo dice («1 valoración (la tuya)»): así nadie
 * cree que la media de «5,0» es la opinión de otra persona.
 *
 * @param count número de valoraciones
 * @param onlyYours `true` si la única valoración es la del usuario de la sesión
 */
export function formatRatingCount(count: number, onlyYours = false): string {
  if (count === 1) return onlyYours ? '1 valoración (la tuya)' : '1 valoración';
  return `${count.toLocaleString('es-ES')} valoraciones`;
}

/** Nombre accesible de cada estrella: «1 estrella», «2 estrellas»… */
export function starLabel(value: number): string {
  return value === 1 ? '1 estrella' : `${value} estrellas`;
}

/** «esta película» / «esta serie», para los textos de la sección. */
export function thisTitle(kind: TitleKind): string {
  return kind === 'movie' ? 'esta película' : 'esta serie';
}

/**
 * Por qué el título ya no responde (404). Una película solo puede haberse
 * borrado; una serie puede haberse borrado u ocultado (sin episodios, la API
 * no las distingue), de ahí «ya no está disponible». Mismo criterio que los
 * avisos de «Me gusta» (`likeGoneMessage`).
 */
export function titleGoneText(kind: TitleKind): string {
  return kind === 'movie' ? 'Esta película ya no está en el catálogo' : 'Esta serie ya no está disponible';
}

/** Aviso al guardar la nota: dice que ya cuenta en la media que ven todos. */
export function ratingSavedMessage(rating: RatingValue): string {
  return `Valoración guardada: ${rating} de 5. Ya cuenta en la nota media.`;
}

/** Aviso al quitar la nota. */
export const RATING_REMOVED_MESSAGE = 'Has quitado tu valoración. Ya no cuenta en la nota media.';

/** Aviso si al guardar la nota el título ya no existe (404). */
export function ratingGoneOnSaveMessage(kind: TitleKind): string {
  return `${titleGoneText(kind)}, así que no se ha guardado tu valoración.`;
}

/** Aviso si al quitar la nota el título ya no existe (404). */
export function ratingGoneOnRemoveMessage(kind: TitleKind): string {
  return `${titleGoneText(kind)}, así que ya no se puede cambiar su valoración.`;
}

/** Texto del botón de guardar la nota (lo cita también {@link ratingStatusText}: tienen que coincidir). */
export const SAVE_RATING_LABEL = 'Guardar valoración';

/**
 * Explicación bajo «Tu valoración»: para qué sirve la nota y en qué se
 * diferencia de «Me gusta», que está en la cabecera de la misma página.
 */
export const RATING_HINT =
  'Tu nota se suma a la media que ven todos. «Me gusta» es aparte: es lo que usamos para recomendarte títulos.';

/**
 * Línea de estado de «Tu valoración»: qué nota hay guardada y, si se ha elegido
 * otra, que falta guardarla (con el nombre exacto del botón). Nunca deja al
 * usuario sin saber qué hacer: sin nota, dice cómo ponerla.
 *
 * @param saved nota guardada (`null` = ninguna)
 * @param chosen estrella elegida y aún sin guardar (`undefined` = ninguna)
 */
export function ratingStatusText(saved: RatingValue | null, chosen: RatingValue | undefined): string {
  if (chosen !== undefined) {
    return saved === null
      ? `Has elegido ${chosen} de 5. Pulsa «${SAVE_RATING_LABEL}» para que cuente en la media.`
      : `Has elegido ${chosen} de 5 (tu nota guardada es ${saved}). Pulsa «${SAVE_RATING_LABEL}» para cambiarla.`;
  }
  return saved === null ? 'Aún no le has puesto nota: elige de 1 a 5 estrellas.' : `Tu nota: ${saved} de 5.`;
}

/** Aviso de fallo al guardar (si el error no trae su propio mensaje). */
export const RATING_SAVE_FAILED = 'No se pudo guardar tu valoración.';

/** Aviso de fallo al quitar (si el error no trae su propio mensaje). */
export const RATING_REMOVE_FAILED = 'No se pudo quitar tu valoración.';
