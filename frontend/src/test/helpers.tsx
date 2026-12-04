/**
 * Utilidades compartidas por los tests: fábricas de datos, respuestas HTTP
 * simuladas y un `render` con los proveedores reales de la aplicación.
 *
 * Se usan los proveedores REALES (`ToastProvider`, `AuthProvider`, router) y no
 * simulacros: así los tests de pantallas comprueban también cómo se integran con
 * la sesión y los avisos, y lo único que se finge es la red (`fetch`).
 */
import { render } from '@testing-library/react';
import type { RenderResult } from '@testing-library/react';
import { QueryClientProvider } from '@tanstack/react-query';
import type { QueryClient } from '@tanstack/react-query';
import type { ReactElement } from 'react';
import { MemoryRouter, parsePath } from 'react-router-dom';
import type { Mock } from 'vitest';
import { AuthProvider } from '../context/AuthContext';
import { InAppHistoryProvider } from '../context/InAppHistoryContext';
import { ToastProvider } from '../context/ToastContext';
import { LocationProbe } from './LocationProbe';
import { createTestQueryClient } from './queryClient';
import type {
  ApiErrorBody,
  ContinueWatchingItem,
  Episode,
  Genre,
  Movie,
  PageResponse,
  Recommendations,
  Series,
  SeriesDetail,
  TitleRating,
  User,
  WatchHistoryItem,
  WatchStats,
} from '../lib/types';

/** Crea un usuario de prueba (`UserResponse`); por defecto, rol `USER`. */
export function makeUser(overrides: Partial<User> = {}): User {
  return {
    id: 1,
    username: 'ana',
    email: 'ana@example.com',
    role: 'USER',
    createdAt: '2026-01-01T10:00:00Z',
    avatar: null,
    genresOnboardingPending: false,
    ...overrides,
  };
}

/** Clave de {@link routeFetch} de la petición que `AuthProvider` lanza siempre que hay sesión. */
export const CURRENT_USER = 'GET /api/users/me';

/**
 * Clave de {@link routeFetch} de la configuración del CAPTCHA, que piden el login
 * y el registro al montarse. Por defecto, desactivado ({@link CAPTCHA_DISABLED}):
 * la pantalla queda como sin CAPTCHA. Los tests del CAPTCHA la sobrescriben.
 */
export const CAPTCHA_CONFIG = 'GET /api/auth/captcha';

/** Respuesta de `GET /api/auth/captcha` con el CAPTCHA desactivado (la de los entornos sin claves). */
export const CAPTCHA_DISABLED = { enabled: false, siteKey: null } as const;

/** Clave de {@link routeFetch} de la lista de series favoritas, que `FavoritesProvider` pide siempre al montarse. */
export const FAVORITE_SERIES = 'GET /api/users/me/favorites/series';

/** Claves de {@link routeFetch} de los «Me gusta», que `useLikes` pide en la página de un título y en el perfil. */
export const LIKED_MOVIES = 'GET /api/users/me/likes/movies';
export const LIKED_SERIES = 'GET /api/users/me/likes/series';

/** Clave de {@link routeFetch} de las recomendaciones de la portada (`RecommendedRows`). */
export const RECOMMENDATIONS = 'GET /api/users/me/recommendations?limit=12';

/** Recomendaciones de prueba; por defecto, las de quien no tiene géneros favoritos ni «Me gusta» (`NONE`). */
export function makeRecommendations(overrides: Partial<Recommendations> = {}): Recommendations {
  return { basis: 'NONE', movies: [], series: [], ...overrides };
}

/** Clave de {@link routeFetch} de los géneros favoritos («Tus gustos»), que pide el perfil. */
export const FAVORITE_GENRES = 'GET /api/users/me/genres';

/** Clave de {@link routeFetch} de los géneros que se pueden elegir (bienvenida y editor de «Tus gustos»). */
export const GENRE_OPTIONS = 'GET /api/users/me/genres/options';

/**
 * Géneros elegibles por defecto en {@link routeFetch}: tres, justo el mínimo para
 * poder elegir («Tus gustos» y la tarjeta de la portada los necesitan).
 */
export const DEFAULT_GENRE_OPTIONS: Genre[] = [
  { id: 901, name: 'Acción' },
  { id: 902, name: 'Comedia' },
  { id: 903, name: 'Drama' },
];

/** Clave de {@link routeFetch} para guardar los géneros favoritos. */
export const SAVE_FAVORITE_GENRES = 'PUT /api/users/me/genres';

/** «Seguir viendo» de la portada (`GET /api/users/me/continue-watching?limit=12`); por defecto, vacío. */
export const CONTINUE_WATCHING = 'GET /api/users/me/continue-watching?limit=12';

/** «Vistos recientemente» del perfil (`GET /api/users/me/watch-history?limit=12`); por defecto, vacío. */
export const WATCH_HISTORY = 'GET /api/users/me/watch-history?limit=12';

/**
 * Valoraciones de un título (`GET /api/{movies|series}/{id}/rating`), que pide la
 * página de cada película y de cada serie. Por defecto (ver {@link routeFetch}),
 * sin valoraciones ({@link makeTitleRating}). El id cambia en cada test, así que
 * el valor por defecto va por patrón y no por clave exacta.
 */
const TITLE_RATING_PATTERN = /^GET \/api\/(movies|series)\/\d+\/rating$/;

/** Valoraciones de prueba; por defecto, las de un título que nadie ha valorado. */
export function makeTitleRating(overrides: Partial<TitleRating> = {}): TitleRating {
  return { average: null, count: 0, userRating: null, ...overrides };
}

/** Cifras de lo visto del perfil (`GET /api/users/me/watch-stats`); por defecto, todo a cero. */
export const WATCH_STATS = 'GET /api/users/me/watch-stats';

/** Cifras de lo visto de prueba; por defecto, las de quien aún no ha visto nada (todo a cero). */
export function makeWatchStats(overrides: Partial<WatchStats> = {}): WatchStats {
  return { finishedMovies: 0, finishedEpisodes: 0, watchedSeconds: 0, ...overrides };
}

/**
 * Crea una entrada del historial de visionado (`WatchHistoryItemResponse`). Por
 * defecto, una PELÍCULA a medias («Dune», 10 de 50 min). Para un episodio:
 * `{ type: 'EPISODE', seasonNumber, episodeNumber, seriesId, seriesTitle }`
 * (`id`/`title` del episodio, `imageUrl` de la serie).
 */
export function makeWatchHistoryItem(overrides: Partial<WatchHistoryItem> = {}): WatchHistoryItem {
  return {
    type: 'MOVIE',
    id: 1,
    title: 'Dune',
    imageUrl: 'https://img.example/dune.jpg',
    seasonNumber: null,
    episodeNumber: null,
    seriesId: null,
    seriesTitle: null,
    positionSeconds: 600,
    durationSeconds: 3000,
    finished: false,
    // Como en el servidor: lo terminado por posición también está visto. Para «lo está volviendo a ver»,
    // `{ watched: true, finished: false }`.
    watched: overrides.finished ?? false,
    updatedAt: '2026-11-21T09:00:00Z',
    ...overrides,
  };
}

/** Clave de {@link routeFetch} de la renovación de la sesión, que `apiFetch` pide ante un 401. */
export const REFRESH_SESSION = 'POST /api/auth/refresh';

/**
 * Respuesta del servidor cuando no hay sesión que renovar (401 `SESSION_EXPIRED`;
 * el real además borra las dos cookies). Es la respuesta por defecto de
 * {@link REFRESH_SESSION} en {@link routeFetch}.
 */
export function sessionExpiredResponse(): Response {
  return errorResponse(401, 'SESSION_EXPIRED', 'La sesión ha caducado. Inicia sesión de nuevo.');
}

/** Crea una película de prueba; cada test solo especifica lo que le importa. */
export function makeMovie(overrides: Partial<Movie> = {}): Movie {
  const id = overrides.id ?? 1;
  return {
    id,
    title: `Película ${id}`,
    description: `Sinopsis de la película ${id}.`,
    duration: 108,
    releaseYear: 2020,
    imageUrl: `https://img.example/${id}.webp`,
    backdropUrl: null,
    videoUrl: `https://video.example/${id}`,
    trailerUrl: null,
    subtitlesUrl: null,
    createdAt: '2026-01-01T10:00:00Z',
    genres: [],
    ...overrides,
  };
}

/** Crea una serie de prueba (`SeriesResponse`): por defecto, terminada, con 2 temporadas y 5 episodios. */
export function makeSeries(overrides: Partial<Series> = {}): Series {
  const id = overrides.id ?? 1;
  return {
    id,
    title: `Serie ${id}`,
    description: `Sinopsis de la serie ${id}.`,
    releaseYear: 2019,
    endYear: 2022,
    imageUrl: `https://img.example/series-${id}.webp`,
    backdropUrl: null,
    createdAt: '2026-01-01T10:00:00Z',
    genres: [],
    seasonCount: 2,
    episodeCount: 5,
    trailerUrl: null,
    ...overrides,
  };
}

/** Crea un episodio de prueba; el id por defecto deriva de temporada y número para que sea único. */
export function makeEpisode(overrides: Partial<Episode> = {}): Episode {
  const seasonNumber = overrides.seasonNumber ?? 1;
  const episodeNumber = overrides.episodeNumber ?? 1;
  return {
    id: seasonNumber * 100 + episodeNumber,
    seasonNumber,
    episodeNumber,
    title: `Episodio ${episodeNumber}`,
    description: `Sinopsis del episodio ${episodeNumber}.`,
    duration: 45,
    videoUrl: `https://video.example/s${seasonNumber}e${episodeNumber}`,
    subtitlesUrl: null,
    imageUrl: null,
    ...overrides,
  };
}

/**
 * Crea el detalle de una serie (`SeriesDetailResponse`). Si no se pasan
 * temporadas, genera dos (con 3 y 2 episodios); `seasonCount` y `episodeCount`
 * se calculan a partir de ellas para que sean coherentes.
 */
export function makeSeriesDetail(overrides: Partial<SeriesDetail> = {}): SeriesDetail {
  const seasons = overrides.seasons ?? [
    { seasonNumber: 1, episodes: [1, 2, 3].map((n) => makeEpisode({ seasonNumber: 1, episodeNumber: n })) },
    { seasonNumber: 2, episodes: [1, 2].map((n) => makeEpisode({ seasonNumber: 2, episodeNumber: n })) },
  ];
  return {
    ...makeSeries(overrides),
    seasonCount: seasons.length,
    episodeCount: seasons.reduce((sum, season) => sum + season.episodes.length, 0),
    ...overrides,
    seasons,
  };
}

/**
 * Crea un elemento de «Seguir viendo» (`ContinueWatchingItemResponse`). Por
 * defecto, un episodio A MEDIAS (T1:E2 de «Dark», 10 de 50 min, `upNext: false`).
 * Para el siguiente episodio sin empezar: `{ upNext: true, positionSeconds: null,
 * durationSeconds: null }` (el contrato solo admite los nulos con `upNext`).
 */
export function makeContinueWatchingItem(overrides: Partial<ContinueWatchingItem> = {}): ContinueWatchingItem {
  return {
    type: 'EPISODE',
    id: 102,
    title: 'Mentiras',
    imageUrl: 'https://img.example/dark.jpg',
    seasonNumber: 1,
    episodeNumber: 2,
    seriesId: 3,
    seriesTitle: 'Dark',
    upNext: false,
    positionSeconds: 600,
    durationSeconds: 3000,
    updatedAt: '2026-11-21T09:00:00Z',
    ...overrides,
  };
}

/** Crea una página de resultados (de películas o series) con los metadatos de paginación coherentes. */
export function makePage<T = Movie>(content: T[], overrides: Partial<PageResponse<T>> = {}): PageResponse<T> {
  return {
    content,
    page: 0,
    size: 20,
    totalElements: content.length,
    totalPages: 1,
    hasNext: false,
    hasPrevious: false,
    approximate: false,
    ...overrides,
  };
}

/** Respuesta JSON simulada (`fetch` real devolvería un `Response` igual). */
export function jsonResponse(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

/** Respuesta de error con el formato `ErrorResponse` del backend. */
export function errorResponse(
  status: number,
  code: string,
  message: string,
  extra: Partial<ApiErrorBody> = {},
  headers: Record<string, string> = {},
): Response {
  const body: ApiErrorBody = {
    timestamp: '2026-01-01T10:00:00Z',
    status,
    error: 'Error',
    code,
    message,
    path: '/api/test',
    ...extra,
  };
  return jsonResponse(body, status, headers);
}

/** Respuesta sin cuerpo (204 No Content). */
export function noContentResponse(): Response {
  return new Response(null, { status: 204 });
}

/** Respuesta (o promesa de ella) que devuelve un endpoint simulado en {@link routeFetch}. */
type RouteHandler = (request: { url: string; init: RequestInit }) => Response | Promise<Response>;

/**
 * ¿Simula el servidor que el navegador trae una cookie de sesión válida? Lo fija
 * {@link renderWithProviders} (`session: true`); {@link routeFetch} lo consulta al
 * responder `GET /api/users/me`. Se lee al atender la petición, no al configurar
 * `routeFetch`, así que el orden entre ambas llamadas da igual.
 */
let sessionActive = false;

/**
 * Manejador de `GET /api/users/me` para un usuario concreto que respeta la sesión
 * simulada: con `session: true` responde con `user` y sin ella con 401. Úsalo en
 * lugar de `() => jsonResponse(user)` cuando el test también comprueba el caso
 * «sin sesión».
 */
export function currentUserAs(user: User): () => Response {
  return () => (sessionActive ? jsonResponse(user) : errorResponse(401, 'UNAUTHORIZED', 'No autenticado.'));
}

/**
 * Configura un `fetch` simulado que responde según `"MÉTODO /ruta?query"`
 * (p. ej. `'POST /api/users/me/favorites/1'`). Una ruta sin manejador hace fallar
 * el test con un mensaje claro en lugar de devolver algo inventado.
 *
 * Única excepción: {@link CURRENT_USER} (`GET /api/users/me`) responde por
 * defecto con un usuario normal ({@link makeUser}) si `renderWithProviders` se
 * llamó con `session: true`, y con 401 si no. `AuthProvider` lo pide SIEMPRE al
 * arrancar (así descubre la sesión), así que todas las pantallas lo lanzan aunque no
 * tenga nada que ver con lo que prueban; repetirlo en cada test solo añadiría
 * ruido. Quien prueba el rol lo sobrescribe pasando su propio manejador.
 *
 * Por el mismo motivo, {@link FAVORITE_SERIES} responde por defecto con una
 * lista vacía: `FavoritesProvider` la pide junto a la de películas en TODAS las
 * pantallas con la lista (portada, buscador, barra...), y los tests anteriores a
 * las series no tienen nada que decir de ella. Los tests de series favoritas la
 * sobrescriben. (La de películas no tiene valor por defecto: sus tests ya la declaran.)
 *
 * Lo mismo con los «Me gusta» ({@link LIKED_MOVIES} y {@link LIKED_SERIES}:
 * listas vacías) y las recomendaciones ({@link RECOMMENDATIONS}: sin «Me
 * gusta», nada que pintar): la página de cada título, el perfil y la portada
 * los piden siempre, y los tests anteriores a ellos no tienen nada que decir.
 * También los géneros favoritos ({@link FAVORITE_GENRES}: ninguno), que el perfil
 * pide siempre en «Tus gustos». Las opciones ({@link GENRE_OPTIONS}) responden
 * con {@link DEFAULT_GENRE_OPTIONS} (tres, justo el mínimo): la portada las pide
 * para decidir si pinta la tarjeta «Dinos qué géneros te gustan…», y los tests
 * de la portada anteriores a esa regla no tienen nada que decir de ellas. La
 * bienvenida, el editor y los tests de «menos de 3» declaran las suyas. (El
 * `PUT` no tiene valor por defecto: sus tests lo declaran.)
 *
 * «Seguir viendo» ({@link CONTINUE_WATCHING}) responde vacío: la portada lo pide
 * siempre y sin nada a medias no pinta nada, como antes de existir. El
 * historial ({@link WATCH_HISTORY}: vacío) y las cifras de lo visto
 * ({@link WATCH_STATS}: ceros), igual: el perfil los pide siempre.
 *
 * Las valoraciones de cualquier título (`GET /api/{movies|series}/{id}/rating`)
 * responden «sin valoraciones» ({@link makeTitleRating}): la página de cada
 * título las pide siempre. Un manejador con la clave exacta gana a este.
 *
 * Y {@link REFRESH_SESSION} (`POST /api/auth/refresh`) responde por defecto 401
 * `SESSION_EXPIRED` («no hay sesión que renovar»): `apiFetch` lo pide ante
 * cualquier 401 de una ruta autenticada, también en el arranque sin sesión, así
 * que un 401 simulado sigue significando «sesión caducada» como antes del refresh
 * token. Los tests de la renovación lo sobrescriben.
 *
 * @param fetchMock el `vi.fn()` instalado como `fetch` global
 * @param routes manejadores por clave `"MÉTODO URL"`; se pueden cambiar entre pasos del test
 */
export function routeFetch(fetchMock: Mock<typeof fetch>, routes: Record<string, RouteHandler>): void {
  const withDefaults: Record<string, RouteHandler> = {
    [CURRENT_USER]: () =>
      sessionActive ? jsonResponse(makeUser()) : errorResponse(401, 'UNAUTHORIZED', 'No autenticado.'),
    [FAVORITE_SERIES]: () => jsonResponse([]),
    [LIKED_MOVIES]: () => jsonResponse([]),
    [LIKED_SERIES]: () => jsonResponse([]),
    [RECOMMENDATIONS]: () => jsonResponse(makeRecommendations()),
    [FAVORITE_GENRES]: () => jsonResponse([]),
    [GENRE_OPTIONS]: () => jsonResponse(DEFAULT_GENRE_OPTIONS),
    [CONTINUE_WATCHING]: () => jsonResponse([]),
    [WATCH_HISTORY]: () => jsonResponse([]),
    [WATCH_STATS]: () => jsonResponse(makeWatchStats()),
    [REFRESH_SESSION]: sessionExpiredResponse,
    [CAPTCHA_CONFIG]: () => jsonResponse(CAPTCHA_DISABLED),
    ...routes,
  };
  fetchMock.mockImplementation(async (input, init = {}) => {
    const key = `${init.method ?? 'GET'} ${String(input)}`;
    const handler =
      withDefaults[key] ?? (TITLE_RATING_PATTERN.test(key) ? () => jsonResponse(makeTitleRating()) : undefined);
    if (!handler) throw new Error(`Petición no prevista en el test: ${key}`);
    return handler({ url: String(input), init });
  });
}

/** Peticiones que se hacen solas al montar la pantalla y que {@link apiCalls} no cuenta. */
const MOUNT_REQUESTS = new Set(['/api/users/me', '/api/auth/refresh', '/api/auth/captcha']);

/**
 * Llamadas hechas al `fetch` simulado SIN contar el chequeo de sesión
 * (`GET /api/users/me`, y el `POST /api/auth/refresh` que lo sigue cuando da 401)
 * que `AuthProvider` hace siempre al montarse, ni la configuración del CAPTCHA
 * (`GET /api/auth/captcha`) que piden el login y el registro al abrirse. Sirve
 * para afirmar «este formulario no ha llamado al servidor» sin que el arranque cuente.
 */
export function apiCalls(fetchMock: Mock<typeof fetch>): Parameters<typeof fetch>[] {
  return fetchMock.mock.calls.filter(([url]) => !MOUNT_REQUESTS.has(String(url)));
}

/** Opciones de {@link renderWithProviders}. */
interface RenderOptions {
  /** Ruta inicial del router en memoria. */
  route?: string;
  /**
   * `true` = hay una sesión abierta (la cookie HttpOnly existe): `GET /users/me`
   * responde con el usuario de {@link routeFetch}. Sin ella responde 401 («no hay
   * sesión»), que es lo que averigua `AuthProvider` al arrancar.
   */
  session?: boolean;
  /** Estado de navegación de la entrada inicial (`location.state`), p. ej. la "vuelta al listado". */
  routeState?: unknown;
  /**
   * Caché de datos del servidor. Por defecto, una nueva (`createTestQueryClient`):
   * ningún test ve lo que cargó otro. Pásala para inspeccionarla desde el test.
   */
  queryClient?: QueryClient;
}

/**
 * Renderiza `ui` dentro de router en memoria + caché de datos + avisos + sesión, igual que `App`.
 * Además de `ui` pinta un texto `ruta:/xxx` con la ruta actual para comprobar
 * redirecciones sin depender de cómo esté montado el router.
 */
export function renderWithProviders(ui: ReactElement, options: RenderOptions = {}): RenderResult {
  sessionActive = options.session === true;
  const route = options.route ?? '/';
  // Con estado, la entrada se pasa como objeto (`parsePath` separa ruta, búsqueda y fragmento).
  const entry = options.routeState === undefined ? route : { ...parsePath(route), state: options.routeState };
  const queryClient = options.queryClient ?? createTestQueryClient();
  return render(
    <MemoryRouter initialEntries={[entry]}>
      <InAppHistoryProvider>
        <QueryClientProvider client={queryClient}>
          <ToastProvider>
            <AuthProvider>
              {ui}
              <LocationProbe />
            </AuthProvider>
          </ToastProvider>
        </QueryClientProvider>
      </InAppHistoryProvider>
    </MemoryRouter>,
  );
}
