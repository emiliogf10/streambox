/**
 * Tests de `MovieDetailPage` (`/peliculas/:id`) con el hook real y `fetch` simulado.
 *
 * Protegen: la cabecera (h1 único, datos, sinopsis completa, título de la
 * pestaña), la ficha (datos con nombre y géneros que enlazan a `/peliculas`
 * filtrada), «Ver ahora» seguro (URL validada; sin vídeo o insegura → no
 * aparece), «Ver tráiler» (solo con tráiler; principal si no hay vídeo), «Mi
 * lista» de verdad (petición y aviso), «Editar» SOLO para un administrador, y
 * los estados: cargando (silueta del banner), 404 «Película no encontrada» con
 * el mismo texto para los dos roles, id mal formado sin petición y error con
 * reintento. Y los casos límite del final: rol sin confirmar (falla cerrado),
 * ids enormes y el 401 que pasa por la renovación de la sesión.
 */
import { act, screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { Route, Routes } from 'react-router-dom';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { FavoritesProvider } from '../context/FavoritesContext';
import {
  CURRENT_USER,
  errorResponse,
  jsonResponse,
  makeMovie,
  makeTitleRating,
  makeUser,
  noContentResponse,
  renderWithProviders,
  routeFetch,
} from '../test/helpers';
import { UserStatusProbe } from '../test/UserStatusProbe';
import { MovieFormPage } from './admin/MovieFormPage';
import { MovieDetailPage } from './MovieDetailPage';

const fetchMock = vi.fn<typeof fetch>();

const FAVORITES = { 'GET /api/users/me/favorites': () => jsonResponse([]) };
const DETAIL = 'GET /api/movies/7';
/** Las similares de la película 7: por defecto ninguna (la fila no se pinta y no estorba a los demás tests). */
const SIMILAR = 'GET /api/movies/7/similar?limit=12';
const NO_SIMILAR = { [SIMILAR]: () => jsonResponse([]) };
const AS_ADMIN = { [CURRENT_USER]: () => jsonResponse(makeUser({ role: 'ADMIN' })) };
/** Tráiler con la forma normalizada que devuelve la API. */
const TRAILER = 'https://www.youtube.com/watch?v=zSWdZVtXT7E';

/** Película con una sinopsis larga (la página no la recorta). */
const movie = makeMovie({
  id: 7,
  title: 'Interstellar',
  description: 'Una sinopsis larga. '.repeat(20).trim(),
  releaseYear: 2014,
  duration: 169,
  videoUrl: 'https://video.example/interstellar',
  genres: [
    { id: 1, name: 'Ciencia ficción' },
    { id: 2, name: 'Drama' },
  ],
});

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

/**
 * Monta la página en la ruta indicada, con la película (o la respuesta) dada
 * para `GET /api/movies/7` y las rutas extra que necesite el test (otro rol...).
 */
function renderDetail(
  route = '/peliculas/7',
  detail: () => Response | Promise<Response> = () => jsonResponse(movie),
  extra: Parameters<typeof routeFetch>[1] = {},
) {
  routeFetch(fetchMock, { ...FAVORITES, ...NO_SIMILAR, [DETAIL]: detail, ...extra });
  const user = userEvent.setup();
  renderWithProviders(
    <FavoritesProvider>
      <Routes>
        <Route path="/peliculas/:id" element={<MovieDetailPage />} />
      </Routes>
      <UserStatusProbe />
    </FavoritesProvider>,
    { session: true, route },
  );
  return user;
}

describe('MovieDetailPage: contenido', () => {
  it('título como único h1, año, duración y géneros, sinopsis COMPLETA y título de la pestaña', async () => {
    renderDetail();

    expect(await screen.findByRole('heading', { level: 1, name: 'Interstellar' })).toBeInTheDocument();
    expect(screen.getAllByRole('heading', { level: 1 })).toHaveLength(1);
    expect(screen.getByRole('list', { name: 'Datos de la película' })).toHaveTextContent(
      /2014\s*2h 49m\s*Ciencia ficción\s*Drama/,
    );
    // Aquí no hay otro sitio donde leer la sinopsis: no se recorta.
    expect(screen.getByText(movie.description)).not.toHaveClass('line-clamp-3');
    // La página es la película: sin la marca «Estreno reciente» del banner de la portada.
    expect(screen.queryByText('Estreno reciente')).not.toBeInTheDocument();
    await waitFor(() => expect(document.title).toBe('Interstellar — StreamBox'));
  });

  it('sin sinopsis lo dice en lugar de dejar el hueco vacío', async () => {
    renderDetail('/peliculas/7', () => jsonResponse({ ...movie, description: '' }));

    expect(await screen.findByText('Sin descripción disponible.')).toBeInTheDocument();
  });

  it('«Ver ahora» abre el vídeo en una pestaña nueva', async () => {
    renderDetail();

    const watch = await screen.findByRole('link', { name: 'Ver ahora Interstellar (se abre en una pestaña nueva)' });
    expect(watch).toHaveAttribute('href', 'https://video.example/interstellar');
    expect(watch).toHaveAttribute('target', '_blank');
    expect(watch).toHaveAttribute('rel', 'noopener noreferrer');
  });

  it.each([
    ['sin vídeo (null)', null],
    ['con una URL insegura', 'javascript:alert(1)'],
  ])('%s no hay «Ver ahora» de ningún tipo (ni enlace ni botón desactivado)', async (_caso, videoUrl) => {
    renderDetail('/peliculas/7', () => jsonResponse({ ...movie, videoUrl }));

    await screen.findByRole('heading', { level: 1, name: 'Interstellar' });
    expect(screen.queryByRole('link', { name: /^Ver ahora/ })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /^Ver ahora/ })).not.toBeInTheDocument();
    expect(screen.queryByText('Ver ahora')).not.toBeInTheDocument();
  });

  it('con vídeo y tráiler: «Ver ahora» es la principal y «Ver tráiler» la secundaria, en ese orden', async () => {
    renderDetail('/peliculas/7', () => jsonResponse({ ...movie, trailerUrl: TRAILER }));

    const watch = await screen.findByRole('link', { name: /^Ver ahora Interstellar/ });
    const trailer = screen.getByRole('button', { name: 'Ver tráiler de Interstellar' });
    expect(watch).toHaveClass('bg-white');
    expect(trailer).toHaveClass('border');
    expect(watch.compareDocumentPosition(trailer) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  });

  it('sin vídeo y con tráiler: «Ver tráiler» pasa a ser la principal y abre el diálogo con el reproductor', async () => {
    const user = renderDetail('/peliculas/7', () => jsonResponse({ ...movie, videoUrl: null, trailerUrl: TRAILER }));

    const trailer = await screen.findByRole('button', { name: 'Ver tráiler de Interstellar' });
    expect(trailer).toHaveClass('bg-white');
    await user.click(trailer);

    const dialog = screen.getByRole('dialog', { name: 'Tráiler de Interstellar' });
    expect(dialog.querySelector('iframe')).toHaveAttribute(
      'src',
      'https://www.youtube-nocookie.com/embed/zSWdZVtXT7E?autoplay=1&rel=0',
    );
    await user.keyboard('{Escape}');
    expect(screen.queryByRole('dialog')).not.toBeInTheDocument();
    expect(trailer).toHaveFocus();
  });

  it('sin tráiler no hay «Ver tráiler»', async () => {
    renderDetail('/peliculas/7', () => jsonResponse({ ...movie, trailerUrl: null }));

    await screen.findByRole('heading', { level: 1, name: 'Interstellar' });
    expect(screen.queryByRole('button', { name: /Ver tráiler/ })).not.toBeInTheDocument();
  });

  it('«Mi lista» la añade de verdad (POST) y lo confirma con un aviso', async () => {
    const add = vi.fn(() => noContentResponse());
    const user = renderDetail('/peliculas/7', () => jsonResponse(movie), { 'POST /api/users/me/favorites/7': add });

    await user.click(await screen.findByRole('button', { name: /^Mi lista\s*—\s*Interstellar$/ }));

    expect(await screen.findByRole('button', { name: /^En mi lista\s*—\s*Interstellar$/ })).toBeInTheDocument();
    expect(await screen.findByText('«Interstellar» se ha añadido a tu lista.')).toBeInTheDocument();
    expect(add).toHaveBeenCalledTimes(1);
  });

  it('«Me gusta» va justo después de «Mi lista», es otro botón y da el «Me gusta» de verdad (PUT)', async () => {
    const like = vi.fn(() => noContentResponse());
    const user = renderDetail('/peliculas/7', () => jsonResponse(movie), { 'PUT /api/users/me/likes/movies/7': like });

    const myList = await screen.findByRole('button', { name: /^Mi lista\s*—\s*Interstellar$/ });
    const heart = screen.getByRole('button', { name: /^Me gusta\s*—\s*Interstellar$/ });
    // En la misma rejilla de acciones, a continuación de «Mi lista».
    expect(myList.nextElementSibling).toBe(heart);
    expect(heart).toHaveAttribute('aria-pressed', 'false');

    await user.click(heart);

    expect(await screen.findByRole('button', { name: /^Te gusta\s*—\s*Interstellar$/ })).toHaveAttribute('aria-pressed', 'true');
    // «Mi lista» no cambia: son dos cosas distintas.
    expect(screen.getByRole('button', { name: /^Mi lista\s*—\s*Interstellar$/ })).toBeInTheDocument();
    expect(like).toHaveBeenCalledTimes(1);
  });
});

/** Valor (`<dd>`) de un dato de la ficha, buscado por su nombre (`<dt>`). */
function factValue(term: string): HTMLElement {
  const sheet = screen.getByRole('region', { name: 'Ficha' });
  const dt = within(sheet).getByText(term, { selector: 'dt' });
  const dd = dt.nextElementSibling;
  if (!(dd instanceof HTMLElement) || dd.tagName !== 'DD') throw new Error(`«${term}» no tiene valor`);
  return dd;
}

describe('MovieDetailPage: ficha', () => {
  it('cada dato con su nombre: estreno, duración, géneros y fecha de alta (en UTC)', async () => {
    // 23:30 UTC del 3 de octubre: en el huso de Madrid ya sería día 4; se muestra el día de la API.
    renderDetail('/peliculas/7', () => jsonResponse({ ...movie, createdAt: '2026-10-03T23:30:00Z' }));

    const sheet = await screen.findByRole('region', { name: 'Ficha' });
    expect(within(sheet).getByRole('heading', { level: 2, name: 'Ficha' })).toBeInTheDocument();
    expect(factValue('Estreno')).toHaveTextContent('2014');
    expect(factValue('Duración')).toHaveTextContent('2h 49m');
    expect(factValue('En el catálogo desde')).toHaveTextContent('3 de octubre de 2026');
  });

  it('los géneros enlazan a /peliculas filtrada por ese género, con un nombre que empieza por el texto visible', async () => {
    renderDetail();

    const genres = within(await screen.findByRole('region', { name: 'Ficha' })).getAllByRole('link');
    expect(genres.map((link) => link.getAttribute('href'))).toEqual(['/peliculas?genero=1', '/peliculas?genero=2']);
    expect(genres[0]).toHaveAccessibleName('Ciencia ficción, ver todas las películas del género');
    expect(genres[1]).toHaveAccessibleName('Drama, ver todas las películas del género');
  });

  it('sin géneros ni fecha válida no deja datos vacíos: esos dos no aparecen', async () => {
    renderDetail('/peliculas/7', () => jsonResponse({ ...movie, genres: [], createdAt: 'no-es-una-fecha' }));

    const sheet = await screen.findByRole('region', { name: 'Ficha' });
    expect(within(sheet).getAllByRole('term').map((term) => term.textContent)).toEqual(['Estreno', 'Duración']);
    expect(within(sheet).queryByRole('link')).not.toBeInTheDocument();
    expect(sheet).not.toHaveTextContent('Invalid Date');
  });

  /**
   * Revisión QA: la ficha es un `<h2>` que va DESPUÉS del `<h1>` del título
   * (la navegación por encabezados no salta niveles ni encuentra la ficha antes
   * que el título), y el `<dl>` solo contiene grupos `<div>` con un `<dt>` y un `<dd>`.
   */
  it('jerarquía de encabezados: un solo h1 (el título) y después los h2 «Ficha» y «Valoraciones»; el <dl> está bien formado', async () => {
    renderDetail();

    const sheet = await screen.findByRole('region', { name: 'Ficha' });
    const headings = screen.getAllByRole('heading').map((heading) => `${heading.tagName}:${heading.textContent}`);
    expect(headings).toEqual(['H1:Interstellar', 'H2:Ficha', 'H2:Valoraciones']);

    const dl = sheet.querySelector('dl');
    expect(dl).not.toBeNull();
    for (const group of Array.from(dl!.children)) {
      expect(group.tagName).toBe('DIV');
      expect(Array.from(group.children).map((child) => child.tagName)).toEqual(['DT', 'DD']);
    }
  });

  it('una película de menos de una hora: «Duración» en minutos, sin «0h»', async () => {
    renderDetail('/peliculas/7', () => jsonResponse({ ...movie, duration: 45 }));

    await screen.findByRole('region', { name: 'Ficha' });
    expect(factValue('Duración')).toHaveTextContent(/^45m$/);
  });

  it('un administrador ve la misma ficha (con los enlaces de género) que un usuario', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(movie), AS_ADMIN);

    await screen.findByRole('link', { name: 'Editar Interstellar' });
    const sheet = screen.getByRole('region', { name: 'Ficha' });
    expect(within(sheet).getAllByRole('term').map((term) => term.textContent)).toEqual([
      'Estreno',
      'Duración',
      'Géneros',
      'En el catálogo desde',
    ]);
    expect(within(sheet).getAllByRole('link')).toHaveLength(2);
  });
});

/**
 * Valoraciones de 1 a 5 estrellas: van bajo la ficha (son un dato del título),
 * piden las de ESTA película y son iguales para USER y ADMIN (los dos pueden
 * valorar). El detalle de la sección está en `TitleRatingSection.test.tsx`.
 */
describe('MovieDetailPage: valoraciones', () => {
  it.each([
    ['un usuario', {}],
    ['un administrador', AS_ADMIN],
  ])('para %s: la nota media y «Tu valoración», justo después de la ficha', async (_role, extra) => {
    renderDetail('/peliculas/7', () => jsonResponse(movie), {
      ...extra,
      'GET /api/movies/7/rating': () => jsonResponse(makeTitleRating({ average: 4.2, count: 12, userRating: 4 })),
    });

    const section = await screen.findByRole('region', { name: 'Valoraciones' });
    expect(await within(section).findByText('4,2')).toBeInTheDocument();
    expect(section).toHaveTextContent('4,2 de 5 · 12 valoraciones');
    expect(within(section).getByRole('radio', { name: '4 estrellas' })).toBeChecked();
    expect(within(section).getByRole('button', { name: 'Quitar mi valoración' })).toBeInTheDocument();
    const sheet = screen.getByRole('region', { name: 'Ficha' });
    expect(sheet.compareDocumentPosition(section) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    // «Me gusta» sigue en la cabecera: las estrellas no lo sustituyen.
    expect(screen.getByRole('button', { name: /^Me gusta\s*—\s*Interstellar$/ })).toBeInTheDocument();
  });
});

describe('MovieDetailPage: «Volver a películas»', () => {
  it.each([
    ['un usuario', {}],
    ['un administrador', AS_ADMIN],
  ])('para %s, lleva a /peliculas y va antes del título (primera parada del contenido con Tab)', async (_role, extra) => {
    renderDetail('/peliculas/7', () => jsonResponse(movie), extra);

    const heading = await screen.findByRole('heading', { level: 1, name: 'Interstellar' });
    const back = screen.getByRole('link', { name: 'Volver a películas' });
    expect(back).toHaveAttribute('href', '/peliculas');
    expect(back.compareDocumentPosition(heading) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  });

  it('en «no encontrada» no se repite: ya está «Ver todas las películas»', async () => {
    renderDetail('/peliculas/7', () => errorResponse(404, 'RESOURCE_NOT_FOUND', 'Película no encontrada con id 7'));

    expect(await screen.findByRole('heading', { level: 1, name: 'Película no encontrada' })).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: 'Volver a películas' })).not.toBeInTheDocument();
  });
});

/**
 * Incidencia QA trailer-5: sin vídeo ni tráiler no hay «Ver ahora» ni «Ver
 * tráiler», y nada explicaba por qué. Un aviso breve lo dice, según el rol.
 */
describe('MovieDetailPage: aviso «sin vídeo ni tráiler» según el rol', () => {
  const USER_NOTE = 'Todavía no está disponible para ver.';
  const ADMIN_NOTE = 'No tiene vídeo ni tráiler: puedes añadirlos desde «Editar».';
  const nothing = makeMovie({ id: 7, title: 'Interstellar', videoUrl: null, trailerUrl: null });

  it('USER: «Todavía no está disponible para ver.», fuera de la rejilla de acciones', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(nothing));

    const note = await screen.findByText(USER_NOTE);
    expect(await screen.findByText('estado:ready')).toBeInTheDocument();
    expect(screen.queryByText(ADMIN_NOTE)).not.toBeInTheDocument();
    // Fuera de la rejilla: dentro contaría como una acción más (y «Mi lista», sola, dejaría de ocupar la fila).
    expect(screen.getByRole('button', { name: /^Mi lista/ }).parentElement!.contains(note)).toBe(false);
  });

  it('ADMIN: dice qué falta y que se añade desde «Editar» (que está al lado)', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(nothing), AS_ADMIN);

    expect(await screen.findByText(ADMIN_NOTE)).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Editar Interstellar' })).toBeInTheDocument();
    expect(screen.queryByText(USER_NOTE)).not.toBeInTheDocument();
  });

  it('mientras carga el rol, el texto de usuario (falla cerrado)', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(nothing), {
      [CURRENT_USER]: () => new Promise<Response>(() => {}),
    });

    expect(await screen.findByText(USER_NOTE)).toBeInTheDocument();
    expect(screen.getByText('estado:loading')).toBeInTheDocument();
  });

  it.each([
    ['con vídeo', { videoUrl: 'https://video.example/x', trailerUrl: null }],
    ['con tráiler', { videoUrl: null, trailerUrl: TRAILER }],
  ])('%s no hay aviso', async (_caso, overrides) => {
    renderDetail('/peliculas/7', () => jsonResponse({ ...nothing, ...overrides }));

    await screen.findByRole('heading', { level: 1, name: 'Interstellar' });
    expect(screen.queryByText(USER_NOTE)).not.toBeInTheDocument();
  });

  it('un vídeo con URL insegura cuenta como «sin vídeo»: hay aviso', async () => {
    renderDetail('/peliculas/7', () => jsonResponse({ ...nothing, videoUrl: 'javascript:alert(1)' }));

    expect(await screen.findByText(USER_NOTE)).toBeInTheDocument();
  });
});

describe('MovieDetailPage: «Editar» según el rol', () => {
  it('un usuario normal no ve «Editar» (ni siquiera cuando ya se sabe su rol)', async () => {
    renderDetail();

    await screen.findByRole('heading', { level: 1, name: 'Interstellar' });
    expect(await screen.findByText('estado:ready')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /^Editar/ })).not.toBeInTheDocument();
  });

  it('un administrador ve «Editar Interstellar», que lleva al formulario del panel', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(movie), AS_ADMIN);

    const edit = await screen.findByRole('link', { name: 'Editar Interstellar' });
    expect(edit).toHaveAttribute('href', '/admin/peliculas/7/editar');
    expect(edit).toHaveTextContent('Editar');
  });

  it('«Editar» y luego «Guardar cambios» vuelven a ESTA página, que ya muestra el dato nuevo', async () => {
    let current = movie;
    routeFetch(fetchMock, {
      ...FAVORITES,
      ...NO_SIMILAR,
      ...AS_ADMIN,
      [DETAIL]: () => jsonResponse(current),
      'GET /api/genres': () => jsonResponse(movie.genres),
      'PUT /api/movies/7': () => {
        current = { ...movie, title: 'Interstellar (versión extendida)' };
        return jsonResponse(current);
      },
    });
    const user = userEvent.setup();
    renderWithProviders(
      <FavoritesProvider>
        <Routes>
          <Route path="/peliculas/:id" element={<MovieDetailPage />} />
          <Route path="/admin/peliculas/:id/editar" element={<MovieFormPage />} />
        </Routes>
      </FavoritesProvider>,
      { session: true, route: '/peliculas/7' },
    );

    await user.click(await screen.findByRole('link', { name: 'Editar Interstellar' }));
    await screen.findByRole('heading', { name: 'Editar «Interstellar»' });
    // Se viene de la película: el enlace de arriba lo dice.
    expect(screen.getByRole('link', { name: 'Volver a la película' })).toHaveAttribute('href', '/peliculas/7');

    const title = screen.getByLabelText('Título');
    await user.clear(title);
    await user.type(title, 'Interstellar (versión extendida)');
    await user.click(screen.getByRole('button', { name: 'Guardar cambios' }));

    expect(await screen.findByRole('heading', { level: 1, name: 'Interstellar (versión extendida)' })).toBeInTheDocument();
    expect(screen.getByText('ruta:/peliculas/7')).toBeInTheDocument();
  });
});

describe('MovieDetailPage: estados', () => {
  it('mientras carga: la silueta de la página con «Cargando película...» y un h1 (oculto)', () => {
    renderDetail('/peliculas/7', () => new Promise<Response>(() => {}));

    // Anunciado en una región `role="status"` (las formas del esqueleto son decorativas).
    expect(screen.getByText('Cargando película...').closest('[role="status"]')).not.toBeNull();
    expect(screen.getAllByRole('heading', { level: 1 })).toHaveLength(1);
    expect(screen.getByRole('heading', { level: 1 })).toHaveClass('sr-only');
  });

  it.each([
    ['un usuario', {}],
    ['un administrador', AS_ADMIN],
  ])('404 para %s: «Película no encontrada» (h1), enlace a /peliculas y sin «Reintentar»', async (_role, extra) => {
    renderDetail('/peliculas/7', () => errorResponse(404, 'RESOURCE_NOT_FOUND', 'Película no encontrada con id 7'), extra);

    expect(await screen.findByText('estado:ready')).toBeInTheDocument();
    expect(await screen.findByRole('heading', { level: 1, name: 'Película no encontrada' })).toBeInTheDocument();
    expect(
      screen.getByText('Puede que la dirección no sea correcta o que la película se haya retirado del catálogo.'),
    ).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'Ver todas las películas' })).toHaveAttribute('href', '/peliculas');
    expect(screen.queryByRole('button', { name: 'Reintentar' })).not.toBeInTheDocument();
    await waitFor(() => expect(document.title).toBe('Película no encontrada — StreamBox'));
  });

  it.each([['abc'], ['0'], ['1.5'], ['-3']])('un id mal formado (%s) es «no encontrada» sin llegar a pedir nada', (id) => {
    renderDetail(`/peliculas/${id}`);

    expect(screen.getByRole('heading', { level: 1, name: 'Película no encontrada' })).toBeInTheDocument();
    expect(fetchMock.mock.calls.some(([url]) => String(url).startsWith('/api/movies'))).toBe(false);
  });

  it('error del servidor: mensaje y «Reintentar» vuelve a pedirla', async () => {
    let fail = true;
    const user = renderDetail('/peliculas/7', () => (fail ? errorResponse(500, 'INTERNAL_ERROR', 'boom') : jsonResponse(movie)));

    expect(await screen.findByRole('heading', { name: 'No se pudo cargar la película' })).toBeInTheDocument();
    expect(screen.getAllByRole('heading', { level: 1 })).toHaveLength(1);
    fail = false;
    await user.click(screen.getByRole('button', { name: 'Reintentar' }));

    expect(await screen.findByRole('heading', { level: 1, name: 'Interstellar' })).toBeInTheDocument();
  });
});

/**
 * Casos límite añadidos en la revisión de QA: lo que la página promete en su
 * documentación (rol que falla cerrado, ids que no se pueden representar, la
 * renovación de la sesión) y que los tests anteriores no fijaban.
 */
describe('MovieDetailPage: casos límite', () => {
  it('mientras se carga el usuario (que resulta ser ADMIN) no aparece «Editar»; aparece al confirmarse el rol', async () => {
    let answerUser!: (response: Response) => void;
    renderDetail('/peliculas/7', () => jsonResponse(movie), {
      [CURRENT_USER]: () => new Promise<Response>((resolve) => (answerUser = resolve)),
    });

    // La película ya está en pantalla, pero el rol aún no se sabe: se trata como USER.
    expect(await screen.findByRole('heading', { level: 1, name: 'Interstellar' })).toBeInTheDocument();
    expect(screen.getByText('estado:loading')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /^Editar/ })).not.toBeInTheDocument();

    await act(async () => answerUser(jsonResponse(makeUser({ role: 'ADMIN' }))));

    expect(await screen.findByRole('link', { name: 'Editar Interstellar' })).toBeInTheDocument();
  });

  it('si no se puede saber el rol (/users/me da 500), «Editar» no aparece: falla cerrado', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(movie), {
      [CURRENT_USER]: () => errorResponse(500, 'INTERNAL_ERROR', 'boom'),
    });

    expect(await screen.findByRole('heading', { level: 1, name: 'Interstellar' })).toBeInTheDocument();
    expect(await screen.findByText('estado:error')).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: /^Editar/ })).not.toBeInTheDocument();
  });

  it.each([['99999999999999999999'], ['9007199254740993']])(
    'un id que JavaScript no representa con exactitud (%s) es «no encontrada» sin pedir OTRA película',
    (id) => {
      renderDetail(`/peliculas/${id}`);

      expect(screen.getByRole('heading', { level: 1, name: 'Película no encontrada' })).toBeInTheDocument();
      expect(fetchMock.mock.calls.some(([url]) => String(url).startsWith('/api/movies'))).toBe(false);
    },
  );

  it('un 401 del detalle pasa por la renovación de la sesión (un solo refresh) y la petición se repite UNA vez', async () => {
    let first = true;
    const refresh = vi.fn(() => noContentResponse());
    renderDetail(
      '/peliculas/7',
      () => {
        if (!first) return jsonResponse(movie);
        first = false;
        return errorResponse(401, 'UNAUTHORIZED', 'No autenticado.');
      },
      { 'POST /api/auth/refresh': refresh },
    );

    expect(await screen.findByRole('heading', { level: 1, name: 'Interstellar' })).toBeInTheDocument();
    expect(refresh).toHaveBeenCalledTimes(1);
    expect(fetchMock.mock.calls.filter(([url]) => String(url) === '/api/movies/7')).toHaveLength(2);
    expect(screen.queryByRole('button', { name: 'Reintentar' })).not.toBeInTheDocument();
  });
});

describe('MovieDetailPage: reproductor integrado y progreso', () => {
  const direct = { ...movie, videoUrl: 'https://cdn.example/interstellar.mp4' };
  const PROGRESS = 'GET /api/users/me/progress/movies/7';

  it('sin progreso, «Ver ahora» lleva al reproductor de StreamBox (no a otra pestaña)', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(direct), { [PROGRESS]: noContentResponse });

    const watch = await screen.findByRole('link', { name: 'Ver ahora Interstellar' });
    expect(watch).toHaveAttribute('href', '/ver/peliculas/7');
    expect(watch).not.toHaveAttribute('target');
    expect(screen.queryByRole('progressbar')).not.toBeInTheDocument();
  });

  it('a medias: «Reanudar», con la barra de lo visto y lo que queda en palabras', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(direct), {
      [PROGRESS]: () =>
        jsonResponse({ positionSeconds: 3000, durationSeconds: 5040, finished: false, updatedAt: '2026-11-21T10:00:00Z' }),
    });

    const watch = await screen.findByRole('link', { name: 'Reanudar Interstellar' });
    expect(watch).toHaveAttribute('href', '/ver/peliculas/7');
    const bar = screen.getByRole('progressbar', { name: 'Quedan 34 min' });
    expect(bar).toHaveAttribute('value', '3000');
    expect(bar).toHaveAttribute('max', '5040');
  });

  it('vista y vuelta a empezar: «Reanudar» (manda la posición) y la barra dice las dos cosas, «Visto · Quedan…»', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(direct), {
      [PROGRESS]: () =>
        jsonResponse({
          positionSeconds: 3000,
          durationSeconds: 5040,
          finished: false,
          watched: true,
          updatedAt: '2026-11-21T10:00:00Z',
        }),
    });

    expect(await screen.findByRole('link', { name: 'Reanudar Interstellar' })).toBeInTheDocument();
    expect(screen.getByRole('progressbar', { name: 'Visto · Quedan 34 min' })).toHaveAttribute('value', '3000');
    expect(screen.queryByRole('link', { name: 'Volver a ver Interstellar' })).not.toBeInTheDocument();
  });

  it('terminada: «Volver a ver» (empieza desde el principio), sin barra', async () => {
    renderDetail('/peliculas/7', () => jsonResponse(direct), {
      [PROGRESS]: () =>
        jsonResponse({ positionSeconds: 5000, durationSeconds: 5040, finished: true, updatedAt: '2026-11-21T10:00:00Z' }),
    });

    expect(await screen.findByRole('link', { name: 'Volver a ver Interstellar' })).toHaveAttribute('href', '/ver/peliculas/7');
    expect(screen.queryByRole('progressbar')).not.toBeInTheDocument();
  });

  it('un vídeo que no es un archivo directo sigue abriéndose en otra pestaña, y no se pide progreso', async () => {
    renderDetail();

    const watch = await screen.findByRole('link', { name: 'Ver ahora Interstellar (se abre en una pestaña nueva)' });
    expect(watch).toHaveAttribute('href', 'https://video.example/interstellar');
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes('/progress/'))).toBe(false);
  });
});
