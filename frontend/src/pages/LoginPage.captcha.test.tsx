/**
 * Tests del CAPTCHA (Cloudflare Turnstile) en `LoginPage`.
 *
 * En el login el CAPTCHA es OPCIONAL: el servidor solo lo exige con señales que
 * el cliente no ve (fallos de la cuenta, de la IP, tráfico global). Protegen que:
 * el primer envío va siempre sin token y sin descargar el script de Cloudflare;
 * tras un 400 `CAPTCHA_REQUIRED` aparece la «Verificación de seguridad», se queda
 * y cada envío lleva el token (de la acción `login`), reiniciándose después;
 * que «Iniciar sesión» no se bloquee por el CAPTCHA (sin token no envía y lleva
 * el foco a la verificación, que dice qué falta); y
 * que `CAPTCHA_INVALID` y `CAPTCHA_UNAVAILABLE` tengan su aviso sin el de intentos
 * restantes ni la pista del correo sin confirmar (no gastan intentos ni dicen
 * nada de la cuenta). `fetch` y `window.turnstile` están simulados.
 */
import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { apiCalls, CAPTCHA_CONFIG, errorResponse, jsonResponse, noContentResponse, renderWithProviders, routeFetch } from '../test/helpers';
import { expectButtonAvailable } from '../test/buttonState';
import { expectFocusedFormAlert } from '../test/formAlert';
import { installFakeTurnstile, turnstileScripts, uninstallFakeTurnstile } from '../test/fakeTurnstile';
import { LoginPage } from './LoginPage';

const fetchMock = vi.fn<typeof fetch>();

const SITE_KEY = '1x00000000000000000000AA';
const CAPTCHA_ON = () => jsonResponse({ enabled: true, siteKey: SITE_KEY });
const REQUIRED_MESSAGE = 'Por seguridad, completa la verificación de abajo y vuelve a pulsar «Iniciar sesión».';
const WAITING_TEXT =
  'Para iniciar sesión, completa la verificación. Suele hacerse sola en unos segundos; si aparece una casilla, márcala.';
const UNCONFIRMED_HINT = '¿Te acabas de registrar o aún no has confirmado tu correo?';

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  uninstallFakeTurnstile();
});

const submit = () => screen.getByRole('button', { name: 'Iniciar sesión' });
const captchaGroup = () => screen.getByRole('group', { name: 'Verificación de seguridad' });

/** Cuerpos de los `POST /api/auth/login` enviados. */
function loginBodies(): Record<string, unknown>[] {
  return apiCalls(fetchMock)
    .filter(([url]) => url === '/api/auth/login')
    .map(([, init]) => JSON.parse(String(init?.body)) as Record<string, unknown>);
}

/**
 * Con los campos rellenos y sin token, pulsar «Iniciar sesión» no envía nada: el
 * foco va a la «Verificación de seguridad», que se anuncia con su estado. El
 * botón sigue disponible y sin descripción.
 */
async function expectHeldForToken(user: ReturnType<typeof userEvent.setup>, expected: string) {
  const sentBefore = loginBodies().length;
  expectButtonAvailable(submit());
  expect(submit()).not.toHaveAccessibleDescription();
  await user.click(submit());
  expect(captchaGroup()).toHaveFocus();
  expect(captchaGroup()).toHaveAccessibleDescription(expected);
  expect(loginBodies()).toHaveLength(sentBefore);
}

/** Rellena el formulario y lo envía. */
async function fillAndSubmit(user: ReturnType<typeof userEvent.setup>) {
  await user.type(screen.getByLabelText('Correo electrónico'), 'ana@example.com');
  await user.type(screen.getByLabelText('Contraseña'), 'secreta123');
  await user.click(submit());
}

describe('LoginPage: CAPTCHA', () => {
  it('con el CAPTCHA activado, el primer envío va SIN token y sin descargar el script (aún no se sabe si hará falta)', async () => {
    routeFetch(fetchMock, { [CAPTCHA_CONFIG]: CAPTCHA_ON, 'POST /api/auth/login': () => noContentResponse() });
    const user = userEvent.setup();
    renderWithProviders(<LoginPage />, { route: '/login' });
    await vi.waitFor(() => expect(fetchMock.mock.calls.map(([url]) => url)).toContain('/api/auth/captcha'));

    expect(screen.queryByRole('group', { name: 'Verificación de seguridad' })).not.toBeInTheDocument();
    expectButtonAvailable(submit());
    await fillAndSubmit(user);

    await vi.waitFor(() => expect(loginBodies()).toEqual([{ email: 'ana@example.com', password: 'secreta123' }]));
    expect(turnstileScripts()).toHaveLength(0);
  });

  it('tras CAPTCHA_REQUIRED aparece el widget del login y se queda; cada envío lleva su token y después se reinicia', async () => {
    const turnstile = installFakeTurnstile();
    let answers = 0;
    routeFetch(fetchMock, {
      [CAPTCHA_CONFIG]: CAPTCHA_ON,
      'POST /api/auth/login': () => {
        answers += 1;
        return answers === 1
          ? errorResponse(400, 'CAPTCHA_REQUIRED', 'Falta la verificación')
          : errorResponse(401, 'INVALID_CREDENTIALS', 'Credenciales incorrectas', { remainingAttempts: 2 });
      },
    });
    const user = userEvent.setup();
    renderWithProviders(<LoginPage />, { route: '/login' });

    await fillAndSubmit(user);

    // El envío sin token no ha gastado nada: ni intentos (sin aviso de intentos) ni token.
    expectFocusedFormAlert(await screen.findByText(REQUIRED_MESSAGE));
    expect(screen.queryByText(/Te quedan/)).not.toBeInTheDocument();
    expect(screen.queryByText(UNCONFIRMED_HINT)).not.toBeInTheDocument();
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(1));
    expect(turnstile.current().options).toMatchObject({ sitekey: SITE_KEY, action: 'login', language: 'es' });
    expect(captchaGroup()).toContainElement(turnstile.current().container);
    await expectHeldForToken(user, WAITING_TEXT);

    await turnstile.solve('token-1');
    expectButtonAvailable(submit());
    await user.click(submit());

    // Contraseña incorrecta: el aviso de siempre, el widget sigue y se reinicia (el token ya está gastado).
    expect(await screen.findByText('Correo o contraseña incorrectos.')).toBeInTheDocument();
    expect(screen.getByText('Te quedan 2 intentos antes de que la cuenta se bloquee 15 minutos.')).toBeInTheDocument();
    expect(loginBodies()).toEqual([
      { email: 'ana@example.com', password: 'secreta123' },
      { email: 'ana@example.com', password: 'secreta123', captchaToken: 'token-1' },
    ]);
    expect(turnstile.api.reset).toHaveBeenCalledWith('widget-1');
    expect(captchaGroup()).toBeInTheDocument();
    await expectHeldForToken(user, WAITING_TEXT);

    // El siguiente intento espera al token nuevo y lo lleva.
    await turnstile.solve('token-2');
    await user.click(submit());
    await vi.waitFor(() => expect(loginBodies()).toHaveLength(3));
    expect(loginBodies()[2]).toMatchObject({ captchaToken: 'token-2' });
    expect(turnstile.api.render).toHaveBeenCalledTimes(1);
  });

  it('400 CAPTCHA_INVALID: pide repetir la verificación, reinicia el widget y no habla de intentos ni del correo', async () => {
    const turnstile = installFakeTurnstile();
    let answers = 0;
    routeFetch(fetchMock, {
      [CAPTCHA_CONFIG]: CAPTCHA_ON,
      'POST /api/auth/login': () => {
        answers += 1;
        return answers === 1
          ? errorResponse(400, 'CAPTCHA_REQUIRED', 'Falta la verificación')
          : errorResponse(400, 'CAPTCHA_INVALID', 'Token no válido');
      },
    });
    const user = userEvent.setup();
    renderWithProviders(<LoginPage />, { route: '/login' });
    await fillAndSubmit(user);
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(1));
    await turnstile.solve('token-1');
    await user.click(submit());

    expectFocusedFormAlert(
      await screen.findByText(
        'La verificación de seguridad no es válida o ha caducado. Espera a que se complete de nuevo y vuelve a pulsar «Iniciar sesión».',
      ),
    );
    expect(turnstile.api.reset).toHaveBeenCalledWith('widget-1');
    expect(screen.queryByText(UNCONFIRMED_HINT)).not.toBeInTheDocument();
    await expectHeldForToken(user, WAITING_TEXT);
  });

  it('pulsar sin token con un campo vacío enseña el error del formulario, no el del CAPTCHA, y no envía', async () => {
    const turnstile = installFakeTurnstile();
    routeFetch(fetchMock, {
      [CAPTCHA_CONFIG]: CAPTCHA_ON,
      'POST /api/auth/login': () => errorResponse(400, 'CAPTCHA_REQUIRED', 'Falta la verificación'),
    });
    const user = userEvent.setup();
    renderWithProviders(<LoginPage />, { route: '/login' });
    await fillAndSubmit(user);
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(1));
    await user.clear(screen.getByLabelText('Contraseña'));

    await user.click(submit());

    expectFocusedFormAlert(await screen.findByText('Introduce tu correo electrónico y tu contraseña.'));
    expect(loginBodies()).toHaveLength(1);
  });

  it('503 CAPTCHA_UNAVAILABLE (con code): su propio aviso, no «no se pudo conectar», sin pista y sin cerrar nada', async () => {
    const turnstile = installFakeTurnstile();
    let answers = 0;
    routeFetch(fetchMock, {
      [CAPTCHA_CONFIG]: CAPTCHA_ON,
      'POST /api/auth/login': () => {
        answers += 1;
        return answers === 1
          ? errorResponse(400, 'CAPTCHA_REQUIRED', 'Falta la verificación')
          : errorResponse(503, 'CAPTCHA_UNAVAILABLE', 'Cloudflare no responde');
      },
    });
    const user = userEvent.setup();
    renderWithProviders(<LoginPage />, { route: '/login' });
    await fillAndSubmit(user);
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(1));
    await turnstile.solve('token-1');
    await user.click(submit());

    expectFocusedFormAlert(
      await screen.findByText(
        'No hemos podido comprobar la verificación de seguridad. Cuando vuelva a completarse, pulsa de nuevo «Iniciar sesión»; si sigue fallando, espera unos minutos.',
      ),
    );
    expect(screen.queryByText(/No se pudo conectar/)).not.toBeInTheDocument();
    expect(screen.queryByText(UNCONFIRMED_HINT)).not.toBeInTheDocument();
    expect(turnstile.api.reset).toHaveBeenCalledWith('widget-1');
    // Lo que dice el aviso es verdad: en cuanto hay otro token, «Iniciar sesión» vuelve a enviar.
    await turnstile.solve('token-2');
    await user.click(submit());
    await vi.waitFor(() => expect(loginBodies()).toHaveLength(3));
    expect(loginBodies()[2]).toMatchObject({ captchaToken: 'token-2' });
  });

  it('si la configuración no había llegado, CAPTCHA_REQUIRED la vuelve a pedir y entonces pinta el widget', async () => {
    const turnstile = installFakeTurnstile();
    let configOk = false;
    let requestsAfterRequired = 0;
    routeFetch(fetchMock, {
      [CAPTCHA_CONFIG]: () => {
        if (!configOk) return errorResponse(500, 'INTERNAL_ERROR', 'Error');
        requestsAfterRequired += 1;
        return CAPTCHA_ON();
      },
      'POST /api/auth/login': () => {
        // Desde aquí la configuración ya responde: solo la pedirá quien reaccione al CAPTCHA_REQUIRED.
        configOk = true;
        return errorResponse(400, 'CAPTCHA_REQUIRED', 'Falta la verificación');
      },
    });
    const user = userEvent.setup();
    renderWithProviders(<LoginPage />, { route: '/login' });
    await vi.waitFor(() => expect(fetchMock.mock.calls.map(([url]) => url)).toContain('/api/auth/captcha'));

    await fillAndSubmit(user);

    expectFocusedFormAlert(await screen.findByText(REQUIRED_MESSAGE));
    await vi.waitFor(() => expect(turnstile.api.render).toHaveBeenCalledTimes(1));
    expect(requestsAfterRequired).toBe(1);
    expect(within(captchaGroup()).getByRole('status')).toHaveTextContent(WAITING_TEXT);
  });
});
