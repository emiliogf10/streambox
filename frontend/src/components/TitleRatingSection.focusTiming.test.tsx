/**
 * Revisión de QA: el foco al quitar la nota con el **planificador real** de
 * TanStack Query.
 *
 * `src/test/setup.ts` cambia el planificador de avisos de TanStack a una
 * microtarea (`queueMicrotask`) para que `act` los espere; la aplicación usa
 * el de por defecto, un `setTimeout(0)` (una macrotarea). El test de
 * `TitleRatingSection.test.tsx` («el foco en la línea de estado») pasa con el
 * de los tests, pero eso no prueba lo que ocurre en el navegador.
 *
 * Aquí se restaura el planificador de la aplicación SOLO en este archivo y se
 * repite el caso con el teclado: el foco está en «Quitar mi valoración», se
 * pulsa Intro y, cuando el botón desaparece, el foco debe acabar en la línea
 * de estado («Aún no le has puesto nota…»), nunca en `<body>` (WCAG 2.4.3).
 *
 * Protege la cadena de `MyRatingForm`: la marca `removeRequested` debe seguir
 * activa cuando se pinta la nota quitada. Con `setTimeout(0)` ese render llega
 * después de que `handleRemove` haya vuelto a poner la marca a `false`.
 */
import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { notifyManager } from '@tanstack/react-query';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { RATING_REMOVED_MESSAGE } from '../lib/ratings';
import { jsonResponse, makeTitleRating, renderWithProviders, routeFetch } from '../test/helpers';
import { createTestQueryClient } from '../test/queryClient';
import { TitleRatingSection } from './TitleRatingSection';

const fetchMock = vi.fn<typeof fetch>();

beforeEach(() => {
  fetchMock.mockReset();
  vi.stubGlobal('fetch', fetchMock);
  // El planificador de la aplicación (el de por defecto de TanStack Query v5): una macrotarea.
  notifyManager.setScheduler((callback) => setTimeout(callback, 0));
});

afterEach(() => {
  // El de `src/test/setup.ts`, para no afectar a otros archivos que compartan el proceso.
  notifyManager.setScheduler((callback) => queueMicrotask(callback));
});

describe('TitleRatingSection con el planificador de la aplicación (setTimeout 0)', () => {
  it('quitar la nota con el teclado deja el foco en la línea de estado, no en <body>', async () => {
    routeFetch(fetchMock, {
      'GET /api/movies/1/rating': () => jsonResponse(makeTitleRating({ average: 4, count: 2, userRating: 4 })),
      'DELETE /api/users/me/ratings/movies/1': () =>
        jsonResponse(makeTitleRating({ average: 4, count: 1, userRating: null })),
    });
    const user = userEvent.setup();
    renderWithProviders(<TitleRatingSection kind="movie" id={1} />, {
      session: true,
      queryClient: createTestQueryClient(),
    });

    const remove = await screen.findByRole('button', { name: 'Quitar mi valoración' });
    remove.focus();
    expect(remove).toHaveFocus();
    await user.keyboard('{Enter}');

    await screen.findByText(RATING_REMOVED_MESSAGE);
    await waitFor(() => expect(screen.queryByRole('button', { name: /Quitar mi valoración|Quitando/ })).toBeNull());

    const status = screen.getByText('Aún no le has puesto nota: elige de 1 a 5 estrellas.');
    expect(document.activeElement).not.toBe(document.body);
    expect(status).toHaveFocus();
  });
});
