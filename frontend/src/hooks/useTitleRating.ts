import { useCallback, useMemo } from 'react';
import { useMutation, useMutationState, useQuery, useQueryClient } from '@tanstack/react-query';
import { useToast } from '../context/ToastContext';
import { ApiError, apiFetch, currentSessionKey, getErrorMessage } from '../lib/api';
import { loadStatusOf } from '../lib/queryClient';
import { queryKeys } from '../lib/queryKeys';
import {
  RATING_REMOVED_MESSAGE,
  RATING_REMOVE_FAILED,
  RATING_SAVE_FAILED,
  myRatingPath,
  ratingGoneOnRemoveMessage,
  ratingGoneOnSaveMessage,
  ratingSavedMessage,
  titleRatingPath,
} from '../lib/ratings';
import type { TitleKind } from '../lib/titleLists';
import type { RatingValue, TitleRating, TitleRatingRequest } from '../lib/types';

/**
 * Clave de las mutaciones de un título. Sirve para saber, desde cualquier
 * componente, si hay un cambio en vuelo para ese título (aunque lo empezara otra
 * visita a la página: salir y volver no deja pulsar dos veces).
 */
function mutationKeyOf(kind: TitleKind, id: number) {
  return ['ratings', 'change', kind, id] as const;
}

/** Lo que recibe la mutación: el título y la nota nueva (`null` = quitar la nota). */
interface ChangeVariables {
  kind: TitleKind;
  id: number;
  rating: RatingValue | null;
}

/** Lo que `onMutate` deja preparado para el resto: la sesión con la que se pulsó. */
interface ChangeContext {
  sessionKey: number;
}

/** ¿La respuesta es aún de la sesión con la que se pulsó? Sin contexto se da por buena. */
function isSameSession(context: ChangeContext | undefined): boolean {
  return context === undefined || context.sessionKey === currentSessionKey();
}

/** Clave del detalle del título (su página), para invalidarla si el servidor dice que ya no existe. */
function detailKeyOf(kind: TitleKind, id: number) {
  return kind === 'movie' ? queryKeys.movies.detail(id) : queryKeys.series.detail(id);
}

/** ¿Es el 404 de un título que ya no existe (o una serie sin episodios, que la API no distingue)? */
function isNotFound(error: unknown): boolean {
  return error instanceof ApiError && error.status === 404;
}

/** Lo que devuelve {@link useTitleRating}. */
export interface TitleRatingValue {
  /** Las valoraciones del título; `undefined` mientras cargan o si la carga falló. */
  rating: TitleRating | undefined;
  /** Estado de la carga. */
  status: 'loading' | 'ready' | 'error';
  /** Mensaje del último fallo de carga (solo con `status === 'error'`). */
  errorMessage: string;
  /** `true` si la carga falló porque el título ya no existe (404): reintentar no sirve. */
  gone: boolean;
  /** Qué cambio hay en vuelo para este título: guardar una nota, quitarla o ninguno. */
  pending: 'save' | 'remove' | null;
  /** Pone o cambia la nota del usuario. Nunca lanza: avisa con un toast. Devuelve `true` si se guardó. */
  rate: (rating: RatingValue) => Promise<boolean>;
  /** Quita la nota del usuario. Nunca lanza: avisa con un toast. Devuelve `true` si se quitó. */
  remove: () => Promise<boolean>;
  /** Vuelve a pedir las valoraciones (botón «Reintentar»). */
  reload: () => void;
}

/**
 * Valoraciones de 1 a 5 estrellas de una película o de una serie: la nota media
 * de todos, cuántas hay y la nota del usuario de la sesión. Conviven con los
 * «Me gusta» (`useLikes`) y no los sustituyen: el corazón alimenta las
 * recomendaciones; las estrellas, la nota media que ven todos.
 *
 * **Datos.** `GET /api/{movies|series}/{id}/rating`, con el `signal` de TanStack
 * (si la página se cierra, la petición se cancela). Lleva un dato PERSONAL (la
 * nota del usuario): `AuthProvider` vacía la caché en cada cambio de sesión. Un
 * 404 significa que el título ya no existe (o la serie ya no tiene episodios):
 * se invalida su página, que pasa a «no encontrada».
 *
 * **Cambios** (`PUT`/`DELETE /api/users/me/ratings/{movies|series}/{id}`, los dos
 * responden 200 con las valoraciones ya actualizadas). Al responder, se corta
 * cualquier lectura en vuelo (`cancelQueries`: traería los datos de antes del
 * cambio y los pisaría) y se guarda en la caché el objeto que da el servidor,
 * sin volver a pedirlo.
 *
 * **Por qué NO hay cambio optimista** (a diferencia de «Me gusta»):
 * - La media y el recuento dependen de las notas de los demás y del redondeo del
 *   servidor. Calcularlos aquí enseñaría, aunque fuera un instante, una cifra que
 *   nunca ha existido (y que podría no coincidir con la que llega después).
 * - La parte que el usuario sí controla, qué estrellas ha elegido, ya cambia al
 *   instante en el componente (es su selección local); lo que espera al servidor
 *   es solo «guardado», y eso lo dice el botón ocupado y el aviso final.
 * - Sin optimismo no hay nada que deshacer si falla: la nota guardada sigue
 *   siendo la de antes, y la selección queda marcada para reintentar.
 *
 * **Errores**, con `useToast()`: un 404 dice que el título ya no está disponible
 * (como `useLikes`) e invalida su página; el resto, el mensaje del `ApiError`
 * (red caída, 429 con su espera, 5xx...). Si al responder la sesión ya es otra,
 * no se toca nada: la respuesta no es de quien está ahora.
 *
 * @param kind tipo de título (`movie` o `series`)
 * @param id id del título
 */
export function useTitleRating(kind: TitleKind, id: number): TitleRatingValue {
  const toast = useToast();
  const queryClient = useQueryClient();
  const queryKey = queryKeys.ratings.title(kind, id);

  const query = useQuery({
    queryKey,
    queryFn: async ({ signal }) => {
      try {
        return await apiFetch<TitleRating>(titleRatingPath(kind, id), { signal });
      } catch (error) {
        // El título ya no existe: su página lo comprueba de nuevo y pasa a «no encontrada».
        if (isNotFound(error)) void queryClient.invalidateQueries({ queryKey: detailKeyOf(kind, id) });
        throw error;
      }
    },
  });
  const status = loadStatusOf(query);
  const errorMessage = status === 'error' ? getErrorMessage(query.error) : '';
  const gone = status === 'error' && isNotFound(query.error);
  const { refetch } = query;

  const mutationKey = mutationKeyOf(kind, id);
  // Qué cambio hay en vuelo para ESTE título, leído de la caché de mutaciones (común a todos los componentes).
  const inFlight = useMutationState<'save' | 'remove'>({
    filters: { mutationKey, status: 'pending' },
    select: (mutation) => ((mutation.state.variables as ChangeVariables | undefined)?.rating === null ? 'remove' : 'save'),
  });
  const pending = inFlight[0] ?? null;

  const { mutateAsync } = useMutation<TitleRating, unknown, ChangeVariables, ChangeContext>({
    mutationKey,
    mutationFn: (variables) =>
      variables.rating === null
        ? apiFetch<TitleRating>(myRatingPath(variables.kind, variables.id), { method: 'DELETE' })
        : apiFetch<TitleRating>(myRatingPath(variables.kind, variables.id), {
            method: 'PUT',
            body: { rating: variables.rating } satisfies TitleRatingRequest,
          }),
    onMutate: () => ({ sessionKey: currentSessionKey() }),
    onSuccess: async (data, variables, context) => {
      if (!isSameSession(context)) return;
      const key = queryKeys.ratings.title(variables.kind, variables.id);
      // Una lectura que salió antes del cambio traería las notas de antes: se corta y se guarda la respuesta.
      await queryClient.cancelQueries({ queryKey: key });
      queryClient.setQueryData<TitleRating>(key, data);
      toast.success(variables.rating === null ? RATING_REMOVED_MESSAGE : ratingSavedMessage(variables.rating));
    },
    onError: (error, variables, context) => {
      if (!isSameSession(context)) return;
      if (isNotFound(error)) {
        toast.error(
          variables.rating === null ? ratingGoneOnRemoveMessage(variables.kind) : ratingGoneOnSaveMessage(variables.kind),
        );
        void queryClient.invalidateQueries({ queryKey: detailKeyOf(variables.kind, variables.id) });
        return;
      }
      toast.errorFrom(error, variables.rating === null ? RATING_REMOVE_FAILED : RATING_SAVE_FAILED);
    },
  });

  /**
   * Lanza un cambio si no hay otro en vuelo para este título. Se mira la caché de
   * mutaciones (síncrona y común a todos los componentes): bloquea el doble clic
   * antes del siguiente render y también un cambio empezado en otra visita.
   */
  const change = useCallback(
    async (rating: RatingValue | null): Promise<boolean> => {
      if (queryClient.isMutating({ mutationKey: mutationKeyOf(kind, id) }) > 0) return false;
      return mutateAsync({ kind, id, rating }).then(
        () => true,
        () => false,
      );
    },
    [kind, id, queryClient, mutateAsync],
  );

  const rate = useCallback((rating: RatingValue) => change(rating), [change]);
  const remove = useCallback(() => change(null), [change]);

  /** Vuelve a pedir las valoraciones («Reintentar»): mientras tanto, `status` es `loading`. */
  const reload = useCallback(() => {
    void refetch();
  }, [refetch]);

  return useMemo<TitleRatingValue>(
    () => ({ rating: query.data, status, errorMessage, gone, pending, rate, remove, reload }),
    [query.data, status, errorMessage, gone, pending, rate, remove, reload],
  );
}
