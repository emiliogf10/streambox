/**
 * Tests del cargador del script de Cloudflare Turnstile (`lib/turnstile.ts`).
 *
 * Protegen que el script de un tercero se inyecte UNA sola vez aunque lo pidan
 * varios a la vez (doble montaje de `StrictMode`, dos widgets), que no se inyecte
 * si ya está cargado, y que cualquier fallo (red, bloqueador, tiempo agotado, un
 * script que no define `window.turnstile`) se pueda reintentar desde cero en vez
 * de dejar el formulario esperando para siempre.
 */
import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  createFakeTurnstile,
  failScriptLoad,
  finishScriptLoad,
  installFakeTurnstile,
  turnstileScripts,
  uninstallFakeTurnstile,
} from '../test/fakeTurnstile';
import { loadTurnstile, TURNSTILE_LOAD_TIMEOUT_MS, TURNSTILE_SCRIPT_URL, TurnstileLoadError } from './turnstile';

afterEach(() => {
  vi.useRealTimers();
  uninstallFakeTurnstile();
});

describe('loadTurnstile', () => {
  it('inyecta el script de render explícito UNA sola vez aunque se pida varias veces a la vez', async () => {
    const fake = createFakeTurnstile();

    const first = loadTurnstile();
    const second = loadTurnstile();

    expect(turnstileScripts()).toHaveLength(1);
    expect(turnstileScripts()[0].src).toBe('https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit');
    expect(TURNSTILE_SCRIPT_URL).toContain('render=explicit');
    await finishScriptLoad(fake);
    await expect(first).resolves.toBe(fake.api);
    await expect(second).resolves.toBe(fake.api);
    // Ya cargado: pedirlo otra vez no inyecta nada.
    await expect(loadTurnstile()).resolves.toBe(fake.api);
    expect(turnstileScripts()).toHaveLength(1);
  });

  it('si window.turnstile ya existe, no inyecta ningún script', async () => {
    const fake = installFakeTurnstile();

    await expect(loadTurnstile()).resolves.toBe(fake.api);
    expect(turnstileScripts()).toHaveLength(0);
  });

  it('si la descarga falla, rechaza, quita la etiqueta y el siguiente intento vuelve a inyectarla', async () => {
    const fake = createFakeTurnstile();

    // La expectativa se engancha ANTES del fallo: si no, el rechazo quedaría un instante sin manejar.
    const failed = expect(loadTurnstile()).rejects.toBeInstanceOf(TurnstileLoadError);
    await failScriptLoad();
    await failed;
    expect(turnstileScripts()).toHaveLength(0);

    const retried = loadTurnstile();
    expect(turnstileScripts()).toHaveLength(1);
    await finishScriptLoad(fake);
    await expect(retried).resolves.toBe(fake.api);
  });

  it('un script que carga pero no define window.turnstile cuenta como fallo (reintentable)', async () => {
    const loaded = expect(loadTurnstile()).rejects.toBeInstanceOf(TurnstileLoadError);
    const [script] = turnstileScripts();
    script.dispatchEvent(new Event('load'));

    await loaded;
    expect(turnstileScripts()).toHaveLength(0);
  });

  it('una descarga que se cuelga se da por fallida a los 15 s, para que el formulario no espere para siempre', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] });
    const loaded = loadTurnstile();
    const outcome = loaded.then(
      () => 'cargado',
      (error: unknown) => error,
    );

    vi.advanceTimersByTime(TURNSTILE_LOAD_TIMEOUT_MS - 1);
    expect(turnstileScripts()).toHaveLength(1);
    vi.advanceTimersByTime(1);

    expect(await outcome).toBeInstanceOf(TurnstileLoadError);
    expect(turnstileScripts()).toHaveLength(0);
    expect(TURNSTILE_LOAD_TIMEOUT_MS).toBe(15_000);
  });
});
