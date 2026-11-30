/**
 * Revisión de QA del CAPTCHA (Cloudflare Turnstile) en el login y el registro:
 * casos límite que no cubren `LoginPage.captcha.test.tsx` ni
 * `RegisterPage.captcha.test.tsx`.
 *
 * Los de QA-CAP-6 y QA-CAP-7 fijaban al principio el comportamiento incorrecto
 * de dos incidencias; ya corregidas, comprueban el correcto (y fallan con el
 * código anterior).
 *
 * `fetch` y `window.turnstile` están simulados (`src/test/fakeTurnstile.ts`).
 */
import { screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  apiCalls,
  CAPTCHA_CONFIG,
  errorResponse,
  jsonResponse,
  noContentResponse,
  renderWithProviders,
  routeFetch,
} from '../test/helpers';
import { expectButtonAvailable } from '../test/buttonState';
import { expectFocusedFormAlert } from '../test/formAlert';
import { installFakeTurnstile, turnstileScripts, uninstallFakeTurnstile } from '../test/fakeTurnstile';
import { LoginPage } from './LoginPage';
import { RegisterPage } from './RegisterPage';

const fetchMock = vi.fn<typeof fetch>();
const SITE_KEY = '1x00000000000000000000AA';

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  uninstallFakeTurnstile();
});

const loginButton = () => screen.getByRole('button', { name: 'Iniciar sesión' });
const registerButton = () => screen.getByRole('button', { name: 'Crear cuenta' });
const captchaGroup = () => screen.getByRole('group', { name: 'Verificación de seguridad' });
const configRequests = () => fetchMock.mock.calls.filter(([url]) => url === '/api/auth/captcha').length;
const loginBodies = () =>
  apiCalls(fetchMock)
    .filter(([url]) => url === '/api/auth/login')
    .map(([, init]) => JSON.parse(String(init?.body)) as Record<string, unknown>);

describe('QA: configuración «desactivado» mientras el servidor exige CAPTCHA', () => {
  /**
   * La configuración responde SIEMPRE `enabled: false` (p. ej. dos réplicas
   * configuradas distinto, o un despliegue a medias) y el login contesta
   * `CAPTCHA_REQUIRED`. La pantalla vuelve a pedir la configuración y, como
   * sigue diciendo «desactivado», no hay clave con la que pintar el widget.
   *
   * QA-CAP-6 (corregida): antes el aviso culpaba a la conexión («Comprueba tu
   * conexión»), que no es la causa, «Reintentar la verificación» volvía a dar
   * lo mismo e «Iniciar sesión» quedaba inactivo para siempre (callejón sin
   * salida, también al recargar). Ahora el texto es veraz, no se ofrece un
   * reintento que no cambia nada, el aviso del formulario no pide completar una
   * verificación que no hay y el botón se puede pulsar: el servidor decide, y
   * cada nuevo `CAPTCHA_REQUIRED` vuelve a pedir la configuración.
   */
  it('login: dice que la verificación no está disponible (no culpa a la conexión) y deja volver a intentarlo', async () => {
    const turnstile = installFakeTurnstile();
    routeFetch(fetchMock, {
      [CAPTCHA_CONFIG]: () => jsonResponse({ enabled: false, siteKey: null }),
      'POST /api/auth/login': () => errorResponse(400, 'CAPTCHA_REQUIRED', 'Falta la verificación'),
    });
    const user = userEvent.setup();
    renderWithProviders(<LoginPage />, { route: '/login' });
    await vi.waitFor(() => expect(configRequests()).toBeGreaterThan(0));

    await user.type(screen.getByLabelText('Correo electrónico'), 'ana@example.com');
    await user.type(screen.getByLabelText('Contraseña'), 'secreta123');
    await user.click(loginButton());

    expectFocusedFormAlert(
      await screen.findByText(
        'Por seguridad, ahora hace falta una verificación para iniciar sesión, pero no está disponible en este momento. Inténtalo de nuevo más tarde.',
      ),
    );
    const status = within(captchaGroup()).getByRole('status');
    await vi.waitFor(() =>
      expect(status).toHaveTextContent(
        'La verificación de seguridad no está disponible ahora mismo. Inténtalo de nuevo más tarde.',
      ),
    );
    expect(status).not.toHaveTextContent(/conexión/);
    expect(screen.queryByRole('button', { name: 'Reintentar la verificación' })).not.toBeInTheDocument();
    expectButtonAvailable(loginButton());

    // Volver a intentarlo envía de verdad (sin token: no hay widget que lo dé) y vuelve a pedir la configuración.
    const before = configRequests();
    await user.click(loginButton());
    await vi.waitFor(() => expect(loginBodies()).toHaveLength(2));
    expect(loginBodies()[1]).toStrictEqual({ email: 'ana@example.com', password: 'secreta123' });
    await vi.waitFor(() => expect(configRequests()).toBe(before + 1));
    expectButtonAvailable(loginButton());
    expect(turnstile.api.render).not.toHaveBeenCalled();
  });
});

describe('QA: «Crear cuenta» mientras el widget no ha dado su token', () => {
  /**
   * QA-CAP-7 (corregida): antes, con el widget aún sin token, «Crear cuenta»
   * estaba inactivo (`aria-disabled`) y pulsarlo con el formulario vacío no
   * enseñaba ningún error ni movía el foco. Las pautas de formularios piden no
   * bloquear el envío para validar («let users submit and highlight errors»):
   * ahora se valida al pulsar como sin CAPTCHA (errores y foco en el primer
   * campo) y, con los campos bien, el foco va a la «Verificación de seguridad».
   * En ningún caso se envía nada sin token.
   */
  it('pulsar con el formulario vacío y sin token enseña los errores de campo con el foco en el primero', async () => {
    installFakeTurnstile();
    routeFetch(fetchMock, { [CAPTCHA_CONFIG]: () => jsonResponse({ enabled: true, siteKey: SITE_KEY }) });
    const user = userEvent.setup();
    renderWithProviders(<RegisterPage />, { route: '/registro' });
    await screen.findByRole('group', { name: 'Verificación de seguridad' });

    expectButtonAvailable(registerButton());
    await user.click(registerButton());

    expect(screen.getByLabelText('Nombre de usuario')).toHaveAttribute('aria-invalid', 'true');
    expect(screen.getByLabelText('Nombre de usuario')).toHaveFocus();
    expect(screen.getByLabelText('Correo electrónico')).toHaveAttribute('aria-invalid', 'true');
    expect(screen.getByLabelText('Contraseña')).toHaveAttribute('aria-invalid', 'true');
    expect(apiCalls(fetchMock).filter(([url]) => url === '/api/users')).toEqual([]);

    // Con los campos ya bien, lo único que falta es el token: el foco va a la verificación y sigue sin enviarse nada.
    await user.type(screen.getByLabelText('Nombre de usuario'), 'ana');
    await user.type(screen.getByLabelText('Correo electrónico'), 'ana@example.com');
    await user.type(screen.getByLabelText('Contraseña'), 'Faro-nube-2026');
    await user.click(registerButton());

    expect(captchaGroup()).toHaveFocus();
    expect(screen.getByLabelText('Nombre de usuario')).not.toHaveAttribute('aria-invalid', 'true');
    expect(apiCalls(fetchMock).filter(([url]) => url === '/api/users')).toEqual([]);
  });
});

describe('QA: sin CAPTCHA (enabled: false) el login queda como antes', () => {
  /**
   * Con el CAPTCHA desactivado, un login correcto envía solo email y
   * contraseña (sin `captchaToken`, ni siquiera `null`), no descarga el script
   * de Cloudflare y el botón nunca pasa por «esperando la verificación».
   */
  it('envía exactamente { email, password } y no hay widget ni script', async () => {
    routeFetch(fetchMock, { 'POST /api/auth/login': () => noContentResponse() });
    const user = userEvent.setup();
    renderWithProviders(<LoginPage />, { route: '/login' });
    await vi.waitFor(() => expect(configRequests()).toBeGreaterThan(0));

    expectButtonAvailable(loginButton());
    expect(loginButton()).not.toHaveAttribute('aria-describedby');
    await user.type(screen.getByLabelText('Correo electrónico'), 'ana@example.com');
    await user.type(screen.getByLabelText('Contraseña'), 'secreta123');
    await user.click(loginButton());

    await vi.waitFor(() =>
      expect(apiCalls(fetchMock).some(([url]) => url === '/api/auth/login')).toBe(true),
    );
    const [, init] = apiCalls(fetchMock).find(([url]) => url === '/api/auth/login')!;
    expect(JSON.parse(String(init?.body))).toStrictEqual({ email: 'ana@example.com', password: 'secreta123' });
    expect(screen.queryByRole('group', { name: 'Verificación de seguridad' })).not.toBeInTheDocument();
    expect(turnstileScripts()).toHaveLength(0);
  });
});
