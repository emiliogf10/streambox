/**
 * Cloudflare Turnstile de mentira para los tests del CAPTCHA.
 *
 * jsdom no descarga scripts externos: el `<script>` que inyecta `lib/turnstile.ts`
 * se queda en el `<head>` sin cargar nunca. Estas utilidades hacen de Cloudflare:
 * - {@link installFakeTurnstile} define `window.turnstile` (como si el script ya
 *   estuviera cargado) con un `render`/`reset`/`remove` espía;
 * - {@link finishScriptLoad} y {@link failScriptLoad} simulan que la descarga del
 *   script termina bien o mal (eventos `load`/`error` de la etiqueta);
 * - `solve`, `expire`, `fail` llaman a los callbacks del último widget pintado,
 *   como lo haría el widget real.
 *
 * Siempre hay que llamar a {@link uninstallFakeTurnstile} en `afterEach`: borra
 * `window.turnstile`, las etiquetas inyectadas y la promesa del cargador.
 */
import { act } from '@testing-library/react';
import { vi } from 'vitest';
import { resetTurnstileLoaderForTests, TURNSTILE_SCRIPT_URL } from '../lib/turnstile';
import type { TurnstileApi, TurnstileRenderOptions } from '../lib/turnstile';

/** Un widget pintado por la aplicación. */
export interface FakeWidget {
  id: string;
  container: HTMLElement;
  options: TurnstileRenderOptions;
  removed: boolean;
}

/** El Turnstile falso y sus mandos. */
export interface FakeTurnstile {
  api: TurnstileApi & {
    render: ReturnType<typeof vi.fn<TurnstileApi['render']>>;
    reset: ReturnType<typeof vi.fn<TurnstileApi['reset']>>;
    remove: ReturnType<typeof vi.fn<TurnstileApi['remove']>>;
  };
  widgets: FakeWidget[];
  /** El último widget pintado que sigue en la página. */
  current: () => FakeWidget;
  /** El widget entrega un token (lo que hace Cloudflare al pasar el desafío). */
  solve: (token: string) => Promise<void>;
  /** El token caduca sin usarse (300 s). */
  expire: () => Promise<void>;
  /** El widget avisa de un error. */
  fail: (code?: string) => Promise<void>;
}

/** Crea el Turnstile falso SIN instalarlo en `window` (para simular la descarga del script). */
export function createFakeTurnstile(): FakeTurnstile {
  const widgets: FakeWidget[] = [];
  const render = vi.fn<TurnstileApi['render']>((container, options) => {
    const widget: FakeWidget = { id: `widget-${widgets.length + 1}`, container, options, removed: false };
    widgets.push(widget);
    return widget.id;
  });
  const reset = vi.fn<TurnstileApi['reset']>();
  const remove = vi.fn<TurnstileApi['remove']>((id) => {
    const widget = widgets.find((w) => w.id === id);
    if (widget) widget.removed = true;
  });
  const current = () => {
    const alive = widgets.filter((w) => !w.removed);
    const last = alive.at(-1);
    if (!last) throw new Error('No hay ningún widget de Turnstile pintado.');
    return last;
  };
  return {
    api: { render, reset, remove },
    widgets,
    current,
    solve: (token) => act(async () => current().options.callback?.(token)),
    expire: () => act(async () => current().options['expired-callback']?.()),
    fail: (code = '300030') =>
      act(async () => {
        current().options['error-callback']?.(code);
      }),
  };
}

/** Instala un Turnstile falso como si el script ya estuviera cargado. */
export function installFakeTurnstile(): FakeTurnstile {
  const fake = createFakeTurnstile();
  window.turnstile = fake.api;
  return fake;
}

/** Etiquetas `<script>` de Turnstile que hay en la página. */
export function turnstileScripts(): HTMLScriptElement[] {
  return Array.from(document.querySelectorAll<HTMLScriptElement>('script')).filter(
    (script) => script.src === TURNSTILE_SCRIPT_URL,
  );
}

/** La descarga del script termina bien: define `window.turnstile` y lanza `load`. */
export async function finishScriptLoad(fake: FakeTurnstile): Promise<void> {
  const [script] = turnstileScripts();
  if (!script) throw new Error('No se ha inyectado el script de Turnstile.');
  await act(async () => {
    window.turnstile = fake.api;
    script.dispatchEvent(new Event('load'));
  });
}

/** La descarga del script falla (red caída, bloqueador): lanza `error`. */
export async function failScriptLoad(): Promise<void> {
  const [script] = turnstileScripts();
  if (!script) throw new Error('No se ha inyectado el script de Turnstile.');
  await act(async () => {
    script.dispatchEvent(new Event('error'));
  });
}

/** Deja la página como sin Turnstile: sin `window.turnstile`, sin etiquetas y sin promesa en el cargador. */
export function uninstallFakeTurnstile(): void {
  delete window.turnstile;
  for (const script of turnstileScripts()) script.remove();
  resetTurnstileLoaderForTests();
}
