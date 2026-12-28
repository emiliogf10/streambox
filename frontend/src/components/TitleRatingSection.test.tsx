/**
 * Tests de `TitleRatingSection` con el hook real `useTitleRating` (y `fetch` simulado).
 *
 * Protegen: los tres estados de la carga (silueta anunciada, error con
 * «Reintentar», título que ya no existe sin reintento); la nota media con coma
 * decimal y singular/plural («4,2 de 5 · 12 valoraciones», «1 valoración (la
 * tuya)»); el estado sin valoraciones; el grupo de radios nativos con nombre
 * («Tu valoración», «1 estrella»… «5 estrellas») y la explicación de en qué se
 * diferencia de «Me gusta»; poner, cambiar y quitar la nota (petición, botones
 * con `aria-disabled` sin soltar el foco, aviso, datos del servidor en
 * pantalla); que el foco no se pierde al quitar la nota; los 404 (película y
 * serie) y los demás errores; y que recorrer las estrellas con el teclado no
 * manda nada hasta pulsar «Guardar valoración».
 */
import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { queryKeys } from '../lib/queryKeys';
import {
  RATING_HINT,
  RATING_REMOVED_MESSAGE,
  ratingGoneOnRemoveMessage,
  ratingGoneOnSaveMessage,
  ratingSavedMessage,
} from '../lib/ratings';
import type { TitleKind } from '../lib/titleLists';
import type { TitleRating } from '../lib/types';
import { expectButtonAvailable, expectButtonUnavailable } from '../test/buttonState';
import {
  errorResponse,
  jsonResponse,
  makeMovie,
  makeTitleRating,
  renderWithProviders,
  routeFetch,
} from '../test/helpers';
import { createTestQueryClient } from '../test/queryClient';
import { TitleRatingSection } from './TitleRatingSection';

const fetchMock = vi.fn<typeof fetch>();
let queryClient = createTestQueryClient();

const GET_MOVIE = 'GET /api/movies/1/rating';
const GET_SERIES = 'GET /api/series/1/rating';
const PUT_MOVIE = 'PUT /api/users/me/ratings/movies/1';
const DELETE_MOVIE = 'DELETE /api/users/me/ratings/movies/1';
const PUT_SERIES = 'PUT /api/users/me/ratings/series/1';
const DELETE_SERIES = 'DELETE /api/users/me/ratings/series/1';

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

/** Monta la sección de la película 1 (o de la serie 1) con las rutas indicadas. */
function renderSection(routes: Parameters<typeof routeFetch>[1], kind: TitleKind = 'movie') {
  routeFetch(fetchMock, routes);
  const user = userEvent.setup();
  renderWithProviders(<TitleRatingSection kind={kind} id={1} />, { session: true, queryClient });
  return user;
}

/** Monta la sección con estas valoraciones y espera a que se pinte el grupo de estrellas. */
async function renderLoaded(rating: TitleRating, routes: Parameters<typeof routeFetch>[1] = {}, kind: TitleKind = 'movie') {
  const user = renderSection({ [kind === 'movie' ? GET_MOVIE : GET_SERIES]: () => jsonResponse(rating), ...routes }, kind);
  await screen.findByRole('group', { name: 'Tu valoración' });
  return user;
}

const saveButton = () => screen.getByRole('button', { name: /^(Guardar valoración|Guardando\.\.\.)$/ });
const removeButton = () => screen.queryByRole('button', { name: /^(Quitar mi valoración|Quitando\.\.\.)$/ });
const star = (name: string) => screen.getByRole('radio', { name });

describe('TitleRatingSection: carga', () => {
  it('mientras llegan: la sección con su título y la silueta anunciada como «Cargando valoraciones...»', async () => {
    renderSection({ [GET_MOVIE]: () => new Promise<Response>(() => {}) });

    const section = await screen.findByRole('region', { name: 'Valoraciones' });
    expect(within(section).getByRole('status')).toHaveTextContent('Cargando valoraciones...');
    expect(within(section).queryByRole('radio')).not.toBeInTheDocument();
  });

  it('si falla: dice qué ha fallado y por qué, y «Reintentar» vuelve a pedirlas', async () => {
    let fail = true;
    const user = renderSection({
      [GET_MOVIE]: () =>
        fail ? errorResponse(500, 'INTERNAL_ERROR', 'boom') : jsonResponse(makeTitleRating({ average: 4, count: 2 })),
    });

    const alert = (await screen.findByText('No se pudieron cargar las valoraciones.')).closest('[role="alert"]');
    expect(alert).not.toBeNull();
    expect(alert).toHaveTextContent('El servidor ha tenido un problema.');

    fail = false;
    // Expresión regular: jsdom calcula el nombre sin el espacio que el navegador sí deja antes del texto oculto.
    await user.click(screen.getByRole('button', { name: /^Reintentar\s*la carga de las valoraciones$/ }));

    expect(await screen.findByText(/4,0/)).toBeInTheDocument();
    expect(callsTo('GET', '/api/movies/1/rating')).toHaveLength(2);
  });

  it.each([
    ['película', 'movie' as const, GET_MOVIE, 'Esta película ya no está en el catálogo.', queryKeys.movies.detail(1)],
    ['serie', 'series' as const, GET_SERIES, 'Esta serie ya no está disponible.', queryKeys.series.detail(1)],
  ])('404 de una %s: lo dice sin «Reintentar» (no serviría) e invalida su página', async (_name, kind, route, text, detail) => {
    queryClient.setQueryData(detail, makeMovie({ id: 1 }));
    renderSection({ [route]: () => errorResponse(404, 'RESOURCE_NOT_FOUND', 'No encontrado') }, kind);

    expect(await screen.findByText(text)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /Reintentar/ })).not.toBeInTheDocument();
    await waitFor(() => expect(queryClient.getQueryState(detail)?.isInvalidated).toBe(true));
  });
});

describe('TitleRatingSection: lo que se ve', () => {
  it('sin valoraciones: lo dice, invita a ser la primera persona y no marca ninguna estrella', async () => {
    await renderLoaded(makeTitleRating());

    expect(screen.getByText('Aún no tiene valoraciones.')).toBeInTheDocument();
    expect(screen.getByText('Sé la primera persona en puntuar esta película.')).toBeInTheDocument();
    for (const radio of screen.getAllByRole('radio')) expect(radio).not.toBeChecked();
    expect(screen.getByText('Aún no le has puesto nota: elige de 1 a 5 estrellas.')).toBeInTheDocument();
    // No hay nada que guardar ni que quitar: «Guardar» se anuncia no disponible (sin soltar el foco) y «Quitar» no existe.
    expectButtonUnavailable(saveButton());
    expect(removeButton()).not.toBeInTheDocument();
  });

  it('en una serie, el texto habla de «esta serie»', async () => {
    await renderLoaded(makeTitleRating(), {}, 'series');

    expect(screen.getByText('Sé la primera persona en puntuar esta serie.')).toBeInTheDocument();
  });

  it('con valoraciones: la media con coma decimal, el número en plural y la nota propia marcada', async () => {
    await renderLoaded(makeTitleRating({ average: 4.2, count: 12, userRating: 3 }));

    expect(screen.getByText('Nota media').nextElementSibling).toHaveTextContent('4,2 de 5 · 12 valoraciones');
    expect(star('3 estrellas')).toBeChecked();
    expect(screen.getByText('Tu nota: 3 de 5.')).toBeInTheDocument();
    expect(removeButton()).toBeInTheDocument();
    expectButtonUnavailable(saveButton());
  });

  it('una sola valoración: en singular y, si es la del usuario, lo dice', async () => {
    await renderLoaded(makeTitleRating({ average: 5, count: 1, userRating: 5 }));

    expect(screen.getByText('Nota media').nextElementSibling).toHaveTextContent('5,0 de 5 · 1 valoración (la tuya)');
  });

  it('una sola valoración de otra persona: en singular, sin «(la tuya)»', async () => {
    await renderLoaded(makeTitleRating({ average: 2, count: 1, userRating: null }));

    expect(screen.getByText('Nota media').nextElementSibling).toHaveTextContent('2,0 de 5 · 1 valoración');
    expect(screen.queryByText(/la tuya/)).not.toBeInTheDocument();
  });

  it('accesibilidad: un grupo «Tu valoración» con la diferencia con «Me gusta» como descripción y cinco radios con nombre', async () => {
    await renderLoaded(makeTitleRating());

    const group = screen.getByRole('group', { name: 'Tu valoración' });
    expect(group).toHaveAccessibleDescription(RATING_HINT);
    expect(RATING_HINT).toContain('«Me gusta»');
    const names = within(group)
      .getAllByRole('radio')
      .map((radio) => radio.getAttribute('value'));
    expect(names).toEqual(['1', '2', '3', '4', '5']);
    for (const name of ['1 estrella', '2 estrellas', '3 estrellas', '4 estrellas', '5 estrellas']) {
      expect(within(group).getByRole('radio', { name })).toBeInTheDocument();
    }
    // Radios nativos de un mismo grupo (mismo `name`): el navegador da las flechas y «3 de 5».
    const groupNames = new Set(within(group).getAllByRole('radio').map((radio) => radio.getAttribute('name')));
    expect(groupNames.size).toBe(1);
  });
});

describe('TitleRatingSection: poner, cambiar y quitar la nota', () => {
  it('poner nota: elegir una estrella no envía nada; «Guardar valoración» la envía, se bloquea sin soltar el foco y pinta lo que responde el servidor', async () => {
    const put = deferred<Response>();
    const user = await renderLoaded(makeTitleRating(), { [PUT_MOVIE]: () => put.promise });

    await user.click(star('4 estrellas'));
    expect(star('4 estrellas')).toBeChecked();
    expect(screen.getByText('Has elegido 4 de 5. Pulsa «Guardar valoración» para que cuente en la media.')).toBeInTheDocument();
    expect(callsTo('PUT', '/api/users/me/ratings/movies/1')).toHaveLength(0);
    expectButtonAvailable(saveButton());

    await user.click(saveButton());
    const [, init] = callsTo('PUT', '/api/users/me/ratings/movies/1')[0];
    expect(JSON.parse(String(init?.body))).toEqual({ rating: 4 });
    expect(saveButton()).toHaveAccessibleName('Guardando...');
    expectButtonUnavailable(saveButton(), { busy: true });
    expect(saveButton()).toHaveFocus();
    // Un segundo clic mientras guarda no manda otra petición.
    await user.click(saveButton());
    expect(callsTo('PUT', '/api/users/me/ratings/movies/1')).toHaveLength(1);

    await act(async () => put.resolve(jsonResponse(makeTitleRating({ average: 4, count: 1, userRating: 4 }))));

    expect(await screen.findByText(ratingSavedMessage(4))).toBeInTheDocument();
    expect(screen.getByText('Nota media').nextElementSibling).toHaveTextContent('4,0 de 5 · 1 valoración (la tuya)');
    expect(screen.getByText('Tu nota: 4 de 5.')).toBeInTheDocument();
    // Ya no hay nada que guardar: el botón sigue ahí (con el foco), pero inactivo; aparece «Quitar».
    expectButtonUnavailable(saveButton());
    expect(saveButton()).toHaveFocus();
    expect(removeButton()).toBeInTheDocument();
    expect(queryClient.getQueryData(queryKeys.ratings.title('movie', 1))).toEqual(
      makeTitleRating({ average: 4, count: 1, userRating: 4 }),
    );
  });

  it('cambiar la nota: dice cuál está guardada hasta pulsar «Guardar valoración»', async () => {
    const user = await renderLoaded(makeTitleRating({ average: 3.5, count: 4, userRating: 3 }), {
      [PUT_MOVIE]: () => jsonResponse(makeTitleRating({ average: 4, count: 4, userRating: 5 })),
    });

    await user.click(star('5 estrellas'));
    expect(
      screen.getByText('Has elegido 5 de 5 (tu nota guardada es 3). Pulsa «Guardar valoración» para cambiarla.'),
    ).toBeInTheDocument();
    await user.click(saveButton());

    expect(await screen.findByText(ratingSavedMessage(5))).toBeInTheDocument();
    expect(screen.getByText('Tu nota: 5 de 5.')).toBeInTheDocument();
    expect(screen.getByText('Nota media').nextElementSibling).toHaveTextContent('4,0 de 5 · 4 valoraciones');
  });

  it('volver a elegir la estrella guardada deja «Guardar» inactivo (no hay cambio que guardar)', async () => {
    const user = await renderLoaded(makeTitleRating({ average: 3, count: 1, userRating: 3 }));

    await user.click(star('2 estrellas'));
    expectButtonAvailable(saveButton());
    await user.click(star('3 estrellas'));
    expectButtonUnavailable(saveButton());
    expect(screen.getByText('Tu nota: 3 de 5.')).toBeInTheDocument();
  });

  it('quitar la nota: DELETE, aviso, sin estrellas marcadas y el foco en la línea de estado (no en <body>)', async () => {
    const del = deferred<Response>();
    const user = await renderLoaded(makeTitleRating({ average: 4, count: 2, userRating: 4 }), {
      [DELETE_MOVIE]: () => del.promise,
    });

    await user.click(removeButton()!);
    expect(removeButton()).toHaveAccessibleName('Quitando...');
    expectButtonUnavailable(removeButton()!, { busy: true });
    expect(removeButton()).toHaveFocus();

    await act(async () => del.resolve(jsonResponse(makeTitleRating({ average: 4, count: 1, userRating: null }))));

    expect(await screen.findByText(RATING_REMOVED_MESSAGE)).toBeInTheDocument();
    expect(removeButton()).not.toBeInTheDocument();
    for (const radio of screen.getAllByRole('radio')) expect(radio).not.toBeChecked();
    const status = screen.getByText('Aún no le has puesto nota: elige de 1 a 5 estrellas.');
    expect(status).toHaveFocus();
    expect(screen.getByText('Nota media').nextElementSibling).toHaveTextContent('4,0 de 5 · 1 valoración');
    expect(callsTo('DELETE', '/api/users/me/ratings/movies/1')).toHaveLength(1);
  });

  it('una estrella elegida y sin guardar sigue elegida al quitar la nota guardada', async () => {
    const user = await renderLoaded(makeTitleRating({ average: 4, count: 1, userRating: 4 }), {
      [DELETE_MOVIE]: () => jsonResponse(makeTitleRating()),
    });

    await user.click(star('2 estrellas'));
    await user.click(removeButton()!);

    expect(await screen.findByText(RATING_REMOVED_MESSAGE)).toBeInTheDocument();
    expect(star('2 estrellas')).toBeChecked();
    expect(screen.getByText('Has elegido 2 de 5. Pulsa «Guardar valoración» para que cuente en la media.')).toBeInTheDocument();
    expectButtonAvailable(saveButton());
  });

  it('si falla al guardar (500): avisa, la nota guardada no cambia y la elegida sigue marcada para reintentar', async () => {
    const user = await renderLoaded(makeTitleRating({ average: 3, count: 1, userRating: 3 }), {
      [PUT_MOVIE]: () => errorResponse(500, 'INTERNAL_ERROR', 'boom'),
    });

    await user.click(star('1 estrella'));
    await user.click(saveButton());

    expect(
      await screen.findByText('El servidor ha tenido un problema. Inténtalo de nuevo en unos minutos.'),
    ).toBeInTheDocument();
    expect(star('1 estrella')).toBeChecked();
    expect(screen.getByText(/Has elegido 1 de 5 \(tu nota guardada es 3\)/)).toBeInTheDocument();
    expectButtonAvailable(saveButton());
    expect(screen.queryByText(ratingSavedMessage(1))).not.toBeInTheDocument();
  });

  it('429 al guardar (límite de escrituras): dice que no se guardó la valoración y cuánto esperar; la elegida sigue marcada', async () => {
    const user = await renderLoaded(makeTitleRating({ average: 3, count: 1, userRating: 3 }), {
      [PUT_MOVIE]: () => errorResponse(429, 'RATE_LIMIT_EXCEEDED', 'x', {}, { 'Retry-After': '30' }),
    });

    await user.click(star('5 estrellas'));
    await user.click(saveButton());

    expect(
      await screen.findByText(
        'No se pudo guardar tu valoración. Has hecho demasiados cambios en poco tiempo: espera 30 s y vuelve a intentarlo.',
      ),
    ).toBeInTheDocument();
    expect(star('5 estrellas')).toBeChecked();
    expectButtonAvailable(saveButton());
  });

  it('429 al quitar la nota: dice que no se quitó y cuánto esperar; la nota sigue', async () => {
    const user = await renderLoaded(makeTitleRating({ average: 3, count: 1, userRating: 3 }), {
      [DELETE_MOVIE]: () => errorResponse(429, 'RATE_LIMIT_EXCEEDED', 'x', {}, { 'Retry-After': '30' }),
    });

    await user.click(removeButton()!);

    expect(
      await screen.findByText(
        'No se pudo quitar tu valoración. Has hecho demasiados cambios en poco tiempo: espera 30 s y vuelve a intentarlo.',
      ),
    ).toBeInTheDocument();
    expect(star('3 estrellas')).toBeChecked();
  });

  it('si falla al quitar (red caída): avisa y la nota sigue', async () => {
    const user = await renderLoaded(makeTitleRating({ average: 3, count: 1, userRating: 3 }), {
      [DELETE_MOVIE]: () => Promise.reject(new TypeError('Failed to fetch')),
    });

    await user.click(removeButton()!);

    expect(await screen.findByText(/No se pudo conectar/)).toBeInTheDocument();
    expect(star('3 estrellas')).toBeChecked();
    expect(removeButton()).toBeInTheDocument();
  });

  it('si falla al quitar con el teclado (500): el botón sigue, disponible y con el foco (no salta a la línea de estado)', async () => {
    const user = await renderLoaded(makeTitleRating({ average: 3, count: 1, userRating: 3 }), {
      [DELETE_MOVIE]: () => errorResponse(500, 'INTERNAL_ERROR', 'boom'),
    });

    act(() => removeButton()!.focus());
    await user.keyboard('{Enter}');

    expect(
      await screen.findByText('El servidor ha tenido un problema. Inténtalo de nuevo en unos minutos.'),
    ).toBeInTheDocument();
    await waitFor(() => expect(removeButton()).toHaveAccessibleName('Quitar mi valoración'));
    expectButtonAvailable(removeButton()!);
    expect(removeButton()).toHaveFocus();
    expect(screen.getByText('Tu nota: 3 de 5.')).not.toHaveFocus();
  });

  it.each([
    ['película', 'movie' as const, PUT_MOVIE, queryKeys.movies.detail(1)],
    ['serie', 'series' as const, PUT_SERIES, queryKeys.series.detail(1)],
  ])('404 al guardar la nota de una %s: dice que ya no está disponible e invalida su página', async (_name, kind, route, detail) => {
    queryClient.setQueryData(detail, makeMovie({ id: 1 }));
    const user = await renderLoaded(makeTitleRating(), { [route]: () => errorResponse(404, 'RESOURCE_NOT_FOUND', 'x') }, kind);

    await user.click(star('2 estrellas'));
    await user.click(saveButton());

    expect(await screen.findByText(ratingGoneOnSaveMessage(kind))).toBeInTheDocument();
    await waitFor(() => expect(queryClient.getQueryState(detail)?.isInvalidated).toBe(true));
  });

  it('404 al quitar la nota de una serie: dice que ya no está disponible', async () => {
    const user = await renderLoaded(
      makeTitleRating({ average: 2, count: 1, userRating: 2 }),
      { [DELETE_SERIES]: () => errorResponse(404, 'RESOURCE_NOT_FOUND', 'x') },
      'series',
    );

    await user.click(removeButton()!);

    expect(await screen.findByText(ratingGoneOnRemoveMessage('series'))).toBeInTheDocument();
    expect(ratingGoneOnRemoveMessage('series')).toBe(
      'Esta serie ya no está disponible, así que ya no se puede cambiar su valoración.',
    );
  });
});

describe('TitleRatingSection: teclado', () => {
  it('las flechas recorren las estrellas sin enviar nada; Intro en «Guardar valoración» envía solo la última', async () => {
    const user = await renderLoaded(makeTitleRating(), {
      [PUT_MOVIE]: () => jsonResponse(makeTitleRating({ average: 3, count: 1, userRating: 3 })),
    });

    act(() => star('1 estrella').focus());
    await user.keyboard(' ');
    expect(star('1 estrella')).toBeChecked();
    await user.keyboard('{ArrowRight}{ArrowRight}');
    expect(star('3 estrellas')).toBeChecked();
    expect(star('3 estrellas')).toHaveFocus();
    expect(callsTo('PUT', '/api/users/me/ratings/movies/1')).toHaveLength(0);

    // Un solo tope de tabulador para el grupo: Tab sale de las estrellas al botón de guardar.
    await user.tab();
    expect(saveButton()).toHaveFocus();
    await user.keyboard('{Enter}');

    expect(await screen.findByText(ratingSavedMessage(3))).toBeInTheDocument();
    const calls = callsTo('PUT', '/api/users/me/ratings/movies/1');
    expect(calls).toHaveLength(1);
    expect(JSON.parse(String(calls[0][1]?.body))).toEqual({ rating: 3 });
  });
});
