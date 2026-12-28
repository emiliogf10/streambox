/**
 * E2E del límite de escrituras personales visto desde la interfaz (revisión de
 * QA de la tarea 2): cuando el servidor responde 429 `RATE_LIMIT_EXCEEDED` con
 * `Retry-After` a un «Me gusta», a «Mi lista» o a una valoración, la página
 *  - dice QUÉ no se ha hecho y cuánto esperar (`actionErrorMessage`), en la
 *    región de alertas y sin repetir «Inténtalo de nuevo»;
 *  - deshace el cambio optimista (el corazón y «Mi lista» vuelven a su estado);
 *  - no presenta como guardada una nota que no se ha guardado;
 *  - y deja el foco en el botón que se pulsó (no cae a `<body>`).
 *
 * El 429 se simula interceptando SOLO la escritura (`page.route`): el límite
 * real de la suite está a 100000 (`playwright.config.ts`) para que ningún otro
 * test lo roce, y bajarlo aquí obligaría a otro backend. El contrato del 429
 * (cuerpo y cabecera) lo prueban los tests del backend; aquí se prueba que la
 * interfaz lo trata bien. Después se quita la interceptación y se recarga: el
 * servidor sigue sin el cambio (no se escribió nada).
 *
 * Cada test registra su propio usuario y no guarda nada en el catálogo, así
 * que va en el proyecto principal.
 */
import type { Page, Route } from '@playwright/test';
import { findMovieId } from './support/api';
import { escapeRegExp, expect, test } from './support/fixtures';

/** Película de las pruebas (no se le guarda nada: las escrituras se interceptan). */
const FILM = 'Prometheus';

/** Segundos de `Retry-After` simulados, y cómo los escribe la interfaz (`formatWaitTime`). */
const RETRY_AFTER = 42;
const WAIT = '42 s';

/** Consejo del 429 del límite (copiado a mano de `rateLimitAdvice`: el E2E prueba lo que se ve). */
const ADVICE = `Has hecho demasiados cambios en poco tiempo: espera ${WAIT} y vuelve a intentarlo.`;

/** Responde como el `UserWriteRateLimitingFilter` del backend. */
async function fulfillRateLimited(route: Route) {
  await fulfillRateLimitedWith(route, RETRY_AFTER);
}

/** Como {@link fulfillRateLimited}, con la espera (`Retry-After`, en segundos) que se le pida. */
async function fulfillRateLimitedWith(route: Route, retryAfter: number) {
  await route.fulfill({
    status: 429,
    headers: { 'Retry-After': String(retryAfter), 'Content-Type': 'application/json' },
    body: JSON.stringify({
      status: 429,
      code: 'RATE_LIMIT_EXCEEDED',
      message: 'Demasiadas peticiones. Inténtalo de nuevo más tarde.',
      path: new URL(route.request().url()).pathname,
    }),
  });
}

/**
 * Intercepta con un 429 las escrituras (no las lecturas) de una ruta personal y
 * cuenta cuántas se han cortado.
 */
async function rateLimitWrites(page: Page, pattern: string): Promise<{ count: () => number }> {
  let count = 0;
  await page.route(pattern, async (route) => {
    if (route.request().method() === 'GET') return route.fallback();
    count++;
    return fulfillRateLimited(route);
  });
  return { count: () => count };
}

async function openFilm(page: Page, id: number) {
  await page.goto(`/peliculas/${id}`);
  await expect(page.getByRole('heading', { level: 1, name: FILM })).toBeVisible();
}

test.describe('Límite de escrituras personales (429)', () => {
  test('«Me gusta»: el aviso dice qué no se guardó y cuánto esperar, el corazón vuelve atrás y el foco se queda en el botón', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    const id = await findMovieId(request, user.token, FILM);
    await signIn(user);
    const writes = await rateLimitWrites(page, '**/api/users/me/likes/**');
    await openFilm(page, id);

    const header = page.getByRole('region', { name: FILM });
    const likeOff = header.getByRole('button', { name: new RegExp(`^Me gusta\\s*—\\s*${escapeRegExp(FILM)}$`) });
    await likeOff.click();

    const alert = page.getByRole('alert').filter({ hasText: ADVICE });
    await expect(alert).toContainText(`No se pudo guardar el «Me gusta» de la película. ${ADVICE}`);
    // Ni el «Demasiados intentos» genérico ni un «Inténtalo de nuevo» repetido.
    await expect(alert).not.toContainText('Demasiados');
    await expect(alert).not.toContainText('Inténtalo de nuevo');
    // Vuelta atrás del optimismo: sigue en «Me gusta» y sin pulsar.
    await expect(likeOff).toHaveAttribute('aria-pressed', 'false');
    await expect(likeOff).toBeFocused();
    expect(writes.count()).toBe(1);

    // El servidor no guardó nada.
    await page.unroute('**/api/users/me/likes/**');
    await page.reload();
    await expect(page.getByRole('heading', { level: 1, name: FILM })).toBeVisible();
    await expect(likeOff).toHaveAttribute('aria-pressed', 'false');
  });

  test('«Mi lista»: el aviso dice qué no se añadió, el botón vuelve a «Mi lista» y conserva el foco', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    const id = await findMovieId(request, user.token, FILM);
    await signIn(user);
    const writes = await rateLimitWrites(page, '**/api/users/me/favorites/**');
    await openFilm(page, id);

    const header = page.getByRole('region', { name: FILM });
    const add = header.getByRole('button', { name: /^Mi lista/ });
    await add.click();

    const alert = page.getByRole('alert').filter({ hasText: ADVICE });
    await expect(alert).toContainText(`No se pudo añadir la película a tu lista. ${ADVICE}`);
    await expect(header.getByRole('button', { name: /^En mi lista/ })).toHaveCount(0);
    await expect(add).toBeVisible();
    await expect(add).toBeFocused();
    expect(writes.count()).toBe(1);

    await page.unroute('**/api/users/me/favorites/**');
    await page.reload();
    await expect(page.getByRole('heading', { level: 1, name: FILM })).toBeVisible();
    await expect(header.getByRole('button', { name: /^Mi lista/ })).toBeVisible();
  });

  /*
   * Incidencia MEDIA de la revisión anterior: pulsar el corazón varias veces durante la espera dejaba un aviso por
   * pulsación («espera 44 s», «43 s»...), fijos (los errores no se cierran solos), y el más antiguo ya mentía. Ahora
   * los 429 de escrituras comparten una clave y el aviso se sustituye en el sitio.
   */
  test('«Me gusta» varias veces con 429: queda UN solo aviso, con la última espera, y el foco sigue en el corazón', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    const id = await findMovieId(request, user.token, FILM);
    await signIn(user);
    // Cada 429 trae una espera menor, como el servidor según pasa el tiempo.
    let retryAfter = 45;
    let count = 0;
    await page.route('**/api/users/me/likes/**', async (route) => {
      if (route.request().method() === 'GET') return route.fallback();
      count++;
      return fulfillRateLimitedWith(route, retryAfter--);
    });
    await openFilm(page, id);

    const header = page.getByRole('region', { name: FILM });
    const like = header.getByRole('button', { name: new RegExp(`^Me gusta\\s*—\\s*${escapeRegExp(FILM)}$`) });
    const toasts = page.getByRole('region', { name: 'Avisos' });
    for (let i = 0; i < 4; i++) {
      await like.click();
      const wait = `${45 - i} s`;
      await expect(toasts.getByRole('alert')).toContainText(
        `No se pudo guardar el «Me gusta» de la película. Has hecho demasiados cambios en poco tiempo: espera ${wait} y vuelve a intentarlo.`,
      );
      await expect(like).toHaveAttribute('aria-pressed', 'false');
    }
    expect(count).toBe(4);

    await expect(toasts.getByRole('button', { name: 'Cerrar aviso' })).toHaveCount(1);
    await expect(toasts.getByRole('alert')).not.toContainText(/45 s|44 s|43 s/);
    await expect(like).toBeFocused();
  });

  test('con el foco en «Cerrar aviso», otro 429 sustituye el texto sin mover el foco', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    const id = await findMovieId(request, user.token, FILM);
    await signIn(user);
    // El segundo 429 se retiene hasta que el foco esté en el aviso: así llega «por detrás», como en la vida real
    // (una respuesta lenta, otra pestaña...), y no porque el usuario haya pulsado otra cosa.
    let release: () => void = () => {};
    const held = new Promise<void>((resolve) => {
      release = resolve;
    });
    let count = 0;
    await page.route('**/api/users/me/likes/**', async (route) => {
      if (route.request().method() === 'GET') return route.fallback();
      count++;
      if (count === 2) await held;
      return fulfillRateLimitedWith(route, count === 1 ? 42 : 30);
    });
    await openFilm(page, id);

    const header = page.getByRole('region', { name: FILM });
    const like = header.getByRole('button', { name: new RegExp(`^Me gusta\\s*—\\s*${escapeRegExp(FILM)}$`) });
    const toasts = page.getByRole('region', { name: 'Avisos' });
    await like.click();
    await expect(toasts.getByRole('alert')).toContainText('espera 42 s');

    await like.click();
    await expect.poll(() => count).toBe(2);
    const close = toasts.getByRole('button', { name: 'Cerrar aviso' });
    await close.focus();
    await expect(close).toBeFocused();
    release();

    await expect(toasts.getByRole('alert')).toContainText(
      'No se pudo guardar el «Me gusta» de la película. Has hecho demasiados cambios en poco tiempo: espera 30 s y vuelve a intentarlo.',
    );
    await expect(toasts.getByRole('alert')).not.toContainText('42 s');
    await expect(close).toHaveCount(1);
    await expect(close).toBeFocused();
    // Y sigue funcionando con el teclado: Intro lo cierra y el foco no cae a <body>.
    await page.keyboard.press('Enter');
    await expect(close).toHaveCount(0);
    expect(await page.evaluate(() => document.activeElement !== document.body)).toBe(true);
  });

  test('valoración: tras el 429 la nota elegida sigue «por guardar» (no se presenta como guardada) y se puede volver a enviar', async ({
    page,
    request,
    user,
    signIn,
  }) => {
    const id = await findMovieId(request, user.token, FILM);
    await signIn(user);
    const writes = await rateLimitWrites(page, '**/api/users/me/ratings/**');
    await openFilm(page, id);

    const section = page.getByRole('region', { name: 'Valoraciones' });
    const group = section.getByRole('group', { name: 'Tu valoración' });
    await expect(group).toBeVisible();
    await group.locator('label').filter({ has: page.getByRole('radio', { name: '4 estrellas', exact: true }) }).click();
    const save = section.getByRole('button', { name: /^(Guardar valoración|Guardando\.\.\.)$/ });
    await save.click();

    const alert = page.getByRole('alert').filter({ hasText: ADVICE });
    await expect(alert).toContainText(`No se pudo guardar tu valoración. ${ADVICE}`);
    // Sigue siendo una elección pendiente, no «Tu nota: 4 de 5» ni «Valoración guardada».
    await expect(
      section.getByText('Has elegido 4 de 5. Pulsa «Guardar valoración» para que cuente en la media.'),
    ).toBeVisible();
    await expect(section.getByText('Tu nota: 4 de 5.')).toHaveCount(0);
    await expect(page.getByText('Valoración guardada: 4 de 5. Ya cuenta en la nota media.')).toHaveCount(0);
    // El botón no se ha desactivado de verdad (no suelta el foco) y se puede volver a pulsar.
    await expect(save).toBeFocused();
    await expect(save).not.toHaveAttribute('aria-disabled', 'true');
    await save.click();
    await expect.poll(() => writes.count()).toBe(2);

    // El servidor sigue sin nota.
    await page.unroute('**/api/users/me/ratings/**');
    await page.reload();
    await expect(page.getByRole('heading', { level: 1, name: FILM })).toBeVisible();
    await expect(
      page.getByRole('region', { name: 'Valoraciones' }).getByText('Aún no le has puesto nota: elige de 1 a 5 estrellas.'),
    ).toBeVisible();
  });
});
