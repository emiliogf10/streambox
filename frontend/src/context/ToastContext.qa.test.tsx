/**
 * Revisión independiente (QA, tarea 2) de la sustitución en el sitio de los
 * avisos 429 de escrituras personales (`rateLimitToastKey` + `enqueue` de
 * `ToastProvider`), en lo que no cubre `ToastContext.test.tsx`:
 * - que un 429 nunca sustituya avisos de otra clase (un éxito o un error que no
 *   es un 429), aunque hablen de la misma acción;
 * - que el foco se conserve también dentro de un diálogo y tras cerrarlo;
 * - que con la pestaña oculta quede un solo aviso, con la última espera, y se
 *   pinte una vez al volver.
 */
import { act, renderHook, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { installManualTimers } from '../test/fakeTimers';
import { setPageVisibility } from '../test/pageVisibility';
import { ApiError } from '../lib/api';
import { ToastProvider, useToast } from './ToastContext';

let toast: ReturnType<typeof useToast>;

const LIKE = 'No se pudo guardar el «Me gusta» de la película.';
const LIST = 'No se pudo añadir la película a tu lista.';
const advice = (wait: string) => `Has hecho demasiados cambios en poco tiempo: espera ${wait} y vuelve a intentarlo.`;

/** 429 del límite de escrituras personales. */
const writesLimited = (seconds: number) =>
  new ApiError({ status: 429, code: 'RATE_LIMIT_EXCEEDED', message: 'x', retryAfterSeconds: seconds });

function failWith(error: unknown, fallback: string) {
  act(() => toast.errorFrom(error, fallback));
}

function closeButtons() {
  return screen.queryAllByRole('button', { name: 'Cerrar aviso' });
}

beforeEach(() => {
  installManualTimers({ withDate: true });
  const { result } = renderHook(() => useToast(), { wrapper: ToastProvider });
  toast = result.current;
});

afterEach(() => {
  setPageVisibility('visible');
  vi.useRealTimers();
});

describe('QA: un 429 solo sustituye a otro 429 de escrituras', () => {
  it('un éxito y un error que no es 429 de la misma acción siguen a la vista entre dos 429', () => {
    failWith(writesLimited(44), LIKE);
    act(() => toast.success('«Prometheus» añadida a tu lista.'));
    failWith(new ApiError({ status: 500, code: 'INTERNAL_ERROR', message: 'El servidor ha tenido un problema.' }), LIKE);
    failWith(writesLimited(30), LIST);

    expect(closeButtons()).toHaveLength(3);
    expect(screen.getByRole('status')).toHaveTextContent('«Prometheus» añadida a tu lista.');
    const alert = screen.getByRole('alert');
    expect(alert).toHaveTextContent('El servidor ha tenido un problema.');
    expect(alert).toHaveTextContent(`${LIST} ${advice('30 s')}`);
    expect(alert).not.toHaveTextContent('44 s');
  });

  it('un 429 de otro código (bloqueo de cuenta) o sin código no lleva la clave de escrituras: no sustituye ni es sustituido', () => {
    failWith(writesLimited(44), LIKE);
    failWith(new ApiError({ status: 429, code: 'ACCOUNT_LOCKED', message: 'Cuenta bloqueada.', retryAfterSeconds: 60 }), LIST);
    failWith(writesLimited(20), LIKE);

    expect(closeButtons()).toHaveLength(2);
    expect(screen.getByRole('alert')).toHaveTextContent(`${LIKE} ${advice('20 s')}`);
    expect(screen.getByRole('alert')).toHaveTextContent(`${LIST} Espera 1 min y vuelve a intentarlo.`);
  });
});

describe('QA: foco y diálogos', () => {
  it('dentro de un diálogo, el «Cerrar aviso» enfocado sigue siendo el mismo y conserva el foco tras otro 429', () => {
    const dialog = document.createElement('div');
    document.body.append(dialog);
    act(() => toast.registerHost(dialog));

    failWith(writesLimited(44), LIKE);
    const close = screen.getByRole('button', { name: 'Cerrar aviso' });
    expect(dialog).toContainElement(close);
    close.focus();

    failWith(writesLimited(31), LIKE);

    expect(closeButtons()).toEqual([close]);
    expect(close).toHaveFocus();
    expect(dialog).toHaveTextContent(`${LIKE} ${advice('31 s')}`);
    act(() => toast.registerHost(null));
    dialog.remove();
  });

  it('cerrado el diálogo, el aviso que nació dentro se sustituye en el sitio en la página (sin duplicarse)', () => {
    const dialog = document.createElement('div');
    document.body.append(dialog);
    act(() => toast.registerHost(dialog));
    failWith(writesLimited(44), LIKE);
    act(() => toast.registerHost(null));
    dialog.remove();

    const close = screen.getByRole('button', { name: 'Cerrar aviso' });
    failWith(writesLimited(10), LIST);

    expect(closeButtons()).toEqual([close]);
    expect(screen.getByRole('alert')).toHaveTextContent(`${LIST} ${advice('10 s')}`);
  });
});

describe('QA: pestaña oculta', () => {
  it('varios 429 con la pestaña oculta dejan un solo aviso, con la última espera, al volver', () => {
    failWith(writesLimited(44), LIKE);
    act(() => setPageVisibility('hidden'));
    failWith(writesLimited(30), LIKE);
    failWith(writesLimited(20), LIST);

    act(() => setPageVisibility('visible'));

    expect(closeButtons()).toHaveLength(1);
    expect(screen.getByRole('alert')).toHaveTextContent(`${LIST} ${advice('20 s')}`);
    expect(screen.getByRole('alert')).not.toHaveTextContent(/44 s|30 s/);
  });
});
