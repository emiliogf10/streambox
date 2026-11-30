/**
 * Tests del CAPTCHA (Cloudflare Turnstile) en `RegisterPage`.
 *
 * El registro, con el CAPTCHA activado, exige SIEMPRE un token de un solo uso.
 * Protegen que: sin CAPTCHA la pantalla quede como siempre (sin widget ni script
 * de Cloudflare); con él, «Crear cuenta» se pueda pulsar siempre, valide los
 * campos y, si solo falta el token, no envíe nada y lleve el foco a la
 * «Verificación de seguridad», que dice qué falta; el token viaje en `captchaToken` y el widget se reinicie
 * tras CADA envío que lo llevaba; cada error del CAPTCHA tenga su aviso (y el
 * 503 con `code` no se confunda con «no se pudo conectar»); y que ningún fallo
 * (script bloqueado, widget con error o que tarda demasiado, token caducado,
 * configuración que no llega) deje el formulario sin salida.
 *
 * `fetch` y `window.turnstile` están simulados (`src/test/fakeTurnstile.ts`).
 */
import { screen, within } from '@testing-library/react';
import { CAPTCHA_SLOW_AFTER_MS } from '../components/TurnstileWidget';
import { installManualTimers, passTime } from '../test/fakeTimers';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { apiCalls, CAPTCHA_CONFIG, errorResponse, jsonResponse, renderWithProviders, routeFetch } from '../test/helpers';
import { expectButtonAvailable } from '../test/buttonState';
import { expectFocusedFormAlert } from '../test/formAlert';
import {
  createFakeTurnstile,
  failScriptLoad,
  finishScriptLoad,
  installFakeTurnstile,
  turnstileScripts,
  uninstallFakeTurnstile,
} from '../test/fakeTurnstile';
import type { FakeTurnstile } from '../test/fakeTurnstile';
import { RegisterPage } from './RegisterPage';

const fetchMock = vi.fn<typeof fetch>();

const SITE_KEY = '1x00000000000000000000AA';
const CAPTCHA_ON = () => jsonResponse({ enabled: true, siteKey: SITE_KEY });
const accepted = () => jsonResponse({ message: 'Si los datos son correctos, recibirás un correo.' }, 202);

const WAITING_TEXT =
  'Para crear la cuenta, completa la verificación. Suele hacerse sola en unos segundos; si aparece una casilla, márcala.';
const LOAD_ERROR_TEXT =
  'No se ha podido cargar la verificación de seguridad. Comprueba tu conexión; si usas un bloqueador de contenido, permite challenges.cloudflare.com en esta página. Después, pulsa «Reintentar la verificación».';
const SLOW_TEXT =
  'La verificación está tardando más de lo normal. Si ves una casilla, márcala. Si no aparece nada, pulsa ' +
  '«Reintentar la verificación» (antes, si usas un bloqueador de contenido, permite challenges.cloudflare.com en esta página).';

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  uninstallFakeTurnstile();
});

const submit = () => screen.getByRole('button', { name: 'Crear cuenta' });
const captchaGroup = () => screen.getByRole('group', { name: 'Verificación de seguridad' });

/** Escribe unos datos válidos (los envíos de estos tests no deben pararse en la validación del cliente). */
async function fillForm(user: ReturnType<typeof userEvent.setup>) {
  await user.type(screen.getByLabelText('Nombre de usuario'), 'ana');
  await user.type(screen.getByLabelText('Correo electrónico'), 'ana@example.com');
  await user.type(screen.getByLabelText('Contraseña'), 'Faro-nube-2026');
}

/** Peticiones de registro enviadas, con su cuerpo ya interpretado. */
function registerBodies(): Record<string, unknown>[] {
  return apiCalls(fetchMock)
    .filter(([url, init]) => url === '/api/users' && init?.method === 'POST')
    .map(([, init]) => JSON.parse(String(init?.body)) as Record<string, unknown>);
}

/**
 * Con los campos bien y sin token, pulsar «Crear cuenta» no envía nada: el foco
 * va a la «Verificación de seguridad», que se anuncia con su estado (`expected`).
 * El botón sigue disponible (no se bloquea para impedir el envío) y sin
 * descripción (la explicación llega al pulsarlo, con el foco en el bloque).
 */
async function expectHeldForToken(user: ReturnType<typeof userEvent.setup>, expected: string) {
  const sentBefore = registerBodies().length;
  expectButtonAvailable(submit());
  expect(submit()).not.toHaveAccessibleDescription();
  await user.click(submit());
  expect(captchaGroup()).toHaveFocus();
  expect(captchaGroup()).toHaveAccessibleDescription(expected);
  expect(registerBodies()).toHaveLength(sentBefore);
}

/** Abre el registro con el CAPTCHA activado y espera a que el widget esté pintado. */
async function renderWithCaptcha(routes: Parameters<typeof routeFetch>[1] = {}): Promise<FakeTurnstile> {
  const turnstile = installFakeTurnstile();
  routeFetch(fetchMock, { [CAPTCHA_CONFIG]: CAPTCHA_ON, ...routes });
  renderWithProviders(<RegisterPage />, { route: '/registro' });
  await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(1));
  return turnstile;
}

describe('RegisterPage: sin CAPTCHA (enabled: false)', () => {
  it('no hay «Verificación de seguridad», no se descarga el script de Cloudflare y el envío no lleva captchaToken', async () => {
    // `routeFetch` responde por defecto `{ enabled: false, siteKey: null }`.
    routeFetch(fetchMock, { 'POST /api/users': accepted });
    const user = userEvent.setup();
    renderWithProviders(<RegisterPage />, { route: '/registro' });
    await vi.waitFor(() => expect(fetchMock.mock.calls.map(([url]) => url)).toContain('/api/auth/captcha'));

    expect(screen.queryByRole('group', { name: 'Verificación de seguridad' })).not.toBeInTheDocument();
    expectButtonAvailable(submit());
    await fillForm(user);
    await user.click(submit());

    await screen.findByRole('heading', { name: 'Revisa tu correo' });
    expect(registerBodies()).toEqual([{ username: 'ana', email: 'ana@example.com', password: 'Faro-nube-2026' }]);
    expect(turnstileScripts()).toHaveLength(0);
  });

  it('la configuración se pide sin cabecera anti-CSRF (es un GET público)', async () => {
    routeFetch(fetchMock, {});
    renderWithProviders(<RegisterPage />, { route: '/registro' });

    await vi.waitFor(() => expect(fetchMock.mock.calls.map(([url]) => url)).toContain('/api/auth/captcha'));
    const [, init] = fetchMock.mock.calls.find(([url]) => url === '/api/auth/captcha')!;
    expect(init?.method ?? 'GET').toBe('GET');
    expect(new Headers(init?.headers).has('X-Requested-With')).toBe(false);
  });
});

describe('RegisterPage: con CAPTCHA (enabled: true)', () => {
  it('descarga el script una sola vez y pinta el widget del registro en español, oscuro, flexible y sin campo oculto', async () => {
    const turnstile = createFakeTurnstile();
    routeFetch(fetchMock, { [CAPTCHA_CONFIG]: CAPTCHA_ON });
    renderWithProviders(<RegisterPage />, { route: '/registro' });

    await vi.waitFor(() => expect(turnstileScripts()).toHaveLength(1));
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent('Cargando la verificación de seguridad...');
    await finishScriptLoad(turnstile);

    expect(turnstile.api.render).toHaveBeenCalledTimes(1);
    const { container, options } = turnstile.current();
    expect(captchaGroup()).toContainElement(container);
    expect(options).toMatchObject({
      sitekey: SITE_KEY,
      action: 'register',
      language: 'es',
      theme: 'dark',
      size: 'flexible',
      'refresh-expired': 'auto',
      'response-field': false,
    });
    expect(turnstileScripts()).toHaveLength(1);
  });

  it('sin token, «Crear cuenta» se puede pulsar pero no envía: el foco va a la verificación, que dice qué falta', async () => {
    await renderWithCaptcha();
    const user = userEvent.setup();
    await fillForm(user);

    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(WAITING_TEXT);
    await expectHeldForToken(user, WAITING_TEXT);
    expect(registerBodies()).toEqual([]);
  });

  it('Intro en un campo sin token tampoco envía: el foco va a la verificación', async () => {
    await renderWithCaptcha();
    const user = userEvent.setup();
    await fillForm(user);

    await user.keyboard('{Enter}');

    expect(captchaGroup()).toHaveFocus();
    expect(registerBodies()).toEqual([]);
  });

  it('con token, envía captchaToken y después reinicia el widget (un solo uso)', async () => {
    const turnstile = await renderWithCaptcha({ 'POST /api/users': accepted });
    const user = userEvent.setup();
    await fillForm(user);

    await turnstile.solve('token-1');
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent('Verificación completada.');
    expectButtonAvailable(submit());
    expect(submit()).not.toHaveAccessibleDescription();
    await user.click(submit());

    await screen.findByRole('heading', { name: 'Revisa tu correo' });
    expect(registerBodies()).toEqual([
      { username: 'ana', email: 'ana@example.com', password: 'Faro-nube-2026', captchaToken: 'token-1' },
    ]);
    // El formulario ya no está: su widget se ha quitado.
    expect(turnstile.api.remove).toHaveBeenCalledWith('widget-1');
  });

  it('un error que no es del CAPTCHA (nombre ocupado) también gasta el token: se reinicia y hay que esperar otro', async () => {
    const turnstile = await renderWithCaptcha({
      'POST /api/users': () => errorResponse(409, 'USER_ALREADY_EXISTS', 'El nombre de usuario ya está en uso'),
    });
    const user = userEvent.setup();
    await fillForm(user);
    await turnstile.solve('token-1');
    await user.click(submit());

    expect(await screen.findByText('El nombre de usuario ya está en uso')).toBeInTheDocument();
    expect(turnstile.api.reset).toHaveBeenCalledWith('widget-1');
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(WAITING_TEXT);
    await user.clear(screen.getByLabelText('Nombre de usuario'));
    await user.type(screen.getByLabelText('Nombre de usuario'), 'ana2');
    // Sin el token nuevo no se envía nada (el gastado no se reutiliza).
    await expectHeldForToken(user, WAITING_TEXT);

    // Con el token nuevo se puede volver a enviar, y lleva ESE token.
    await turnstile.solve('token-2');
    await user.click(submit());
    await vi.waitFor(() => expect(registerBodies()).toHaveLength(2));
    expect(registerBodies()[1]).toMatchObject({ username: 'ana2', captchaToken: 'token-2' });
    expect(turnstile.api.reset).toHaveBeenCalledTimes(2);
  });

  it('los errores de validación del cliente no envían nada, así que no gastan el token', async () => {
    const turnstile = await renderWithCaptcha();
    const user = userEvent.setup();
    await turnstile.solve('token-1');

    await user.click(submit());

    expect(screen.getByLabelText('Nombre de usuario')).toHaveFocus();
    expect(registerBodies()).toEqual([]);
    expect(turnstile.api.reset).not.toHaveBeenCalled();
    expectButtonAvailable(submit());
  });

  it('400 CAPTCHA_INVALID: avisa (con el foco en el aviso) de que hay que repetir la verificación y reinicia el widget', async () => {
    const turnstile = await renderWithCaptcha({
      'POST /api/users': () => errorResponse(400, 'CAPTCHA_INVALID', 'texto del servidor que no se enseña'),
    });
    const user = userEvent.setup();
    await fillForm(user);
    await turnstile.solve('token-1');
    await user.click(submit());

    expectFocusedFormAlert(
      await screen.findByText(
        'La verificación de seguridad no es válida o ha caducado. Espera a que se complete de nuevo y vuelve a pulsar «Crear cuenta».',
      ),
    );
    expect(screen.queryByText('texto del servidor que no se enseña')).not.toBeInTheDocument();
    expect(turnstile.api.reset).toHaveBeenCalledWith('widget-1');
    await expectHeldForToken(user, WAITING_TEXT);
  });

  it('503 CAPTCHA_UNAVAILABLE (con code): «no hemos podido comprobar la verificación», no «no se pudo conectar», y se puede reintentar', async () => {
    const turnstile = await renderWithCaptcha({
      'POST /api/users': () => errorResponse(503, 'CAPTCHA_UNAVAILABLE', 'Cloudflare no responde'),
    });
    const user = userEvent.setup();
    await fillForm(user);
    await turnstile.solve('token-1');
    await user.click(submit());

    expectFocusedFormAlert(
      await screen.findByText(
        'No hemos podido comprobar la verificación de seguridad. Cuando vuelva a completarse, pulsa de nuevo «Crear cuenta»; si sigue fallando, espera unos minutos.',
      ),
    );
    expect(screen.queryByText(/No se pudo conectar/)).not.toBeInTheDocument();
    expect(turnstile.api.reset).toHaveBeenCalledWith('widget-1');
    // Lo que dice el aviso es verdad: con el token nuevo, «Crear cuenta» vuelve a enviar.
    await turnstile.solve('token-2');
    await user.click(submit());
    await vi.waitFor(() => expect(registerBodies()).toHaveLength(2));
    expect(registerBodies()[1]).toMatchObject({ captchaToken: 'token-2' });
  });

  it('el token que caduca sin usarse deja de valer: el botón vuelve a esperar y lo dice', async () => {
    const turnstile = await renderWithCaptcha({ 'POST /api/users': accepted });
    const user = userEvent.setup();
    await fillForm(user);
    await turnstile.solve('token-1');
    expectButtonAvailable(submit());

    await turnstile.expire();

    const expiredText = 'La verificación ha caducado y se está repitiendo sola. Espera unos segundos.';
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(expiredText);
    await expectHeldForToken(user, expiredText);

    // Turnstile la renueva solo (`refresh-expired: 'auto'`): se envía el token NUEVO, nunca el caducado.
    await turnstile.solve('token-2');
    await user.click(submit());
    await screen.findByRole('heading', { name: 'Revisa tu correo' });
    expect(registerBodies()[0]).toMatchObject({ captchaToken: 'token-2' });
  });

  it('si el script no carga (red o bloqueador), lo dice y «Reintentar la verificación» lo vuelve a descargar sin perder el foco', async () => {
    const turnstile = createFakeTurnstile();
    routeFetch(fetchMock, { [CAPTCHA_CONFIG]: CAPTCHA_ON });
    const user = userEvent.setup();
    renderWithProviders(<RegisterPage />, { route: '/registro' });
    await vi.waitFor(() => expect(turnstileScripts()).toHaveLength(1));

    await failScriptLoad();

    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(LOAD_ERROR_TEXT);
    await fillForm(user);
    await expectHeldForToken(user, LOAD_ERROR_TEXT);
    await user.click(screen.getByRole('button', { name: 'Reintentar la verificación' }));

    // El botón de reintento desaparece mientras carga: el foco va al grupo, no al <body>.
    expect(captchaGroup()).toHaveFocus();
    await vi.waitFor(() => expect(turnstileScripts()).toHaveLength(1));
    await finishScriptLoad(turnstile);
    expect(turnstile.api.render).toHaveBeenCalledTimes(1);
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(WAITING_TEXT);
  });

  it('si el widget avisa de un error, pliega su hueco, da la pista del bloqueador y «Reintentar la verificación» lo vuelve a pintar', async () => {
    const turnstile = await renderWithCaptcha();
    const user = userEvent.setup();
    const { container } = turnstile.current();
    expect(container).toBeVisible();

    await turnstile.fail('110200');

    const widgetErrorText =
      'La verificación de seguridad no se ha podido completar. Si usas un bloqueador de contenido, permite challenges.cloudflare.com en esta página. Después, pulsa «Reintentar la verificación».';
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(widgetErrorText);
    // Con el <iframe> bloqueado, el hueco de 65 px quedaría vacío: se pliega.
    expect(container).not.toBeVisible();
    await fillForm(user);
    await expectHeldForToken(user, widgetErrorText);
    await user.click(screen.getByRole('button', { name: 'Reintentar la verificación' }));

    expect(turnstile.api.remove).toHaveBeenCalledWith('widget-1');
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(2));
    expect(screen.queryByRole('button', { name: 'Reintentar la verificación' })).not.toBeInTheDocument();
    expect(turnstile.current().container).toBeVisible();
  });
});

describe('RegisterPage: el desafío tarda demasiado', () => {
  beforeEach(() => installManualTimers());
  afterEach(() => vi.useRealTimers());

  const status = () => within(captchaGroup()).getByRole('status');

  it(`a los ${CAPTCHA_SLOW_AFTER_MS / 1000} s sin token deja de decir «suele hacerse sola» y ofrece reintentar, sin plegar el hueco del widget`, async () => {
    const turnstile = await renderWithCaptcha();
    const user = userEvent.setup({ delay: null });

    // Margen de 1 s en cada frontera: `vi.waitFor` avanza el reloj falso mientras espera (TanStack Query
    // avisa con `setTimeout(0)`), así que el widget puede llevar unos milisegundos pintado.
    passTime(CAPTCHA_SLOW_AFTER_MS - 1000);
    expect(status()).toHaveTextContent(WAITING_TEXT);
    expect(screen.queryByRole('button', { name: 'Reintentar la verificación' })).not.toBeInTheDocument();

    passTime(1000);
    expect(status()).toHaveTextContent(SLOW_TEXT);
    // El widget puede seguir vivo (una casilla, una red lenta): su hueco no se pliega.
    expect(turnstile.current().container).toBeVisible();
    await user.click(screen.getByRole('button', { name: 'Reintentar la verificación' }));

    expect(captchaGroup()).toHaveFocus();
    expect(turnstile.api.remove).toHaveBeenCalledWith('widget-1');
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(2));
    await vi.waitFor(() => expect(status()).toHaveTextContent(WAITING_TEXT));
    // El reintento vuelve a contar desde cero.
    passTime(CAPTCHA_SLOW_AFTER_MS - 1000);
    expect(status()).toHaveTextContent(WAITING_TEXT);
    passTime(1000);
    expect(status()).toHaveTextContent(SLOW_TEXT);
  });

  it('si el token llega antes, no aparece el aviso de espera larga', async () => {
    const turnstile = await renderWithCaptcha();
    passTime(CAPTCHA_SLOW_AFTER_MS - 1000);
    await turnstile.solve('token-1');

    passTime(CAPTCHA_SLOW_AFTER_MS);

    expect(status()).toHaveTextContent('Verificación completada.');
    expect(screen.queryByRole('button', { name: 'Reintentar la verificación' })).not.toBeInTheDocument();
  });

  it('tras gastar el token, la espera del siguiente también avisa si se alarga', async () => {
    const turnstile = await renderWithCaptcha({
      'POST /api/users': () => errorResponse(409, 'USER_ALREADY_EXISTS', 'El nombre de usuario ya está en uso'),
    });
    const user = userEvent.setup({ delay: null });
    await fillForm(user);
    await turnstile.solve('token-1');
    await user.click(submit());
    await screen.findByText('El nombre de usuario ya está en uso');
    expect(status()).toHaveTextContent(WAITING_TEXT);

    passTime(CAPTCHA_SLOW_AFTER_MS);

    expect(status()).toHaveTextContent(SLOW_TEXT);
  });
});

describe('RegisterPage: la configuración del CAPTCHA no llega', () => {
  /**
   * Simula una configuración que falla (500) mientras `configOk()` sea falso.
   * Con un interruptor y no contando respuestas: `AuthProvider` vacía la caché al
   * terminar su comprobación de sesión y la pantalla vuelve a pedirla sola.
   */
  function failingConfig(configOk: () => boolean) {
    return () => (configOk() ? CAPTCHA_ON() : errorResponse(500, 'INTERNAL_ERROR', 'Error'));
  }

  it('el formulario sigue funcionando; si el servidor contesta CAPTCHA_REQUIRED, vuelve a pedir la configuración y pinta el widget', async () => {
    const turnstile = installFakeTurnstile();
    let configOk = false;
    routeFetch(fetchMock, {
      [CAPTCHA_CONFIG]: failingConfig(() => configOk),
      'POST /api/users': () => errorResponse(400, 'CAPTCHA_REQUIRED', 'Falta la verificación'),
    });
    const user = userEvent.setup();
    renderWithProviders(<RegisterPage />, { route: '/registro' });
    await vi.waitFor(() => expect(fetchMock.mock.calls.map(([url]) => url)).toContain('/api/auth/captcha'));
    await fillForm(user);

    // Sin configuración no se sabe si hace falta: se envía sin token y decide el servidor.
    expect(screen.queryByRole('group', { name: 'Verificación de seguridad' })).not.toBeInTheDocument();
    expectButtonAvailable(submit());
    configOk = true;
    const configRequestsBefore = fetchMock.mock.calls.filter(([url]) => url === '/api/auth/captcha').length;
    await user.click(submit());

    expectFocusedFormAlert(
      await screen.findByText('Por seguridad, completa la verificación de abajo y vuelve a pulsar «Crear cuenta».'),
    );
    expect(registerBodies()).toEqual([{ username: 'ana', email: 'ana@example.com', password: 'Faro-nube-2026' }]);
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(1));
    expect(fetchMock.mock.calls.filter(([url]) => url === '/api/auth/captcha').length).toBe(configRequestsBefore + 1);
    expect(turnstile.current().options.action).toBe('register');
    // Ahora sí hay widget: hasta que dé su token, «Crear cuenta» no vuelve a enviar.
    await expectHeldForToken(user, WAITING_TEXT);
  });

  it('si sigue sin llegar, culpa a la conexión, ofrece reintentar y deja enviar (sin callejón sin salida)', async () => {
    const turnstile = installFakeTurnstile();
    let configOk = false;
    routeFetch(fetchMock, {
      [CAPTCHA_CONFIG]: failingConfig(() => configOk),
      'POST /api/users': () => errorResponse(400, 'CAPTCHA_REQUIRED', 'Falta la verificación'),
    });
    const user = userEvent.setup();
    renderWithProviders(<RegisterPage />, { route: '/registro' });
    await vi.waitFor(() => expect(fetchMock.mock.calls.map(([url]) => url)).toContain('/api/auth/captcha'));
    await fillForm(user);
    await user.click(submit());

    const retry = await screen.findByRole('button', { name: 'Reintentar la verificación' });
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(
      'No se ha podido preparar la verificación de seguridad. Comprueba tu conexión y pulsa «Reintentar la verificación».',
    );
    // Sin clave no puede llegar ningún token: el botón no espera a uno y el servidor decide.
    expectButtonAvailable(submit());
    expect(turnstile.api.render).not.toHaveBeenCalled();
    configOk = true;
    await user.click(retry);

    expect(captchaGroup()).toHaveFocus();
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(1));
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(WAITING_TEXT);
  });
});
