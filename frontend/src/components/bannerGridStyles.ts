/**
 * Rejilla interior del banner destacado: en móvil, póster pequeño a la
 * izquierda del título y el resto a todo el ancho debajo; desde `md`, una fila
 * con el póster junto a la columna de texto.
 *
 * Está en un archivo aparte (como `posterGridStyles.ts`) porque la usan DOS
 * piezas que tienen que medir lo mismo: `FeaturedBanner` y `CatalogSkeleton`,
 * su esqueleto de carga. Lo mismo vale para el resto de constantes de este
 * archivo (las de la página de un título), que comparten las páginas de
 * película y serie y su esqueleto, `DetailSkeleton`. Si cada una llevara su copia, un cambio de espaciado en
 * el banner dejaría al esqueleto desalineado y la página "saltaría" al llegar
 * los datos.
 *
 * La rejilla va sin el relleno vertical ({@link BANNER_GRID_CLASS} y
 * {@link DETAIL_BANNER_GRID_CLASS} añaden cada una el suyo): si la cabecera de
 * la página sumara su relleno al del banner, habría dos clases `pt-*` sin
 * prefijo en el mismo elemento y no estaría claro cuál gana (en Tailwind lo
 * decide el orden del CSS generado, no el del atributo `class`).
 */
const BANNER_GRID_BASE_CLASS =
  'grid grid-cols-[6rem_minmax(0,1fr)] items-center gap-x-4 gap-y-5 px-4 sm:grid-cols-[7.5rem_minmax(0,1fr)] sm:gap-x-6 sm:px-6 md:flex md:gap-10 lg:gap-12';

/** Rejilla del banner de la portada y de `/series` (ver {@link BANNER_GRID_BASE_CLASS}). */
export const BANNER_GRID_CLASS = `${BANNER_GRID_BASE_CLASS} pt-6 pb-8 md:pt-10 md:pb-12`;

/**
 * Contenedor de las páginas de un título (`/peliculas/:id`, `/series/:id`):
 * centrado y con ancho máximo, el mismo que usan `/perfil` y el panel de
 * administración (`max-w-6xl`).
 *
 * **Por qué centrado aquí y no en la portada.** En la portada, debajo del
 * banner vienen filas de tarjetas que llenan el ancho de la ventana, así que
 * alinear el banner a la izquierda con ellas tiene sentido. En la página de un
 * título no hay filas: a 1280 px el contenido se quedaba en una franja a la
 * izquierda y más de la mitad de la pantalla vacía. Centrar el contenido en un
 * ancho máximo equilibra la composición en cualquier pantalla ancha (1440,
 * 1920...) sin estirar las líneas de lectura; el fondo desenfocado del banner
 * sigue a sangre, de borde a borde.
 */
export const DETAIL_CONTAINER_CLASS = 'mx-auto w-full max-w-6xl';

/**
 * Rejilla del banner en la página de un título: la del banner, centrada y con
 * más aire abajo en escritorio. Arriba lleva menos relleno que el banner de la
 * portada porque encima tiene la fila del enlace de vuelta
 * ({@link DETAIL_BACK_ROW_CLASS}), que ya separa el póster de la barra superior.
 */
export const DETAIL_BANNER_GRID_CLASS = `${BANNER_GRID_BASE_CLASS} ${DETAIL_CONTAINER_CLASS} pt-2 pb-8 md:pt-4 md:pb-12 lg:pt-8 lg:pb-16`;

/**
 * Fila del enlace de vuelta («Volver a películas», «Volver a series») en la
 * página de un título: encima del póster y del `<h1>`, dentro del banner (sobre
 * su fondo desenfocado, que así sigue llegando hasta la barra superior sin un
 * corte) y alineada con el resto del contenido centrado. La comparten
 * `FeaturedBanner` y su esqueleto, `DetailSkeleton`, para que la cabecera no
 * salte al llegar los datos.
 */
export const DETAIL_BACK_ROW_CLASS = `${DETAIL_CONTAINER_CLASS} px-4 pt-3 sm:px-6 md:pt-5 lg:pt-6`;

/** Ancho del póster nítido del banner (portada y `/series`) desde `md`. */
export const BANNER_POSTER_SIZE_CLASS = 'md:w-48 lg:w-56';

/**
 * Ancho del póster en la página de un título: algo mayor que en el banner,
 * porque aquí el póster es la imagen principal de la página y no comparte
 * pantalla con filas de tarjetas.
 */
export const DETAIL_POSTER_SIZE_CLASS = 'md:w-52 lg:w-64 xl:w-72';

/**
 * Alto mínimo del banner de la portada y de `/series` cuando, desde `md`, tiene
 * imagen de fondo nítida y por eso NO lleva póster: el alto que tendría el
 * póster de {@link BANNER_POSTER_SIZE_CLASS} (2:3: `w-48` → 18rem, `w-56` →
 * 21rem). Así el banner mide lo mismo que su esqueleto, que no sabe si habrá
 * imagen de fondo, y las filas de debajo no saltan al llegar los datos. Si
 * cambia el ancho del póster, hay que cambiar esto (lo vigila un test).
 *
 * Va en la columna de texto (que ocupa el sitio del póster y no tiene relleno),
 * NUNCA en la rejilla: con `border-box`, el `min-height` de la rejilla incluiría
 * su relleno vertical y el banner quedaría más bajo que con póster.
 */
export const BANNER_BACKDROP_MIN_HEIGHT_CLASS = 'md:min-h-72 lg:min-h-84';

/**
 * Lo mismo para la página de un título ({@link DETAIL_POSTER_SIZE_CLASS}:
 * `w-52` → 19,5rem, `w-64` → 24rem, `w-72` → 27rem).
 */
export const DETAIL_BACKDROP_MIN_HEIGHT_CLASS = 'md:min-h-78 lg:min-h-96 xl:min-h-108';

/**
 * Cuerpo de la página de una serie bajo el banner: en móvil y tableta, una
 * columna (episodios y después la ficha); desde `lg`, los episodios a la
 * izquierda y la ficha en una columna lateral estrecha. Así, en escritorio, la
 * lista de episodios no se estira a todo el ancho (con el «Ver» a un metro del
 * título) y la ficha ocupa el sitio que antes quedaba vacío.
 */
export const SERIES_BODY_GRID_CLASS =
  'grid gap-10 lg:grid-cols-[minmax(0,1fr)_18rem] lg:gap-12 xl:grid-cols-[minmax(0,1fr)_20rem]';

/**
 * Ficha de una película: banda bajo el banner, separada por una línea que la
 * ancla al ancho del contenedor (sin ella, a 1920 px parecía flotar suelta).
 * En móvil, rejilla de dos columnas; desde `sm`, los datos en línea.
 */
export const MOVIE_FACTS_CLASS = 'border-t border-line pt-6 md:pt-8';

/** Lista de la ficha de una película (ver {@link MOVIE_FACTS_CLASS}). */
export const MOVIE_FACTS_LIST_CLASS = 'grid grid-cols-2 gap-x-6 gap-y-5 sm:flex sm:flex-wrap sm:gap-x-12';

/**
 * Valoraciones de una película (`TitleRatingSection`): otra banda bajo la ficha,
 * con la misma línea superior que la ancla al ancho del contenedor. Van con la
 * ficha porque son datos del título (la nota media), no una acción del banner.
 */
export const MOVIE_RATING_CLASS = 'mt-8 border-t border-line pt-6 md:mt-10 md:pt-8';

/**
 * Columna lateral de una serie (ficha y valoraciones, una encima de otra): en
 * móvil y tableta, debajo de los episodios; desde `lg`, junto a ellos.
 * `lg:self-start` va aquí y no en cada tarjeta: dentro de esta columna (`flex`),
 * `self-start` encogería cada tarjeta a lo ancho de su contenido.
 */
export const SERIES_ASIDE_CLASS = 'flex min-w-0 flex-col gap-8 lg:gap-6 lg:self-start';

/** Ficha de una serie: desde `lg`, tarjeta en la columna lateral junto a los episodios. */
export const SERIES_FACTS_CLASS = 'lg:rounded-xl lg:border lg:border-line lg:bg-surface/60 lg:p-6';

/**
 * Valoraciones de una serie, bajo su ficha: en móvil y tableta, separadas de
 * ella con una línea; desde `lg`, una tarjeta como la de la ficha.
 */
export const SERIES_RATING_CLASS = `border-t border-line pt-6 ${SERIES_FACTS_CLASS}`;

/** Lista de la ficha de una serie: dos columnas en móvil y en la columna lateral; tres en tableta. */
export const SERIES_FACTS_LIST_CLASS = 'grid grid-cols-2 gap-x-6 gap-y-5 sm:grid-cols-3 lg:grid-cols-2';
