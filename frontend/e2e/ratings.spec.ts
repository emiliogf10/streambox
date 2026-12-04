/**
 * E2E de las valoraciones de 1 a 5 estrellas (sección «Valoraciones» de la
 * página de cada película y de cada serie, `TitleRatingSection`).
 *
 * Cubren, con el backend real:
 *  - poner, cambiar y quitar la nota en una película y en una serie, con los
 *    textos exactos de cada estado (sin valoraciones, elegida sin guardar,
 *    guardada, quitada) y que la nota sobrevive a recargar (la guarda el servidor);
 *  - que la nota media refleja los votos de DOS usuarios distintos (cada uno en
 *    su navegador) y que ninguno ve la nota del otro, solo el agregado;
 *  - el teclado: las flechas recorren las estrellas SIN enviar nada, Tab sale
 *    del grupo al botón y «Guardar valoración» manda una sola petición, con la
 *    última estrella elegida; el anillo de foco se ve en la estrella;
 *  - el foco tras «Quitar mi valoración» (debe quedar en la línea de estado, no
 *    en `<body>`);
 *  - el cambio de sesión sin recargar la página: el usuario nuevo no ve la nota
 *    del anterior (la caché de TanStack se vacía al cambiar de sesión);
 *  - a 375 px, la sección no desborda y cada estrella mide al menos 44 × 44 px.
 *
 * No modifica el catálogo (solo añade y quita notas de usuarios propios de
 * cada test), así que va en el proyecto principal. Cada test usa un título
 * distinto, para que la media que comprueba no dependa de otro test que corra
 * en paralelo, y quita sus notas al terminar (también si falla a mitad).
 */
import type { APIRequestContext, Browser, Locator, Page } from '@playwright/test';
import { SESSION_COOKIE, createUserWithToken, findMovieId, findSeriesIdAsAdmin, loginAdmin } from './support/api';
import { VISIBLE_SERIES } from './support/catalog';
import { BACKEND_URL } from './support/config';
import { expect, movieCard, test, waitForLoginPage } from './support/fixtures';

type Kind = 'movies' | 'series';

/** Títulos de cada test: uno distinto por test, para que las medias no se mezclen. */
const MOVIE_TWO_USERS = 'Puerto Seco';
const MOVIE_KEYBOARD = 'Rutas de Hierro';
const MOVIE_FOCUS = 'Cielo de Ceniza';
const MOVIE_SESSION = 'La Casa del Lago';
const MOVIE_MOBILE = 'Eco de Medianoche';
const SHOW = VISIBLE_SERIES.find((series) => series.title === 'Estación Polar');
if (!SHOW) throw new Error('El catálogo de ejemplo debe incluir la serie visible «Estación Polar»');

/** Textos de la interfaz (los de `lib/ratings.ts`, copiados a mano: el E2E prueba lo que se ve). */
const NO_RATINGS = 'Aún no tiene valoraciones.';
const NO_OWN_RATING = 'Aún no le has puesto nota: elige de 1 a 5 estrellas.';
const REMOVED = 'Has quitado tu valoración. Ya no cuenta en la nota media.';
const saved = (n: number) => `Valoración guardada: ${n} de 5. Ya cuenta en la nota media.`;
const ownRating = (n: number) => `Tu nota: ${n} de 5.`;
const starName = (n: number) => (n === 1 ? '1 estrella' : `${n} estrellas`);

// ----------------------------------------------------------------------------
// Utilidades
// ----------------------------------------------------------------------------

/** Cabeceras de la API con la sesión de un usuario (cookie + cabecera CSRF). */
function authHeaders(token: string): Record<string, string> {
  return { Cookie: `${SESSION_COOKIE}=${token}`, 'X-Requested-With': 'StreamBox' };
}

/** Quita (por API) la nota de un usuario a un título: limpieza al terminar cada test. */
async function removeRatingApi(request: APIRequestContext, token: string, kind: Kind, id: number) {
  await request.delete(`${BACKEND_URL}/api/users/me/ratings/${kind}/${id}`, { headers: authHeaders(token) });
}

/** Valoraciones de un título vistas por un usuario (API). */
async function ratingApi(request: APIRequestContext, token: string, kind: Kind, id: number) {
  const response = await request.get(`${BACKEND_URL}/api/${kind}/${id}/rating`, { headers: authHeaders(token) });
  expect(response.ok()).toBe(true);
  return (await response.json()) as { average: number | null; count: number; userRating: number | null };
}

/** Sección «Valoraciones» de la página del título. */
function ratingSection(page: Page): Locator {
  return page.getByRole('region', { name: 'Valoraciones' });
}

/** Línea de la nota media: «4,0 de 5 · 1 valoración (la tuya)». */
function averageLine(section: Locator): Locator {
  return section.locator('p').filter({ hasText: /de 5 ·/ });
}

/** Grupo de radios «Tu valoración». */
function starsGroup(section: Locator): Locator {
  return section.getByRole('group', { name: 'Tu valoración' });
}

/** Radio de una estrella. */
function star(section: Locator, n: number): Locator {
  return starsGroup(section).getByRole('radio', { name: starName(n), exact: true });
}

/**
 * Pulsa una estrella como una persona: en la etiqueta que la envuelve (el radio
 * está oculto a la vista con `sr-only`; lo que se ve y se pulsa es la estrella).
 */
async function clickStar(section: Locator, n: number) {
  await starLabel(section, n).click();
}

/**
 * Etiqueta (la estrella visible) que envuelve el radio de la nota `n`. El
 * localizador de `has` se busca DENTRO de cada etiqueta, así que empieza en
 * `page()` (relativo), no en la sección.
 */
function starLabel(section: Locator, n: number): Locator {
  return starsGroup(section)
    .locator('label')
    .filter({ has: section.page().getByRole('radio', { name: starName(n), exact: true }) });
}

function saveButton(section: Locator): Locator {
  return section.getByRole('button', { name: /^(Guardar valoración|Guardando\.\.\.)$/ });
}

function removeButton(section: Locator): Locator {
  return section.getByRole('button', { name: /^(Quitar mi valoración|Quitando\.\.\.)$/ });
}

/** Abre la página de un título y espera a que su sección de valoraciones esté cargada (el grupo de estrellas). */
async function openTitle(page: Page, kind: Kind, id: number, title: string) {
  await page.goto(kind === 'movies' ? `/peliculas/${id}` : `/series/${id}`);
  await expect(page.getByRole('heading', { level: 1, name: title })).toBeVisible();
  await expect(starsGroup(ratingSection(page))).toBeVisible();
}

/** Ninguna estrella marcada. */
async function expectNoStarChecked(section: Locator) {
  for (let n = 1; n <= 5; n++) await expect(star(section, n)).not.toBeChecked();
}

/** Abre otro navegador (contexto aislado, sus propias cookies) con la sesión de otro usuario. */
async function otherBrowser(browser: Browser, token: string): Promise<Page> {
  const context = await browser.newContext({ locale: 'es-ES' });
  await context.addCookies([
    { name: SESSION_COOKIE, value: token, domain: 'localhost', path: '/api', httpOnly: true, sameSite: 'Strict' },
  ]);
  return context.newPage();
}

/** Anota los `PUT`/`DELETE` de la nota propia que hace la página. */
function recordRatingWrites(page: Page) {
  const writes: { method: string; body: string | null }[] = [];
  page.on('request', (request) => {
    if (request.url().includes('/api/users/me/ratings/') && request.method() !== 'GET') {
      writes.push({ method: request.method(), body: request.postData() });
    }
  });
  return writes;
}

// ----------------------------------------------------------------------------
// Tests
// ----------------------------------------------------------------------------

test.describe('Valoraciones de 1 a 5 estrellas', () => {
  test('película: poner, cambiar y quitar la nota; la media refleja los votos de dos usuarios y ninguno ve la nota del otro', async ({
    page,
    browser,
    request,
    user,
    signIn,
  }) => {
    test.slow(); // dos navegadores y varias recargas
    const other = await createUserWithToken(request);
    const id = await findMovieId(request, user.token, MOVIE_TWO_USERS);
    expect((await ratingApi(request, user.token, 'movies', id)).count, 'nadie debe haberla valorado aún').toBe(0);
    let otherPage: Page | undefined;
    try {
      await signIn(user);
      await openTitle(page, 'movies', id, MOVIE_TWO_USERS);
      const section = ratingSection(page);

      // Sin valoraciones: lo dice, invita a ser la primera persona y no hay nada que guardar ni quitar.
      await expect(section.getByText(NO_RATINGS)).toBeVisible();
      await expect(section.getByText('Sé la primera persona en puntuar esta película.')).toBeVisible();
      await expect(section.getByText(NO_OWN_RATING)).toBeVisible();
      await expectNoStarChecked(section);
      await expect(saveButton(section)).toHaveAttribute('aria-disabled', 'true');
      await expect(removeButton(section)).toHaveCount(0);

      // Poner: elegir no guarda; «Guardar valoración» sí.
      await clickStar(section, 4);
      await expect(star(section, 4)).toBeChecked();
      await expect(
        section.getByText('Has elegido 4 de 5. Pulsa «Guardar valoración» para que cuente en la media.'),
      ).toBeVisible();
      await saveButton(section).click();
      await expect(page.getByText(saved(4))).toBeVisible();
      await expect(averageLine(section)).toHaveText('4,0 de 5 · 1 valoración (la tuya)');
      await expect(section.getByText(ownRating(4))).toBeVisible();
      await expect(removeButton(section)).toBeVisible();

      // La guarda el servidor: sigue tras recargar.
      await openTitle(page, 'movies', id, MOVIE_TWO_USERS);
      await expect(star(section, 4)).toBeChecked();
      await expect(averageLine(section)).toHaveText('4,0 de 5 · 1 valoración (la tuya)');

      // Cambiar: dice cuál está guardada hasta pulsar «Guardar valoración».
      await clickStar(section, 2);
      await expect(
        section.getByText('Has elegido 2 de 5 (tu nota guardada es 4). Pulsa «Guardar valoración» para cambiarla.'),
      ).toBeVisible();
      await expect(averageLine(section)).toHaveText('4,0 de 5 · 1 valoración (la tuya)');
      await saveButton(section).click();
      await expect(page.getByText(saved(2))).toBeVisible();
      await expect(averageLine(section)).toHaveText('2,0 de 5 · 1 valoración (la tuya)');
      await expect(section.getByText(ownRating(2))).toBeVisible();

      // Otro usuario, en su navegador: ve la media de 1 valoración (sin «la tuya») y no ve la nota ajena.
      otherPage = await otherBrowser(browser, other.token);
      await openTitle(otherPage, 'movies', id, MOVIE_TWO_USERS);
      const otherSection = ratingSection(otherPage);
      await expect(averageLine(otherSection)).toHaveText('2,0 de 5 · 1 valoración');
      await expect(otherSection.getByText(NO_OWN_RATING)).toBeVisible();
      await expectNoStarChecked(otherSection);

      // Vota 5: 2 y 5 → 3,5 con 2 valoraciones.
      await clickStar(otherSection, 5);
      await saveButton(otherSection).click();
      await expect(otherPage.getByText(saved(5))).toBeVisible();
      await expect(averageLine(otherSection)).toHaveText('3,5 de 5 · 2 valoraciones');
      await expect(otherSection.getByText(ownRating(5))).toBeVisible();

      // El primero, al volver, ve la media nueva y sigue viendo SU nota (2), no la del otro.
      await openTitle(page, 'movies', id, MOVIE_TWO_USERS);
      await expect(averageLine(section)).toHaveText('3,5 de 5 · 2 valoraciones');
      await expect(star(section, 2)).toBeChecked();
      await expect(section.getByText(ownRating(2))).toBeVisible();

      // Quitar: aviso, sin estrellas, sin «Quitar» y la media solo con la nota del otro.
      await removeButton(section).click();
      await expect(page.getByText(REMOVED)).toBeVisible();
      await expect(averageLine(section)).toHaveText('5,0 de 5 · 1 valoración');
      await expectNoStarChecked(section);
      await expect(section.getByText(NO_OWN_RATING)).toBeVisible();
      await expect(removeButton(section)).toHaveCount(0);

      // El otro, al recargar, ve «1 valoración (la tuya)»: ahora la única es la suya.
      await openTitle(otherPage, 'movies', id, MOVIE_TWO_USERS);
      await expect(averageLine(otherSection)).toHaveText('5,0 de 5 · 1 valoración (la tuya)');
    } finally {
      await otherPage?.context().close();
      await removeRatingApi(request, user.token, 'movies', id);
      await removeRatingApi(request, other.token, 'movies', id);
    }
  });

  test('serie: poner, cambiar y quitar la nota, con dos usuarios y los textos de «esta serie»', async ({
    page,
    browser,
    request,
    user,
    signIn,
  }) => {
    test.slow();
    const adminToken = await loginAdmin(request);
    const id = await findSeriesIdAsAdmin(request, adminToken, SHOW.title);
    const other = await createUserWithToken(request);
    expect((await ratingApi(request, user.token, 'series', id)).count, 'nadie debe haberla valorado aún').toBe(0);
    let otherPage: Page | undefined;
    try {
      await signIn(user);
      await openTitle(page, 'series', id, SHOW.title);
      const section = ratingSection(page);
      await expect(section.getByText(NO_RATINGS)).toBeVisible();
      await expect(section.getByText('Sé la primera persona en puntuar esta serie.')).toBeVisible();

      // Poner 3.
      await clickStar(section, 3);
      await saveButton(section).click();
      await expect(page.getByText(saved(3))).toBeVisible();
      await expect(averageLine(section)).toHaveText('3,0 de 5 · 1 valoración (la tuya)');

      // Cambiar a 1.
      await clickStar(section, 1);
      await expect(
        section.getByText('Has elegido 1 de 5 (tu nota guardada es 3). Pulsa «Guardar valoración» para cambiarla.'),
      ).toBeVisible();
      await saveButton(section).click();
      await expect(page.getByText(saved(1))).toBeVisible();
      await expect(averageLine(section)).toHaveText('1,0 de 5 · 1 valoración (la tuya)');

      // Otro usuario vota 4: 1 y 4 → 2,5.
      otherPage = await otherBrowser(browser, other.token);
      await openTitle(otherPage, 'series', id, SHOW.title);
      const otherSection = ratingSection(otherPage);
      await expect(averageLine(otherSection)).toHaveText('1,0 de 5 · 1 valoración');
      await clickStar(otherSection, 4);
      await saveButton(otherSection).click();
      await expect(otherPage.getByText(saved(4))).toBeVisible();
      await expect(averageLine(otherSection)).toHaveText('2,5 de 5 · 2 valoraciones');

      // El primero recarga: la media de los dos y su propia nota.
      await openTitle(page, 'series', id, SHOW.title);
      await expect(averageLine(section)).toHaveText('2,5 de 5 · 2 valoraciones');
      await expect(star(section, 1)).toBeChecked();

      // Quitar.
      await removeButton(section).click();
      await expect(page.getByText(REMOVED)).toBeVisible();
      await expect(averageLine(section)).toHaveText('4,0 de 5 · 1 valoración');
      await expectNoStarChecked(section);
      await expect(removeButton(section)).toHaveCount(0);
    } finally {
      await otherPage?.context().close();
      await removeRatingApi(request, user.token, 'series', id);
      await removeRatingApi(request, other.token, 'series', id);
    }
  });

  test('con el teclado: las flechas recorren las estrellas sin enviar nada y «Guardar valoración» manda solo la última', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    const id = await findMovieId(request, user.token, MOVIE_KEYBOARD);
    try {
      await signIn(user);
      await openTitle(page, 'movies', id, MOVIE_KEYBOARD);
      const section = ratingSection(page);
      const writes = recordRatingWrites(page);

      // Foco en la primera estrella (sin ratón: así el navegador aplica :focus-visible) y se marca con Espacio.
      await star(section, 1).focus();
      await page.keyboard.press('Space');
      await expect(star(section, 1)).toBeChecked();
      await page.keyboard.press('ArrowRight');
      await page.keyboard.press('ArrowRight');
      await page.keyboard.press('ArrowRight');
      await page.keyboard.press('ArrowLeft');
      await expect(star(section, 3)).toBeChecked();
      await expect(star(section, 3)).toBeFocused();
      // El anillo de foco se ve en la estrella (en su etiqueta: el radio está oculto).
      const focusedLabel = starLabel(section, 3);
      await expect(focusedLabel).not.toHaveCSS('outline-style', 'none');
      // Recorrer el grupo no manda nada.
      expect(writes).toEqual([]);
      await expect(
        section.getByText('Has elegido 3 de 5. Pulsa «Guardar valoración» para que cuente en la media.'),
      ).toBeVisible();

      // Un solo tope de tabulador: Tab sale de las estrellas al botón de guardar.
      await page.keyboard.press('Tab');
      await expect(saveButton(section)).toBeFocused();
      await page.keyboard.press('Enter');
      await expect(page.getByText(saved(3))).toBeVisible();
      await expect(averageLine(section)).toHaveText('3,0 de 5 · 1 valoración (la tuya)');
      expect(writes).toEqual([{ method: 'PUT', body: '{"rating":3}' }]);
      // El botón conserva el foco (inactivo con aria-disabled, nunca `disabled`).
      await expect(saveButton(section)).toBeFocused();
      await expect(saveButton(section)).toHaveAttribute('aria-disabled', 'true');

      // Shift+Tab vuelve al grupo, a la estrella marcada.
      await page.keyboard.press('Shift+Tab');
      await expect(star(section, 3)).toBeFocused();
    } finally {
      await removeRatingApi(request, user.token, 'movies', id);
    }
  });

  test('con el teclado, tras «Quitar mi valoración» el foco queda en la línea de estado y no en <body>', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    const id = await findMovieId(request, user.token, MOVIE_FOCUS);
    try {
      await signIn(user);
      await openTitle(page, 'movies', id, MOVIE_FOCUS);
      const section = ratingSection(page);
      await clickStar(section, 4);
      await saveButton(section).click();
      await expect(page.getByText(saved(4))).toBeVisible();

      await removeButton(section).focus();
      await page.keyboard.press('Enter');
      await expect(page.getByText(REMOVED)).toBeVisible();
      await expect(removeButton(section)).toHaveCount(0);

      // El botón ha desaparecido: el foco no puede quedarse en <body> (WCAG 2.4.3). Debe ir a la línea de estado.
      await expect
        .poll(() => page.evaluate(() => document.activeElement?.tagName), { message: 'elemento con el foco' })
        .not.toBe('BODY');
      await expect(section.getByText(NO_OWN_RATING)).toBeFocused();
    } finally {
      await removeRatingApi(request, user.token, 'movies', id);
    }
  });

  test('al cambiar de sesión sin recargar la página, el usuario nuevo no ve la nota del anterior', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    test.slow();
    const other = await createUserWithToken(request);
    const id = await findMovieId(request, user.token, MOVIE_SESSION);
    try {
      await signIn(user);
      await page.goto('/');
      await movieCard(page.getByRole('region', { name: 'Novedades' }), MOVIE_SESSION).click();
      await expect(page.getByRole('heading', { level: 1, name: MOVIE_SESSION })).toBeVisible();
      const section = ratingSection(page);
      await clickStar(section, 5);
      await saveButton(section).click();
      await expect(page.getByText(saved(5))).toBeVisible();

      // Cierra sesión y entra el otro con el formulario, todo dentro de la misma app (sin recargar).
      await page.getByRole('button', { name: 'Menú de usuario' }).click();
      await page.getByRole('button', { name: 'Cerrar sesión' }).click();
      await waitForLoginPage(page);
      await page.getByLabel('Correo electrónico').fill(other.email);
      await page.getByLabel('Contraseña').fill(other.password);
      await page.getByRole('button', { name: 'Iniciar sesión' }).click();
      await expect(page.getByRole('heading', { level: 1, name: 'Películas y series' })).toBeAttached();

      await movieCard(page.getByRole('region', { name: 'Novedades' }), MOVIE_SESSION).click();
      await expect(page.getByRole('heading', { level: 1, name: MOVIE_SESSION })).toBeVisible();
      await expect(starsGroup(section)).toBeVisible();
      await expect(averageLine(section)).toHaveText('5,0 de 5 · 1 valoración');
      await expectNoStarChecked(section);
      await expect(section.getByText(NO_OWN_RATING)).toBeVisible();
      await expect(removeButton(section)).toHaveCount(0);
    } finally {
      await removeRatingApi(request, user.token, 'movies', id);
      await removeRatingApi(request, other.token, 'movies', id);
    }
  });

  test('a 375 px, la sección no desborda y cada estrella mide al menos 44 × 44 px', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    const id = await findMovieId(request, user.token, MOVIE_MOBILE);
    await page.setViewportSize({ width: 375, height: 812 });
    await signIn(user);
    await openTitle(page, 'movies', id, MOVIE_MOBILE);
    const section = ratingSection(page);
    await section.scrollIntoViewIfNeeded();

    for (let n = 1; n <= 5; n++) {
      const box = await starLabel(section, n).boundingBox();
      expect(box?.width ?? 0, starName(n)).toBeGreaterThanOrEqual(44);
      expect(box?.height ?? 0, starName(n)).toBeGreaterThanOrEqual(44);
    }
    const sectionBox = await section.boundingBox();
    expect((sectionBox?.x ?? 0) + (sectionBox?.width ?? 0)).toBeLessThanOrEqual(375);
    expect(await page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(375);
  });
});
