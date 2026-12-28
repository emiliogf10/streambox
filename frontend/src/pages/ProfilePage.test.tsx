/**
 * Tests de `ProfilePage` («Mi perfil») con la sesión y la lista de favoritos reales
 * y `fetch` simulado.
 *
 * Protegen: la cabecera según el rol (el botón «Panel de administración» solo
 * para el administrador), la inicial del avatar y «Miembro desde», los datos de
 * la cuenta (con la contraseña sin revelar), los tres estados del usuario
 * (cargando, error con reintento, listo) y de la lista (cargando, error con
 * reintento, vacía, con datos), el recuento y el orden de los géneros, que solo
 * se enseñen cinco títulos de la lista, y que «Cerrar sesión» espere al servidor
 * («Cerrando sesión...»; si falla, la sesión sigue abierta y se avisa).
 *
 * «Editar perfil»: cambiar el nombre (`PATCH /api/users/me`; la cabecera lo
 * enseña al instante; 409 y 400 junto al campo), el icono de perfil (grupo de
 * radio con teclado; envía solo `avatar`, también `null`; 400 junto al grupo;
 * una clave desconocida se pinta con la inicial), cambiar la contraseña
 * (`PUT /api/users/me/password`; cada error del contrato en su sitio y la cuenta
 * atrás del 429) y «Cerrar sesión en todos los dispositivos» (confirmación,
 * 204 → sesión cerrada, 500/502 → sigue abierta y se avisa en el diálogo).
 * Ningún 400 cierra la sesión.
 */
import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { FavoritesProvider } from '../context/FavoritesContext';
import {
  LOGOUT_ALL_DONE,
  LOGOUT_ALL_FAILED_NETWORK,
  LOGOUT_ALL_FAILED_SERVER,
  LOGOUT_FAILED_SERVER,
  LOGOUT_RETRY_DELAY_MS,
} from '../lib/logout';
import { PASSWORD_CHANGED, passwordRateLimitMessage, usernameChangedMessage } from '../lib/profile';
import { installManualTimers } from '../test/fakeTimers';
import {
  CURRENT_USER,
  errorResponse,
  FAVORITE_SERIES,
  jsonResponse,
  makeMovie,
  makePage,
  makeSeries,
  makeUser,
  noContentResponse,
  renderWithProviders,
  routeFetch,
  WATCH_HISTORY,
  WATCH_STATS,
  makeWatchHistoryItem,
  makeWatchStats,
} from '../test/helpers';
import type { Movie, Series, User } from '../lib/types';
import { Navbar } from '../components/Navbar';
import { ProfilePage } from './ProfilePage';
import { expectButtonAvailable, expectButtonUnavailable } from '../test/buttonState';
import { expectFocusedFormAlert } from '../test/formAlert';

const fetchMock = vi.fn<typeof fetch>();

const MOVIES = 'GET /api/users/me/favorites';
/** Lo que pregunta el estado vacío para saber si ofrecer «Explorar películas» (una página de tamaño 1). */
const ANY_MOVIE = 'GET /api/movies?page=0&size=1&sort=createdAt&direction=desc';

const drama = { id: 1, name: 'Drama' };
const scifi = { id: 2, name: 'Ciencia ficción' };
const thriller = { id: 3, name: 'Thriller' };

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  vi.useRealTimers();
});

/** Opciones de {@link renderProfile}: el usuario, las listas y rutas extra de `fetch`. */
interface ProfileSetup {
  user?: User;
  movies?: Movie[];
  series?: Series[];
  extra?: Parameters<typeof routeFetch>[1];
  /** Opciones de user-event; con el reloj falso hace falta `{ delay: null }` (ver `src/test/fakeTimers.ts`). */
  events?: Parameters<typeof userEvent.setup>[0];
}

/** Monta el perfil con sesión iniciada. Por defecto: usuario normal con la lista vacía y películas en el catálogo. */
function renderProfile({ user = makeUser(), movies = [], series = [], extra = {}, events }: ProfileSetup = {}) {
  routeFetch(fetchMock, {
    [CURRENT_USER]: () => jsonResponse(user),
    [MOVIES]: () => jsonResponse(movies),
    [FAVORITE_SERIES]: () => jsonResponse(series),
    [ANY_MOVIE]: () => jsonResponse(makePage([makeMovie({ id: 99 })])),
    ...extra,
  });
  const userEvents = userEvent.setup(events);
  renderWithProviders(
    <FavoritesProvider>
      <ProfilePage />
    </FavoritesProvider>,
    { session: true, route: '/perfil' },
  );
  return userEvents;
}

/** Espera a que cargue el usuario (el `<h1>` pasa de «Mi perfil» a su nombre). */
const findName = (name: string) => screen.findByRole('heading', { level: 1, name });

/** El valor (`dd`) de la estadística o fila cuya etiqueta (`dt`) es `label`. */
const valueOf = (label: string) => screen.getByText(label).nextElementSibling;

const section = (name: string) => screen.getByRole('region', { name });

describe('ProfilePage: cabecera', () => {
  it('un usuario normal ve su nombre (único h1), el rol «Usuario», la inicial y «Miembro desde», y NO el panel de administración', async () => {
    renderProfile({ user: makeUser({ username: 'ana', role: 'USER', createdAt: '2026-10-03T08:15:00Z' }) });

    await findName('ana');
    expect(screen.getAllByRole('heading', { level: 1 })).toHaveLength(1);
    expect(screen.getByText('Usuario')).toBeInTheDocument();
    expect(screen.getByText('Miembro desde octubre de 2026')).toBeInTheDocument();
    // La inicial es decorativa (en la cabecera y en la fila «Icono de perfil»): el nombre ya está en el h1.
    const initials = screen.getAllByText('A');
    expect(initials).toHaveLength(2);
    for (const initial of initials) expect(initial).toHaveAttribute('aria-hidden', 'true');
    expect(screen.queryByRole('link', { name: 'Panel de administración' })).not.toBeInTheDocument();
    expect(screen.queryByText('Administrador')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Cerrar sesión' })).toBeInTheDocument();
    // No hay un «Editar perfil» genérico en la cabecera: cada dato se cambia en su fila de «Cuenta».
    expect(screen.queryByRole('button', { name: /editar/i })).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /editar/i })).not.toBeInTheDocument();
  });

  it('un administrador ve el rol «Administrador» y el botón «Panel de administración», que lleva a /admin', async () => {
    renderProfile({ user: makeUser({ username: 'jefa', role: 'ADMIN' }) });

    await findName('jefa');
    expect(screen.getByText('Administrador')).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Panel de administración' })).toHaveAttribute('href', '/admin');
    for (const initial of screen.getAllByText('J')) expect(initial).toHaveAttribute('aria-hidden', 'true');
  });

  it('pone el título de la pestaña «Mi perfil — StreamBox»', async () => {
    renderProfile();
    await findName('ana');

    expect(document.title).toBe('Mi perfil — StreamBox');
  });

  it('«Cerrar sesión» dice «Cerrando sesión...» mientras el servidor contesta y cierra la sesión cuando confirma', async () => {
    let answer!: (response: Response) => void;
    const user = renderProfile({
      extra: { 'POST /api/auth/logout': () => new Promise<Response>((resolve) => (answer = resolve)) },
    });
    await findName('ana');

    await user.click(screen.getByRole('button', { name: 'Cerrar sesión' }));

    expectButtonUnavailable(screen.getByRole('button', { name: 'Cerrando sesión...' }), { busy: true });
    // Aún sin respuesta, la sesión (y con ella el perfil) sigue ahí.
    expect(screen.getByRole('heading', { level: 1, name: 'ana' })).toBeInTheDocument();
    answer(noContentResponse());
    // Sin sesión el perfil deja de pintarse (en la app real, la ruta protegida lleva al login).
    await waitFor(() => expect(screen.queryByRole('heading', { level: 1, name: 'ana' })).not.toBeInTheDocument());
    expect(fetchMock.mock.calls.filter(([url]) => String(url) === '/api/auth/logout')).toHaveLength(1);
  });

  it('si el servidor falla también en el reintento, el perfil sigue con la sesión abierta y avisa', async () => {
    installManualTimers();
    const user = renderProfile({
      extra: { 'POST /api/auth/logout': () => errorResponse(500, 'INTERNAL_ERROR', 'x') },
      events: { delay: null },
    });
    await findName('ana');

    await user.click(screen.getByRole('button', { name: 'Cerrar sesión' }));
    await act(() => vi.advanceTimersByTimeAsync(LOGOUT_RETRY_DELAY_MS));

    expect(await screen.findByText(LOGOUT_FAILED_SERVER)).toBeInTheDocument();
    expect(screen.getByRole('heading', { level: 1, name: 'ana' })).toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Cerrar sesión' })).not.toHaveAttribute('aria-disabled');
  });
});

describe('ProfilePage: tarjeta «Cuenta»', () => {
  it('muestra nombre y correo reales, que el correo no se puede cambiar y la contraseña sin puntos ni pistas', async () => {
    renderProfile({ user: makeUser({ username: 'ana', email: 'ana@example.com' }) });
    await findName('ana');

    const account = section('Cuenta');
    expect(within(account).getByText('Nombre').nextElementSibling).toHaveTextContent('ana');
    const email = within(account).getByText('Correo').nextElementSibling;
    expect(email).toHaveTextContent('ana@example.com');
    expect(email).toHaveTextContent('No se puede cambiar: es el dato con el que inicias sesión.');
    const password = within(account).getByText('Contraseña').nextElementSibling;
    expect(password).toHaveTextContent('No se muestra por seguridad.');
    // Sin los puntos de antes, que parecían un campo editable.
    expect(password).not.toHaveTextContent('•');
    // Sin avatar elegido, la fila «Icono de perfil» dice «Tu inicial».
    expect(within(account).getByText('Icono de perfil').nextElementSibling).toHaveTextContent('Tu inicial');
    // Se pueden cambiar el nombre, el icono y la contraseña; el correo no tiene botón.
    expect(within(account).getAllByRole('button').map((b) => b.getAttribute('aria-label'))).toEqual([
      'Cambiar nombre',
      'Cambiar icono de perfil',
      'Cambiar contraseña',
    ]);
    expect(within(email as HTMLElement).queryByRole('button')).not.toBeInTheDocument();
  });
});

describe('ProfilePage: estados del usuario', () => {
  it('mientras carga, avisa y no enseña ni datos ni «undefined»', () => {
    renderProfile({ extra: { [CURRENT_USER]: () => new Promise<Response>(() => {}) } });

    expect(screen.getByRole('heading', { level: 1, name: 'Mi perfil' })).toBeInTheDocument();
    expect(screen.getByText('Cargando tu perfil...')).toBeInTheDocument();
    expect(screen.queryByRole('region', { name: 'Cuenta' })).not.toBeInTheDocument();
    expect(document.body).not.toHaveTextContent('undefined');
  });

  it('si falla, muestra el error y «Reintentar» vuelve a pedir el usuario', async () => {
    let attempts = 0;
    const user = renderProfile({
      extra: {
        [CURRENT_USER]: () => {
          attempts += 1;
          return attempts === 1 ? errorResponse(500, 'INTERNAL_ERROR', 'boom') : jsonResponse(makeUser({ username: 'ana' }));
        },
      },
    });

    expect(await screen.findByRole('heading', { level: 2, name: 'No se pudo cargar tu perfil' })).toBeInTheDocument();
    expect(screen.getByRole('heading', { level: 1, name: 'Mi perfil' })).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: 'Cerrar sesión' })).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Reintentar' }));

    await findName('ana');
    expect(screen.queryByRole('heading', { name: 'No se pudo cargar tu perfil' })).not.toBeInTheDocument();
    expect(attempts).toBe(2);
  });
});

describe('ProfilePage: lista vacía', () => {
  it('las estadísticas valen 0 y «Géneros que más guardas» explica cómo llenarla, con «Explorar películas» hacia /peliculas', async () => {
    renderProfile();
    await findName('ana');

    expect(valueOf('Películas en mi lista')).toHaveTextContent('0');
    expect(valueOf('Series en mi lista')).toHaveTextContent('0');
    expect(valueOf('Géneros distintos')).toHaveTextContent('0');
    const genres = section('Géneros que más guardas');
    expect(within(genres).getByText(/Tu lista está vacía/)).toBeInTheDocument();
    expect(await within(genres).findByRole('link', { name: 'Explorar películas' })).toHaveAttribute('href', '/peliculas');
    // Un único estado vacío: la sección «De tu lista» no se repite.
    expect(screen.queryByRole('heading', { name: 'De tu lista' })).not.toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Ver toda mi lista' })).not.toBeInTheDocument();
  });

  it('si no hay películas en el catálogo no ofrece «Explorar películas» (llevaría a otra página vacía)', async () => {
    renderProfile({ extra: { [ANY_MOVIE]: () => jsonResponse(makePage([])) } });
    await findName('ana');
    await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => String(url).includes('size=1'))).toBe(true));
    // Una vuelta del bucle de eventos para que la respuesta llegue y se pinte antes de comprobar la AUSENCIA.
    await act(async () => {
      await new Promise<void>((resolve) => setTimeout(resolve, 0));
    });

    const genres = section('Géneros que más guardas');
    expect(within(genres).getByText(/Tu lista está vacía/)).toBeInTheDocument();
    expect(within(genres).queryByRole('link')).not.toBeInTheDocument();
  });
});

describe('ProfilePage: con la lista llena', () => {
  const dune = makeMovie({ id: 1, title: 'Dune', releaseYear: 2021, duration: 155, genres: [drama, scifi] });
  const arrival = makeMovie({ id: 2, title: 'Arrival', releaseYear: 2016, duration: 116, genres: [drama, scifi] });
  const dark = makeSeries({ id: 1, title: 'Dark', releaseYear: 2017, endYear: 2020, seasonCount: 3, genres: [drama, thriller] });

  it('cuenta películas, series y géneros distintos', async () => {
    renderProfile({ movies: [dune, arrival], series: [dark] });
    await findName('ana');

    await waitFor(() => expect(valueOf('Películas en mi lista')).toHaveTextContent('2'));
    expect(valueOf('Serie en mi lista')).toHaveTextContent('1');
    // Drama, Ciencia ficción y Thriller: 3 distintos aunque haya 6 etiquetas de género en total.
    expect(valueOf('Géneros distintos')).toHaveTextContent('3');
  });

  it('con una sola película, una serie y un género usa el singular', async () => {
    renderProfile({
      movies: [makeMovie({ id: 1, genres: [drama] })],
      series: [makeSeries({ id: 1, genres: [drama] })],
    });
    await findName('ana');

    expect(await screen.findByText('Película en mi lista')).toBeInTheDocument();
    expect(screen.getByText('Serie en mi lista')).toBeInTheDocument();
    expect(screen.getByText('Género distinto')).toBeInTheDocument();
  });

  it('«Géneros que más guardas» ordena por frecuencia y luego por nombre, con el recuento accesible', async () => {
    renderProfile({ movies: [dune, arrival], series: [dark] });
    await findName('ana');

    const genres = await screen.findByRole('region', { name: 'Géneros que más guardas' });
    // Drama 3; Ciencia ficción 2; Thriller 1. A la vista, nombre y número (lo de `aria-hidden`)...
    const items = within(genres).getAllByRole('listitem');
    const visible = (item: HTMLElement) =>
      Array.from(item.querySelectorAll('[aria-hidden="true"]'), (part) => part.textContent).join(' ');
    expect(items.map(visible)).toEqual(['Drama 3', 'Ciencia ficción 2', 'Thriller 1']);
    // ...y al lector de pantalla, la frase entera sin el número suelto (en Chromium real lo vigila profile.spec.ts).
    const spoken = (item: HTMLElement) =>
      Array.from(item.querySelectorAll(':scope > :not([aria-hidden="true"])'), (part) => part.textContent).join('');
    expect(items.map(spoken)).toEqual(['Drama, 3 títulos', 'Ciencia ficción, 2 títulos', 'Thriller, 1 título']);
    expect(within(genres).getByText('El número indica cuántos títulos de tu lista tienen cada género.')).toBeInTheDocument();
    // Con la lista llena ya no se pinta el estado vacío.
    expect(within(genres).queryByText(/Tu lista está vacía/)).not.toBeInTheDocument();
  });

  it('con más de 6 géneros enseña solo los 6 más frecuentes y lo dice', async () => {
    const many = Array.from({ length: 8 }, (_, index) => ({ id: 100 + index, name: `Género ${index + 1}` }));
    renderProfile({ movies: [makeMovie({ id: 1, genres: many })] });
    await findName('ana');

    const genres = await screen.findByRole('region', { name: 'Géneros que más guardas' });
    expect(within(genres).getAllByRole('listitem')).toHaveLength(6);
    expect(within(genres).getByText('Los 6 más frecuentes de 8 géneros en tu lista.')).toBeInTheDocument();
    expect(valueOf('Géneros distintos')).toHaveTextContent('8');
  });

  it('«De tu lista» enseña las tarjetas de siempre y «Ver toda mi lista» lleva a /favorites', async () => {
    renderProfile({ movies: [dune, arrival], series: [dark] });
    await findName('ana');

    const preview = await screen.findByRole('region', { name: 'De tu lista' });
    expect(within(preview).getByRole('link', { name: /^Dune 2021 ·/ })).toBeInTheDocument();
    expect(within(preview).getByRole('link', { name: /^Arrival 2016 ·/ })).toBeInTheDocument();
    expect(within(preview).getByRole('link', { name: 'Dark 2017–2020 · 3 temporadas' })).toHaveAttribute('href', '/series/1');
    expect(within(preview).getByRole('link', { name: 'Ver toda mi lista' })).toHaveAttribute('href', '/favorites');
    expect(screen.getAllByRole('heading', { level: 2 }).map((heading) => heading.textContent)).toEqual([
      'Resumen de tu lista',
      // Las cifras de lo visto, junto a las de la lista (ver `WatchStatsSummary.test.tsx`).
      'Resumen de lo que has visto',
      'Cuenta',
      'Sesiones',
      'Géneros que más guardas',
      // «Tus gustos» (los géneros favoritos que elige el usuario), a todo el ancho bajo las tarjetas.
      'Tus gustos',
      'De tu lista',
      // El historial de visionado (ver `WatchHistorySection.test.tsx`).
      'Vistos recientemente',
      // «Te gusta» va al final: son los «Me gusta» (otra lista, ver `LikedTitlesSection.test.tsx`).
      'Te gusta',
    ]);
  });

  it('solo enseña seis títulos (una fila completa de la rejilla), primero las películas', async () => {
    const movies = [1, 2, 3, 4, 5, 6, 7].map((id) => makeMovie({ id, title: `Peli ${id}`, genres: [drama] }));
    renderProfile({ movies, series: [dark] });
    await findName('ana');

    const preview = await screen.findByRole('region', { name: 'De tu lista' });
    expect(within(preview).getAllByRole('link', { name: /\d{4} ·/ }).map((card) => card.textContent)).toEqual(
      [1, 2, 3, 4, 5, 6].map((id) => expect.stringContaining(`Peli ${id}`)),
    );
    expect(within(preview).queryByText('Peli 7')).not.toBeInTheDocument();
    expect(within(preview).queryByRole('link', { name: /^Dark/ })).not.toBeInTheDocument();
    // El recuento de las estadísticas sí cuenta todo, no solo lo que se enseña.
    expect(valueOf('Películas en mi lista')).toHaveTextContent('7');
  });

  it('una película de «De tu lista» es un enlace a su página y pulsarla lleva a ella', async () => {
    const user = renderProfile({ movies: [dune], series: [] });
    await findName('ana');

    const card = await screen.findByRole('link', { name: /^Dune 2021 ·/ });
    expect(card).toHaveAttribute('href', `/peliculas/${dune.id}`);
    await user.click(card);

    expect(screen.getByText(`ruta:/peliculas/${dune.id}`)).toBeInTheDocument();
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
  });

  it('títulos sin ningún género: la tarjeta lo dice en lugar de quedarse en blanco', async () => {
    renderProfile({ movies: [makeMovie({ id: 1, genres: [] })] });
    await findName('ana');

    const genres = await screen.findByRole('region', { name: 'Géneros que más guardas' });
    expect(within(genres).getByText('Los títulos de tu lista todavía no tienen géneros asignados.')).toBeInTheDocument();
    expect(within(genres).queryByRole('list')).not.toBeInTheDocument();
  });
});

describe('ProfilePage: estados de la lista', () => {
  it('mientras carga la lista, los datos de la cuenta ya se ven y «Géneros que más guardas» avisa', async () => {
    renderProfile({ extra: { [MOVIES]: () => new Promise<Response>(() => {}) } });
    await findName('ana');

    expect(within(section('Cuenta')).getByText('ana@example.com')).toBeInTheDocument();
    expect(within(section('Géneros que más guardas')).getByRole('status')).toHaveTextContent('Cargando tu lista...');
    // Sin lista no se inventan estadísticas (un «0» sería falso).
    expect(screen.queryByText('Películas en mi lista')).not.toBeInTheDocument();
    expect(screen.queryByRole('region', { name: 'De tu lista' })).not.toBeInTheDocument();
  });

  it('si falla la lista, solo falla esa zona (la cuenta sigue) y «Reintentar» la recarga', async () => {
    let attempts = 0;
    const user = renderProfile({
      extra: {
        [MOVIES]: () => {
          attempts += 1;
          return attempts === 1 ? errorResponse(500, 'INTERNAL_ERROR', 'boom') : jsonResponse([makeMovie({ id: 1, genres: [drama] })]);
        },
      },
    });
    await findName('ana');

    expect(await screen.findByRole('heading', { level: 2, name: 'No se pudo cargar tu lista' })).toBeInTheDocument();
    expect(within(section('Cuenta')).getByText('ana@example.com')).toBeInTheDocument();
    expect(screen.queryByText('Películas en mi lista')).not.toBeInTheDocument();

    await user.click(screen.getByRole('button', { name: 'Reintentar' }));

    expect(await screen.findByText('Película en mi lista')).toBeInTheDocument();
    expect(valueOf('Película en mi lista')).toHaveTextContent('1');
    expect(screen.queryByRole('heading', { name: 'No se pudo cargar tu lista' })).not.toBeInTheDocument();
    // El botón desapareció al pulsarlo: el foco quedó en la zona de la tarjeta, no en <body>.
    expect(document.activeElement).not.toBe(document.body);
    expect(document.activeElement).toContainElement(section('Géneros que más guardas'));
  });
});

/** Llamadas hechas a `url` con `method`. */
const callsTo = (url: string, method: string) =>
  fetchMock.mock.calls.filter(([u, init]) => String(u) === url && (init?.method ?? 'GET') === method);

/** Cuerpo JSON enviado en una llamada. */
const bodyOf = (call: Parameters<typeof fetch>) => JSON.parse(String(call[1]?.body)) as unknown;

/** La sesión sigue abierta: el perfil se pinta y nadie ha pedido cerrarla. */
function expectSessionStillOpen(name = 'ana') {
  expect(screen.getByRole('heading', { level: 1, name })).toBeInTheDocument();
  expect(callsTo('/api/auth/logout', 'POST')).toHaveLength(0);
  expect(screen.queryByText(/Tu sesión ha terminado/)).not.toBeInTheDocument();
}

type Events = ReturnType<typeof userEvent.setup>;

describe('ProfilePage: cambiar el nombre', () => {
  const PATCH_ME = 'PATCH /api/users/me';

  /** Abre el formulario, escribe `name` en lugar del actual y pulsa «Guardar». */
  async function changeName(user: Events, name: string) {
    await user.click(screen.getByRole('button', { name: 'Cambiar nombre' }));
    const input = screen.getByRole('textbox', { name: 'Nuevo nombre de usuario' });
    await user.clear(input);
    await user.type(input, name);
    await user.click(screen.getByRole('button', { name: 'Guardar' }));
    return input;
  }

  it('«Cambiar nombre» abre el campo con el nombre actual y el foco; al guardar, la cabecera cambia al instante y el foco vuelve', async () => {
    const user = renderProfile({
      extra: { [PATCH_ME]: () => jsonResponse(makeUser({ username: 'Ana Nueva' })) },
    });
    await findName('ana');

    await user.click(screen.getByRole('button', { name: 'Cambiar nombre' }));
    const input = screen.getByRole('textbox', { name: 'Nuevo nombre de usuario' });
    expect(input).toHaveValue('ana');
    expect(input).toHaveFocus();
    await user.clear(input);
    await user.type(input, '  Ana   Nueva ');
    await user.click(screen.getByRole('button', { name: 'Guardar' }));

    await findName('Ana Nueva');
    expect(screen.getByText(usernameChangedMessage('Ana Nueva'))).toBeInTheDocument();
    // Solo `username`, normalizado como lo hará el servidor, y con la cabecera anti-CSRF.
    const [call] = callsTo('/api/users/me', 'PATCH');
    expect(bodyOf(call)).toEqual({ username: 'Ana Nueva' });
    expect(new Headers(call[1]?.headers).get('X-Requested-With')).toBe('StreamBox');
    // Se usa la respuesta: no se vuelve a pedir el usuario.
    expect(callsTo('/api/users/me', 'GET')).toHaveLength(1);
    expect(screen.queryByRole('textbox', { name: 'Nuevo nombre de usuario' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Cambiar nombre' })).toHaveFocus();
  });

  it('autocompletado «nickname» (no «username»): el navegador no propone el correo del login como nombre', async () => {
    const user = renderProfile();
    await findName('ana');
    await user.click(screen.getByRole('button', { name: 'Cambiar nombre' }));

    const field = screen.getByRole('textbox', { name: 'Nuevo nombre de usuario' });
    expect(field).toHaveAttribute('autocomplete', 'nickname');
    // Un identificador, no texto: sin mayúscula inicial ni autocorrección en el móvil.
    expect(field).toHaveAttribute('autocapitalize', 'none');
    expect(field).toHaveAttribute('autocorrect', 'off');
    expect(field).toHaveAttribute('spellcheck', 'false');
  });

  it('409: «ya está en uso» junto al campo, con el foco en él; la sesión sigue abierta', async () => {
    const user = renderProfile({
      extra: {
        [PATCH_ME]: () => errorResponse(409, 'USER_ALREADY_EXISTS', 'El nombre de usuario ya está en uso'),
      },
    });
    await findName('ana');

    const input = await changeName(user, 'beto');

    // Sin región viva propia (varias se pisarían): se oye al llegar el foco al campo, que lo tiene de descripción.
    expect(await screen.findByText('El nombre de usuario ya está en uso')).not.toHaveAttribute('role');
    expect(input).toHaveAttribute('aria-invalid', 'true');
    expect(input).toHaveAccessibleDescription('El nombre de usuario ya está en uso');
    expect(input).toHaveFocus();
    expectSessionStillOpen();
  });

  it('400 VALIDATION_ERROR: el mensaje del servidor va junto al campo y NO cierra la sesión', async () => {
    const message = 'El nombre de usuario debe tener entre 3 y 50 caracteres';
    const user = renderProfile({
      extra: {
        [PATCH_ME]: () =>
          errorResponse(400, 'VALIDATION_ERROR', 'Datos no válidos', { validationErrors: { username: message } }),
      },
    });
    await findName('ana');

    const input = await changeName(user, 'beto');

    expect(await screen.findByText(message)).toBeInTheDocument();
    expect(input).toHaveFocus();
    expectSessionStillOpen();
  });

  it('valida en el cliente (sin petición) y, si el nombre no cambia, se cierra sin llamar al servidor', async () => {
    const user = renderProfile();
    await findName('ana');

    const input = await changeName(user, '  ab ');
    expect(screen.getByText('El nombre de usuario debe tener entre 3 y 50 caracteres.')).toBeInTheDocument();
    expect(input).toHaveFocus();

    await user.clear(input);
    await user.type(input, ' ana ');
    await user.click(screen.getByRole('button', { name: 'Guardar' }));
    expect(screen.queryByRole('textbox', { name: 'Nuevo nombre de usuario' })).not.toBeInTheDocument();
    expect(callsTo('/api/users/me', 'PATCH')).toHaveLength(0);
  });

  it('si el servidor falla, lo dice en el formulario, que sigue abierto para reintentar; «Cancelar» lo cierra y devuelve el foco', async () => {
    const user = renderProfile({ extra: { [PATCH_ME]: () => errorResponse(500, 'INTERNAL_ERROR', 'x') } });
    await findName('ana');

    await changeName(user, 'beto');

    expectFocusedFormAlert(await screen.findByText(/El servidor ha tenido un problema/));
    expectButtonAvailable(screen.getByRole('button', { name: 'Guardar' }));
    expectSessionStillOpen();

    await user.click(screen.getByRole('button', { name: 'Cancelar' }));
    expect(screen.queryByRole('textbox', { name: 'Nuevo nombre de usuario' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Cambiar nombre' })).toHaveFocus();
  });

  it('429 del límite de escrituras: dice qué no se ha hecho y cuánto esperar, con el formulario abierto', async () => {
    const user = renderProfile({
      extra: { [PATCH_ME]: () => errorResponse(429, 'RATE_LIMIT_EXCEEDED', 'x', {}, { 'Retry-After': '20' }) },
    });
    await findName('ana');

    await changeName(user, 'beto');

    expectFocusedFormAlert(
      await screen.findByText(
        'No se ha cambiado tu nombre de usuario. Has hecho demasiados cambios en poco tiempo: espera 20 s y vuelve a intentarlo.',
      ),
    );
    expect(screen.getByRole('textbox', { name: 'Nuevo nombre de usuario' })).toHaveValue('beto');
    expectSessionStillOpen();
  });
});

describe('ProfilePage: icono de perfil', () => {
  const PATCH_ME = 'PATCH /api/users/me';

  /** El avatar grande de la cabecera: el primero con `data-avatar` del bloque del `<h1>`. */
  const headerAvatar = () =>
    screen.getByRole('heading', { level: 1 }).parentElement!.parentElement!.querySelector('[data-avatar]');

  /** Abre el selector con «Cambiar icono de perfil» y devuelve el grupo de opciones. */
  async function openPicker(user: Events) {
    await user.click(screen.getByRole('button', { name: 'Cambiar icono de perfil' }));
    return screen.getByRole('group', { name: 'Elige tu icono' });
  }

  it('con un avatar elegido, la cabecera lo enseña (decorativo) y la fila «Icono de perfil» dice su nombre', async () => {
    renderProfile({ user: makeUser({ avatar: 'cat' }) });
    await findName('ana');

    expect(headerAvatar()).toHaveAttribute('data-avatar', 'cat');
    expect(headerAvatar()).toHaveAttribute('aria-hidden', 'true');
    expect(within(section('Cuenta')).getByText('Icono de perfil').nextElementSibling).toHaveTextContent('Gato');
    // Con icono, la inicial ya no aparece en ningún sitio.
    expect(screen.queryByText('A')).not.toBeInTheDocument();
  });

  it('una clave que la interfaz no conoce se pinta con la inicial, sin romper la página', async () => {
    renderProfile({ user: makeUser({ avatar: 'dragon' }) });
    await findName('ana');

    expect(headerAvatar()).toHaveAttribute('data-avatar', 'initial');
    expect(headerAvatar()).toHaveTextContent('A');
    expect(within(section('Cuenta')).getByText('Icono de perfil').nextElementSibling).toHaveTextContent('Tu inicial');
  });

  it('el selector es un grupo de 13 opciones con nombre («Tu inicial» y los 12 avatares), con la actual marcada y el foco en ella', async () => {
    const user = renderProfile({ user: makeUser({ avatar: 'moon' }) });
    await findName('ana');

    const group = await openPicker(user);

    const names = within(group)
      .getAllByRole('radio')
      .map((radio) => radio.closest('label')?.textContent);
    // La opción «Tu inicial» enseña la «A» decorativa delante de su nombre.
    expect(names).toEqual([
      'ATu inicial',
      'Cohete',
      'Fantasma',
      'Gato',
      'Perro',
      'Estrella',
      'Llama',
      'Hoja',
      'Luna',
      'Sol',
      'Rayo',
      'Música',
      'Corona',
    ]);
    expect(within(group).getByRole('radio', { name: 'Tu inicial' })).toBeInTheDocument();
    expect(within(group).getByRole('radio', { name: 'Luna' })).toBeChecked();
    expect(within(group).getByRole('radio', { name: 'Luna' })).toHaveFocus();
    expect(within(group).getAllByRole('radio', { checked: true })).toHaveLength(1);
    expect(screen.getByText('Vista previa:', { exact: false })).toHaveTextContent('Vista previa: Luna');
  });

  it('con el teclado: las flechas cambian la opción marcada y la vista previa la sigue', async () => {
    const user = renderProfile();
    await findName('ana');

    const group = await openPicker(user);
    expect(within(group).getByRole('radio', { name: 'Tu inicial' })).toHaveFocus();
    await user.keyboard('{ArrowRight}');

    const rocket = within(group).getByRole('radio', { name: 'Cohete' });
    expect(rocket).toBeChecked();
    expect(rocket).toHaveFocus();
    expect(within(group).getByRole('radio', { name: 'Tu inicial' })).not.toBeChecked();
    expect(screen.getByText('Vista previa:', { exact: false })).toHaveTextContent('Vista previa: Cohete');
  });

  it('«Guardar icono» envía SOLO { avatar: "cat" }; la cabecera cambia al instante, avisa y el foco vuelve a «Cambiar»', async () => {
    const user = renderProfile({ extra: { [PATCH_ME]: () => jsonResponse(makeUser({ avatar: 'cat' })) } });
    await findName('ana');

    const group = await openPicker(user);
    await user.click(within(group).getByRole('radio', { name: 'Gato' }));
    await user.click(screen.getByRole('button', { name: 'Guardar icono' }));

    expect(await screen.findByText('Icono de perfil cambiado a «Gato».')).toBeInTheDocument();
    const [call] = callsTo('/api/users/me', 'PATCH');
    expect(bodyOf(call)).toEqual({ avatar: 'cat' });
    expect(new Headers(call[1]?.headers).get('X-Requested-With')).toBe('StreamBox');
    expect(headerAvatar()).toHaveAttribute('data-avatar', 'cat');
    // Se usa la respuesta: no se vuelve a pedir el usuario.
    expect(callsTo('/api/users/me', 'GET')).toHaveLength(1);
    expect(screen.queryByRole('group', { name: 'Elige tu icono' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Cambiar icono de perfil' })).toHaveFocus();
  });

  it('elegir «Tu inicial» envía { avatar: null } y vuelve a la inicial', async () => {
    const user = renderProfile({
      user: makeUser({ avatar: 'cat' }),
      extra: { [PATCH_ME]: () => jsonResponse(makeUser({ avatar: null })) },
    });
    await findName('ana');

    const group = await openPicker(user);
    await user.click(within(group).getByRole('radio', { name: 'Tu inicial' }));
    await user.click(screen.getByRole('button', { name: 'Guardar icono' }));

    expect(await screen.findByText('Icono de perfil cambiado: ahora se muestra tu inicial.')).toBeInTheDocument();
    expect(bodyOf(callsTo('/api/users/me', 'PATCH')[0])).toEqual({ avatar: null });
    expect(headerAvatar()).toHaveAttribute('data-avatar', 'initial');
  });

  it('si no cambia nada, «Guardar icono» cierra sin llamar al servidor; «Cancelar» también cierra y devuelve el foco', async () => {
    const user = renderProfile({ user: makeUser({ avatar: 'sun' }) });
    await findName('ana');

    await openPicker(user);
    await user.click(screen.getByRole('button', { name: 'Guardar icono' }));
    expect(screen.queryByRole('group', { name: 'Elige tu icono' })).not.toBeInTheDocument();

    const group = await openPicker(user);
    await user.click(within(group).getByRole('radio', { name: 'Rayo' }));
    await user.click(screen.getByRole('button', { name: 'Cancelar' }));
    expect(screen.queryByRole('group', { name: 'Elige tu icono' })).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Cambiar icono de perfil' })).toHaveFocus();
    expect(headerAvatar()).toHaveAttribute('data-avatar', 'sun');
    expect(callsTo('/api/users/me', 'PATCH')).toHaveLength(0);
  });

  it('400 VALIDATION_ERROR: el mensaje va junto al grupo, describe la opción marcada (con el foco) y NO cierra la sesión', async () => {
    const message = 'Elige uno de los avatares disponibles';
    const user = renderProfile({
      extra: {
        [PATCH_ME]: () =>
          errorResponse(400, 'VALIDATION_ERROR', 'Datos no válidos', { validationErrors: { avatar: message } }),
      },
    });
    await findName('ana');

    const group = await openPicker(user);
    await user.click(within(group).getByRole('radio', { name: 'Hoja' }));
    await user.click(screen.getByRole('button', { name: 'Guardar icono' }));

    // Sin región viva propia (varias se pisarían): se oye al llegar el foco al campo, que lo tiene de descripción.
    expect(await within(group).findByText(message)).not.toHaveAttribute('role');
    const leaf = within(group).getByRole('radio', { name: 'Hoja' });
    expect(leaf).toHaveAccessibleDescription(message);
    expect(leaf).toHaveFocus();
    expectSessionStillOpen();
    // Elegir otra opción quita el error.
    await user.click(within(group).getByRole('radio', { name: 'Luna' }));
    expect(within(group).queryByText(message)).not.toBeInTheDocument();
  });

  it.each([
    ['red caída', () => Promise.reject(new TypeError('Failed to fetch')), /No se pudo conectar con el servidor/],
    ['500', () => errorResponse(500, 'INTERNAL_ERROR', 'x'), /El servidor ha tenido un problema/],
    [
      '429',
      () => errorResponse(429, 'RATE_LIMIT_EXCEEDED', 'x', {}, { 'Retry-After': '30' }),
      // Con contexto (qué no se ha hecho) y sin «Demasiados intentos», que suena a contraseña fallida.
      'No se ha cambiado tu icono de perfil. Has hecho demasiados cambios en poco tiempo: espera 30 s y vuelve a intentarlo.',
    ],
  ] as const)('%s: lo dice en el formulario, que sigue abierto con la opción marcada para reintentar', async (_, answer, text) => {
    const user = renderProfile({ extra: { [PATCH_ME]: answer } });
    await findName('ana');

    const group = await openPicker(user);
    await user.click(within(group).getByRole('radio', { name: 'Corona' }));
    await user.click(screen.getByRole('button', { name: 'Guardar icono' }));

    expectFocusedFormAlert(await screen.findByText(text));
    expect(within(group).getByRole('radio', { name: 'Corona' })).toBeChecked();
    expectButtonAvailable(screen.getByRole('button', { name: 'Guardar icono' }));
    expect(headerAvatar()).toHaveAttribute('data-avatar', 'initial');
    expectSessionStillOpen();
  });

  it('al guardar, el botón «Menú de usuario» de la barra cambia al instante al avatar nuevo', async () => {
    routeFetch(fetchMock, {
      [CURRENT_USER]: () => jsonResponse(makeUser()),
      [MOVIES]: () => jsonResponse([]),
      [FAVORITE_SERIES]: () => jsonResponse([]),
      [ANY_MOVIE]: () => jsonResponse(makePage([makeMovie({ id: 99 })])),
      [PATCH_ME]: () => jsonResponse(makeUser({ avatar: 'rocket' })),
    });
    const user = userEvent.setup();
    renderWithProviders(
      <FavoritesProvider>
        <Navbar />
        <ProfilePage />
      </FavoritesProvider>,
      { session: true, route: '/perfil' },
    );
    await findName('ana');
    const menuButton = screen.getByRole('button', { name: 'Menú de usuario' });
    expect(menuButton.querySelector('[data-avatar]')).toHaveAttribute('data-avatar', 'initial');

    const group = await openPicker(user);
    await user.click(within(group).getByRole('radio', { name: 'Cohete' }));
    await user.click(screen.getByRole('button', { name: 'Guardar icono' }));

    await waitFor(() => expect(menuButton.querySelector('[data-avatar]')).toHaveAttribute('data-avatar', 'rocket'));
    // El nombre del botón no cambia: el avatar es decorativo.
    expect(menuButton).toHaveAccessibleName('Menú de usuario');
  });

  it.each(['USER', 'ADMIN'] as const)('el rol %s ve el mismo selector con los mismos textos', async (role) => {
    const user = renderProfile({ user: makeUser({ role }) });
    await findName('ana');

    await openPicker(user);

    expect(
      screen.getByText('Se muestra en la barra superior y en tu perfil. «Tu inicial» usa la primera letra de tu nombre.'),
    ).toBeInTheDocument();
    expect(screen.getByRole('form', { name: 'Cambiar icono de perfil' })).toBeInTheDocument();
  });
});

describe('ProfilePage: cambiar la contraseña', () => {
  const PUT_PASSWORD = 'PUT /api/users/me/password';
  const NEW = 'tres palabras al azar 2026';

  /**
   * Abre el formulario y rellena los campos que no estén vacíos.
   *
   * Pega el texto (tras hacer clic en el campo, como haría un usuario) en vez
   * de teclearlo: `user.type` simula cada tecla y con contraseñas de 26
   * caracteres en tres campos el test tardaba ~1,7 s y, con la máquina
   * cargada, rozaba el límite de 5 s de Vitest. El formulario solo guarda el
   * valor en cada `onChange` (no hace nada por tecla), así que el resultado
   * (los valores y lo que se envía) es el mismo.
   */
  async function fillPasswordForm(user: Events, current = 'la-de-siempre', next = NEW, repeat = next) {
    await user.click(screen.getByRole('button', { name: 'Cambiar contraseña' }));
    const fill = async (label: string, value: string) => {
      await user.click(screen.getByLabelText(label));
      await user.paste(value);
    };
    if (current) await fill('Contraseña actual', current);
    if (next) await fill('Nueva contraseña', next);
    if (repeat) await fill('Repite la nueva contraseña', repeat);
  }

  /** El formulario (con nombre accesible) y su botón de enviar. */
  const passwordForm = () => screen.getByRole('form', { name: 'Cambiar contraseña' });
  const submitButton = () => within(passwordForm()).getAllByRole('button')[0];

  it('autocompletado: campo oculto con el correo (para que el gestor actualice la credencial del login), current/new-password', async () => {
    const user = renderProfile({ user: makeUser({ email: 'ana@example.com' }) });
    await findName('ana');
    await user.click(screen.getByRole('button', { name: 'Cambiar contraseña' }));

    expect(screen.getByLabelText('Contraseña actual')).toHaveAttribute('autocomplete', 'current-password');
    expect(screen.getByLabelText('Nueva contraseña')).toHaveAttribute('autocomplete', 'new-password');
    expect(screen.getByLabelText('Repite la nueva contraseña')).toHaveAttribute('autocomplete', 'new-password');

    // El campo de identificación no es accesible a propósito: se busca por su atributo, no por rol.
    const identity = passwordForm().querySelector<HTMLInputElement>('input[autocomplete="username"]');
    expect(identity).not.toBeNull();
    expect(identity).toHaveValue('ana@example.com');
    expect(identity).toHaveAttribute('readonly');
    expect(identity).toHaveAttribute('type', 'email');
    expect(identity).not.toHaveAttribute('name'); // nunca viaja en la petición
    expect(identity).not.toBeVisible();
    expect(identity).toHaveAttribute('aria-hidden', 'true');
    expect(identity).toHaveAttribute('tabindex', '-1');
    // Fuera del árbol de accesibilidad: el único «textbox» del formulario no existe (los de contraseña no lo son).
    expect(within(passwordForm()).queryAllByRole('textbox')).toHaveLength(0);

    // Y fuera del orden de tabulación: hacia atrás desde «Contraseña actual» (el foco al abrir) no se para en él.
    expect(screen.getByLabelText('Contraseña actual')).toHaveFocus();
    await user.tab({ shift: true });
    expect(identity).not.toHaveFocus();
    await user.tab();
    expect(screen.getByLabelText('Contraseña actual')).toHaveFocus();
  });

  it('éxito: envía la actual y la nueva (no la repetición), avisa de las otras sesiones y esta sigue abierta', async () => {
    let answer!: (response: Response) => void;
    const user = renderProfile({
      extra: { [PUT_PASSWORD]: () => new Promise<Response>((resolve) => (answer = resolve)) },
    });
    await findName('ana');

    await fillPasswordForm(user);
    expect(screen.getByLabelText('Contraseña actual')).toHaveAttribute('autocomplete', 'current-password');
    expect(submitButton()).toHaveTextContent('Cambiar contraseña');
    await user.click(submitButton());

    expectButtonUnavailable(screen.getByRole('button', { name: 'Cambiando contraseña...' }), { busy: true });
    // Dentro de `act`: la respuesta llega desde el test, fuera de cualquier evento de user-event. Sin `act`,
    // React aplicaba el cierre del formulario en una tarea y el efecto que devuelve el foco a «Cambiar» en
    // OTRA posterior, y `findByText` podía terminar entre las dos: el foco aún estaba en el `body` y la
    // comprobación del foco fallaba de vez en cuando (≈1 de cada 15 ejecuciones del test solo). `act`
    // aplica el render y sus efectos antes de seguir, como ocurre en el navegador antes de que el usuario
    // pueda hacer nada; la comprobación del foco sigue siendo la misma.
    await act(async () => answer(noContentResponse()));

    // Con la suite entera en paralelo, el aviso puede tardar más que el segundo por defecto de `findBy*`.
    expect(await screen.findByText(PASSWORD_CHANGED, {}, { timeout: 3000 })).toBeInTheDocument();
    expect(bodyOf(callsTo('/api/users/me/password', 'PUT')[0])).toEqual({
      currentPassword: 'la-de-siempre',
      newPassword: NEW,
    });
    expect(screen.queryByLabelText('Contraseña actual')).not.toBeInTheDocument();
    expect(screen.getByRole('button', { name: 'Cambiar contraseña' })).toHaveFocus();
    expectSessionStillOpen();
  });

  it('valida en el cliente sin gastar intentos: actual vacía, nueva corta, repetición distinta; foco al primer error', async () => {
    const user = renderProfile();
    await findName('ana');

    await fillPasswordForm(user, '', 'corta', 'otra');
    await user.click(submitButton());

    expect(screen.getByText('Introduce tu contraseña actual.')).toBeInTheDocument();
    expect(screen.getByText('Las contraseñas no coinciden.')).toBeInTheDocument();
    expect(screen.getByLabelText('Contraseña actual')).toHaveFocus();
    expect(screen.getByLabelText('Nueva contraseña')).toHaveAccessibleDescription(
      'La contraseña debe tener entre 12 y 64 caracteres.',
    );
    expect(callsTo('/api/users/me/password', 'PUT')).toHaveLength(0);
  });

  it('400 CURRENT_PASSWORD_INCORRECT: el error va junto a «Contraseña actual», con el foco; la sesión NO se cierra', async () => {
    const message = 'La contraseña actual no es correcta';
    const user = renderProfile({
      extra: {
        [PUT_PASSWORD]: () =>
          errorResponse(400, 'CURRENT_PASSWORD_INCORRECT', message, { validationErrors: { currentPassword: message } }),
      },
    });
    await findName('ana');

    await fillPasswordForm(user);
    await user.click(submitButton());

    const current = screen.getByLabelText('Contraseña actual');
    await waitFor(() => expect(current).toHaveAccessibleDescription(message));
    expect(current).toHaveAttribute('aria-invalid', 'true');
    expect(current).toHaveFocus();
    expectSessionStillOpen();
  });

  it('400 VALIDATION_ERROR de la política: el motivo del servidor va junto a «Nueva contraseña»', async () => {
    const message = 'La contraseña no puede contener tu nombre de usuario';
    const user = renderProfile({
      extra: {
        [PUT_PASSWORD]: () =>
          errorResponse(400, 'VALIDATION_ERROR', 'Datos no válidos', { validationErrors: { newPassword: message } }),
      },
    });
    await findName('ana');

    await fillPasswordForm(user);
    await user.click(submitButton());

    const next = screen.getByLabelText('Nueva contraseña');
    await waitFor(() => expect(next).toHaveAccessibleDescription(message));
    expect(next).toHaveFocus();
    expectSessionStillOpen();
  });

  describe('429 (demasiados intentos)', () => {
    /** Solo se falsean el intervalo y `Date` de la cuenta atrás; el resto sigue en tiempo real para `findBy*`. */
    beforeEach(() => {
      vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] });
    });

    it('avisa con la espera, bloquea el botón con la cuenta atrás y lo reactiva al terminar', async () => {
      const user = renderProfile({
        extra: {
          [PUT_PASSWORD]: () => errorResponse(429, 'RATE_LIMIT_EXCEEDED', 'x', {}, { 'Retry-After': '90' }),
        },
        events: { delay: null },
      });
      await findName('ana');

      await fillPasswordForm(user);
      await user.click(submitButton());

      expectButtonUnavailable(await screen.findByRole('button', { name: 'Reintentar en 1 min 30 s' }));
      expectFocusedFormAlert(screen.getByText(passwordRateLimitMessage('1 min 30 s')));

      act(() => {
        vi.advanceTimersByTime(30_000);
      });
      expectButtonUnavailable(screen.getByRole('button', { name: 'Reintentar en 1 min' }));

      act(() => {
        vi.advanceTimersByTime(60_000);
      });
      expect(submitButton()).toHaveTextContent('Cambiar contraseña');
      expectButtonAvailable(submitButton());
      expect(screen.queryByText(/Demasiados intentos/)).not.toBeInTheDocument();
      expectSessionStillOpen();
    });

    it('el 429 de esta ruta habla de intentos de cambiar la contraseña, sin culpar a la contraseña actual ni usar el texto de escrituras', async () => {
      // Contrato: PUT /api/users/me/password tiene dos límites con el mismo 429 RATE_LIMIT_EXCEEDED (5 fallos de la
      // contraseña actual y 10 intentos en total cada 15 minutos), así que el texto no puede afirmar cuál saltó. Y no
      // comparte el límite general de escrituras personales: el «demasiados cambios en poco tiempo» sería falso.
      const user = renderProfile({
        extra: {
          [PUT_PASSWORD]: () => errorResponse(429, 'RATE_LIMIT_EXCEEDED', 'x', {}, { 'Retry-After': '40' }),
        },
        events: { delay: null },
      });
      await findName('ana');

      await fillPasswordForm(user);
      await user.click(submitButton());

      expectFocusedFormAlert(
        await screen.findByText('Demasiados intentos de cambiar la contraseña. Podrás volver a intentarlo en 40 s.'),
      );
      expectButtonUnavailable(screen.getByRole('button', { name: 'Reintentar en 40 s' }));
      expect(screen.queryByText(/demasiados cambios en poco tiempo/)).not.toBeInTheDocument();
      expect(screen.queryByText(/incorrecta/)).not.toBeInTheDocument();
      expectSessionStillOpen();
    });

    it('sin Retry-After: pide intentarlo más tarde y no bloquea el botón con una cuenta atrás inventada', async () => {
      const user = renderProfile({
        extra: { [PUT_PASSWORD]: () => errorResponse(429, 'RATE_LIMIT_EXCEEDED', 'x') },
        events: { delay: null },
      });
      await findName('ana');

      await fillPasswordForm(user);
      await user.click(submitButton());

      expectFocusedFormAlert(
        await screen.findByText('Demasiados intentos de cambiar la contraseña. Inténtalo de nuevo más tarde.'),
      );
      expect(submitButton()).toHaveTextContent('Cambiar contraseña');
      expectButtonAvailable(submitButton());
      expectSessionStillOpen();
    });
  });
});

describe('ProfilePage: cerrar sesión en todos los dispositivos', () => {
  const LOGOUT_ALL = 'POST /api/auth/logout-all';

  /** Pulsa el botón de la tarjeta «Sesiones» y devuelve el diálogo de confirmación. */
  async function openDialog(user: Events) {
    await user.click(screen.getByRole('button', { name: 'Cerrar sesión en todos los dispositivos' }));
    return screen.getByRole('alertdialog', { name: '¿Cerrar sesión en todos los dispositivos?' });
  }

  it('pide confirmación explicando qué pasa, con el foco en «Cancelar»; cancelar no llama al servidor', async () => {
    const user = renderProfile();
    await findName('ana');

    const dialog = await openDialog(user);
    expect(dialog).toHaveAccessibleDescription(
      'Se cerrará tu sesión aquí y en cualquier otro navegador o dispositivo donde hayas entrado, y tendrás que volver a iniciar sesión.',
    );
    expect(within(dialog).getByRole('button', { name: 'Cancelar' })).toHaveFocus();

    await user.click(within(dialog).getByRole('button', { name: 'Cancelar' }));
    expect(screen.queryByRole('alertdialog')).not.toBeInTheDocument();
    expect(callsTo('/api/auth/logout-all', 'POST')).toHaveLength(0);
  });

  it('204: «Cerrando sesiones...» mientras espera; después la sesión se cierra y se avisa', async () => {
    let answer!: (response: Response) => void;
    const user = renderProfile({
      extra: { [LOGOUT_ALL]: () => new Promise<Response>((resolve) => (answer = resolve)) },
    });
    await findName('ana');

    const dialog = await openDialog(user);
    await user.click(within(dialog).getByRole('button', { name: 'Cerrar todas las sesiones' }));
    expectButtonUnavailable(within(dialog).getByRole('button', { name: 'Cerrando sesiones...' }), { busy: true });
    expect(within(dialog).getByRole('button', { name: 'Cancelar' })).toBeDisabled();
    expect(screen.getByRole('heading', { level: 1, name: 'ana' })).toBeInTheDocument();

    answer(noContentResponse());

    await waitFor(() => expect(screen.queryByRole('heading', { level: 1, name: 'ana' })).not.toBeInTheDocument());
    expect(await screen.findByText(LOGOUT_ALL_DONE)).toBeInTheDocument();
    const [call] = callsTo('/api/auth/logout-all', 'POST');
    expect(new Headers(call[1]?.headers).get('X-Requested-With')).toBe('StreamBox');
    // No hace falta además el logout normal: el servidor ya revocó todo y borró las cookies.
    expect(callsTo('/api/auth/logout', 'POST')).toHaveLength(0);
  });

  it('500: la sesión SIGUE abierta, el diálogo lo dice y el mismo botón reintenta', async () => {
    let fail = true;
    const user = renderProfile({
      extra: { [LOGOUT_ALL]: () => (fail ? errorResponse(500, 'INTERNAL_ERROR', 'x') : noContentResponse()) },
    });
    await findName('ana');

    const dialog = await openDialog(user);
    await user.click(within(dialog).getByRole('button', { name: 'Cerrar todas las sesiones' }));

    expectFocusedFormAlert(await within(dialog).findByText(LOGOUT_ALL_FAILED_SERVER));
    expectSessionStillOpen();
    expect(screen.queryByText(LOGOUT_ALL_DONE)).not.toBeInTheDocument();

    fail = false;
    await user.click(within(dialog).getByRole('button', { name: 'Cerrar todas las sesiones' }));
    await waitFor(() => expect(screen.queryByRole('heading', { level: 1, name: 'ana' })).not.toBeInTheDocument());
    expect(callsTo('/api/auth/logout-all', 'POST')).toHaveLength(2);
  });

  it('un 502 del proxy (backend caído) dice que no llegó al servidor y que la sesión sigue abierta', async () => {
    const user = renderProfile({
      extra: { [LOGOUT_ALL]: () => new Response('<html>Bad Gateway</html>', { status: 502 }) },
    });
    await findName('ana');

    const dialog = await openDialog(user);
    await user.click(within(dialog).getByRole('button', { name: 'Cerrar todas las sesiones' }));

    expect(await within(dialog).findByText(LOGOUT_ALL_FAILED_NETWORK)).toBeInTheDocument();
    expectSessionStillOpen();
  });
});

describe('ProfilePage: lo visto', () => {
  it.each(['USER', 'ADMIN'] as const)(
    '%s: las cifras de lo visto junto a las de la lista y «Vistos recientemente» con su tarjeta',
    async (role) => {
      renderProfile({
        user: makeUser({ username: 'ana', role }),
        movies: [makeMovie({ id: 1, title: 'Dune' })],
        extra: {
          [WATCH_STATS]: () => jsonResponse(makeWatchStats({ finishedMovies: 2, finishedEpisodes: 5, watchedSeconds: 45_000 })),
          [WATCH_HISTORY]: () => jsonResponse([makeWatchHistoryItem({ id: 4, title: 'Arrival', finished: true })]),
        },
      });
      await findName('ana');

      const stats = await screen.findByRole('region', { name: 'Resumen de lo que has visto' });
      expect(await within(stats).findByText('Películas vistas')).toBeInTheDocument();
      expect(valueOf('Películas vistas')).toHaveTextContent('2');
      expect(valueOf('Episodios vistos')).toHaveTextContent('5');
      expect(within(valueOf('Tiempo visto (aprox.)') as HTMLElement).getByText('12 h')).toBeInTheDocument();
      // Las de la lista siguen ahí, aparte.
      expect(valueOf('Película en mi lista')).toHaveTextContent('1');

      const history = section('Vistos recientemente');
      expect(await within(history).findByRole('link', { name: 'Arrival Visto' })).toHaveAttribute('href', '/peliculas/4');
    },
  );

  it('si fallan las cifras de lo visto, solo esa franja lo dice: la lista y el historial siguen', async () => {
    renderProfile({
      movies: [makeMovie({ id: 1, title: 'Dune' })],
      extra: {
        [WATCH_STATS]: () => errorResponse(500, 'INTERNAL_ERROR', 'x'),
        [WATCH_HISTORY]: () => jsonResponse([makeWatchHistoryItem({ id: 4, title: 'Arrival' })]),
      },
    });
    await findName('ana');

    const stats = section('Resumen de lo que has visto');
    expect(await within(stats).findByRole('alert')).toHaveTextContent('No se pudieron cargar las cifras de lo que has visto.');
    expect(within(stats).queryByRole('term')).not.toBeInTheDocument();
    expect(await within(section('Vistos recientemente')).findByRole('link', { name: /^Arrival/ })).toBeInTheDocument();
    expect(valueOf('Película en mi lista')).toHaveTextContent('1');
  });
});
