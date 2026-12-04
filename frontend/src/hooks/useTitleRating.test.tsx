/**
 * Tests del estado de `useTitleRating` (sin pasar por la sección): lo que no se
 * ve pulsando una vez.
 *
 * Protegen: que la lectura usa el `signal` de TanStack y la ruta de cada tipo;
 * que una respuesta que llega con la sesión ya cerrada no toca nada (ni avisa
 * ni escribe en la caché de la sesión nueva); que una lectura en vuelo cuando
 * llega la respuesta del `PUT` se cancela y no pisa lo guardado; que no hay dos
 * cambios a la vez para el mismo título, tampoco desde dos componentes; y que
 * no hay cambio optimista (la media no cambia hasta que responde el servidor).
 * Los casos de la interfaz están en `components/TitleRatingSection.test.tsx`.
 */
import { QueryClientProvider } from '@tanstack/react-query';
import { act, renderHook, screen, waitFor } from '@testing-library/react';
import type { ReactNode } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { AuthProvider, useAuth } from '../context/AuthContext';
import { ToastProvider } from '../context/ToastContext';
import { queryKeys } from '../lib/queryKeys';
import { RATING_REMOVED_MESSAGE, ratingSavedMessage } from '../lib/ratings';
import { jsonResponse, makeTitleRating, makeUser, noContentResponse, routeFetch } from '../test/helpers';
import { createTestQueryClient } from '../test/queryClient';
import { useTitleRating } from './useTitleRating';

const fetchMock = vi.fn<typeof fetch>();
let queryClient = createTestQueryClient();

/** Promesa controlable a mano para observar el estado «petición en curso». */
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((res) => {
    resolve = res;
  });
  return { promise, resolve };
}

/** Llamadas a `fetch` con ese método y esa URL. */
function callsTo(method: string, url: string) {
  return fetchMock.mock.calls.filter(([input, init]) => String(input) === url && (init?.method ?? 'GET') === method);
}

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
  queryClient = createTestQueryClient();
});

function wrapper({ children }: { children: ReactNode }) {
  return (
    <QueryClientProvider client={queryClient}>
      <ToastProvider>
        <AuthProvider>{children}</AuthProvider>
      </ToastProvider>
    </QueryClientProvider>
  );
}

describe('useTitleRating: lectura', () => {
  it('pide la ruta de cada tipo con el signal de TanStack', async () => {
    routeFetch(fetchMock, {
      'GET /api/users/me': () => jsonResponse(makeUser()),
      'GET /api/series/4/rating': () => jsonResponse(makeTitleRating({ average: 3.5, count: 2 })),
    });
    const { result } = renderHook(() => useTitleRating('series', 4), { wrapper });

    await waitFor(() => expect(result.current.status).toBe('ready'));
    expect(result.current.rating).toEqual(makeTitleRating({ average: 3.5, count: 2 }));
    const [[, init]] = callsTo('GET', '/api/series/4/rating');
    expect(init?.signal).toBeInstanceOf(AbortSignal);
  });
});

describe('useTitleRating: cambios', () => {
  it('sin cambio optimista: la media no cambia hasta que responde el servidor; después, la de la respuesta', async () => {
    const put = deferred<Response>();
    routeFetch(fetchMock, {
      'GET /api/users/me': () => jsonResponse(makeUser()),
      'GET /api/movies/1/rating': () => jsonResponse(makeTitleRating({ average: 2, count: 1 })),
      'PUT /api/users/me/ratings/movies/1': () => put.promise,
    });
    const { result } = renderHook(() => useTitleRating('movie', 1), { wrapper });
    await waitFor(() => expect(result.current.status).toBe('ready'));

    let saving!: Promise<boolean>;
    act(() => {
      saving = result.current.rate(5);
    });
    await waitFor(() => expect(result.current.pending).toBe('save'));
    expect(result.current.rating).toEqual(makeTitleRating({ average: 2, count: 1 }));

    await act(async () => {
      put.resolve(jsonResponse(makeTitleRating({ average: 3.5, count: 2, userRating: 5 })));
      expect(await saving).toBe(true);
    });
    expect(result.current.rating).toEqual(makeTitleRating({ average: 3.5, count: 2, userRating: 5 }));
    expect(result.current.pending).toBeNull();
    expect(screen.getByText(ratingSavedMessage(5))).toBeInTheDocument();
  });

  it('una lectura en vuelo al llegar la respuesta se cancela: no pisa la nota recién guardada', async () => {
    const secondRead = deferred<Response>();
    let reads = 0;
    routeFetch(fetchMock, {
      'GET /api/users/me': () => jsonResponse(makeUser()),
      'GET /api/movies/1/rating': () => {
        reads += 1;
        return reads === 1 ? jsonResponse(makeTitleRating()) : secondRead.promise;
      },
      'PUT /api/users/me/ratings/movies/1': () => jsonResponse(makeTitleRating({ average: 4, count: 1, userRating: 4 })),
    });
    const { result } = renderHook(() => useTitleRating('movie', 1), { wrapper });
    await waitFor(() => expect(result.current.status).toBe('ready'));

    // Una relectura (p. ej. «Reintentar» o el foco de la ventana) sale ANTES del cambio y tarda.
    act(() => result.current.reload());
    await waitFor(() => expect(reads).toBe(2));
    await act(async () => {
      expect(await result.current.rate(4)).toBe(true);
    });
    // Si la lectura antigua llegara ahora, traería «sin valoraciones».
    await act(async () => secondRead.resolve(jsonResponse(makeTitleRating())));

    expect(result.current.rating).toEqual(makeTitleRating({ average: 4, count: 1, userRating: 4 }));
  });

  it('no hay dos cambios a la vez para el mismo título, aunque los pidan dos componentes', async () => {
    const put = deferred<Response>();
    routeFetch(fetchMock, {
      'GET /api/users/me': () => jsonResponse(makeUser()),
      'GET /api/movies/1/rating': () => jsonResponse(makeTitleRating({ average: 3, count: 1, userRating: 3 })),
      'PUT /api/users/me/ratings/movies/1': () => put.promise,
    });
    const { result } = renderHook(() => ({ a: useTitleRating('movie', 1), b: useTitleRating('movie', 1) }), {
      wrapper,
    });
    await waitFor(() => expect(result.current.a.status).toBe('ready'));

    let first!: Promise<boolean>;
    act(() => {
      first = result.current.a.rate(5);
    });
    await waitFor(() => expect(result.current.b.pending).toBe('save'));
    await act(async () => {
      expect(await result.current.b.remove()).toBe(false);
    });
    expect(callsTo('DELETE', '/api/users/me/ratings/movies/1')).toHaveLength(0);

    await act(async () => {
      put.resolve(jsonResponse(makeTitleRating({ average: 5, count: 1, userRating: 5 })));
      await first;
    });
    expect(result.current.b.rating?.userRating).toBe(5);
  });

  it('quitar la nota: DELETE y la respuesta del servidor en la caché', async () => {
    routeFetch(fetchMock, {
      'GET /api/users/me': () => jsonResponse(makeUser()),
      'GET /api/series/2/rating': () => jsonResponse(makeTitleRating({ average: 4, count: 2, userRating: 4 })),
      'DELETE /api/users/me/ratings/series/2': () => jsonResponse(makeTitleRating({ average: 4, count: 1 })),
    });
    const { result } = renderHook(() => useTitleRating('series', 2), { wrapper });
    await waitFor(() => expect(result.current.status).toBe('ready'));

    await act(async () => {
      expect(await result.current.remove()).toBe(true);
    });

    expect(queryClient.getQueryData(queryKeys.ratings.title('series', 2))).toEqual(makeTitleRating({ average: 4, count: 1 }));
    expect(screen.getByText(RATING_REMOVED_MESSAGE)).toBeInTheDocument();
  });
});

describe('useTitleRating: sesión', () => {
  it('si el PUT responde con la sesión ya cerrada, no avisa ni escribe nada en la caché de la sesión nueva', async () => {
    const put = deferred<Response>();
    routeFetch(fetchMock, {
      'GET /api/users/me': () => jsonResponse(makeUser()),
      'GET /api/movies/1/rating': () => jsonResponse(makeTitleRating()),
      'PUT /api/users/me/ratings/movies/1': () => put.promise,
      'POST /api/auth/logout': () => noContentResponse(),
    });
    const { result } = renderHook(() => ({ rating: useTitleRating('movie', 1), auth: useAuth() }), { wrapper });
    await waitFor(() => expect(result.current.rating.status).toBe('ready'));
    await waitFor(() => expect(result.current.auth.user).not.toBeNull());

    let saving!: Promise<boolean>;
    act(() => {
      saving = result.current.rating.rate(3);
    });
    await act(async () => {
      await result.current.auth.logout();
    });
    // La sesión nueva ya tiene sus valoraciones en la caché.
    const key = queryKeys.ratings.title('movie', 1);
    queryClient.setQueryData(key, makeTitleRating({ average: 1, count: 1, userRating: 1 }));

    await act(async () => {
      put.resolve(jsonResponse(makeTitleRating({ average: 3, count: 1, userRating: 3 })));
      await saving;
    });

    expect(screen.queryByText(ratingSavedMessage(3))).not.toBeInTheDocument();
    expect(queryClient.getQueryData(key)).toEqual(makeTitleRating({ average: 1, count: 1, userRating: 1 }));
  });
});
