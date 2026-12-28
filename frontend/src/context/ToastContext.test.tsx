/**
 * Tests del sistema de avisos (`ToastProvider` + `Toast`): cuándo se cierran solos.
 *
 * Protegen sobre todo el caso de la PESTAÑA OCULTA: con dos pestañas abiertas, la
 * de fondo recibe avisos («Se ha cerrado la sesión en otra pestaña…») que antes
 * caducaban sin que nadie pudiera leerlos. Ahora:
 * - un aviso que nace con la pestaña oculta no se pinta (ni empieza a contar)
 *   hasta que la pestaña se ve, y entonces dura sus segundos completos;
 * - uno que ya contaba cuando la pestaña se oculta se pausa y, al volver, sigue
 *   con el tiempo que le quedaba;
 * - al volver, cada aviso entra UNA vez en su región `aria-live` (un lector de
 *   pantalla lo anuncia una sola vez).
 *
 * Reloj falso manual con `Date` (la pausa mide el tiempo con `Date.now()`) y
 * visibilidad simulada con `setPageVisibility`.
 */
import { act, fireEvent, renderHook, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { installManualTimers, passTime } from '../test/fakeTimers';
import { setPageVisibility } from '../test/pageVisibility';
import { ApiError } from '../lib/api';
import { ToastProvider, useToast } from './ToastContext';

/** Duraciones de `components/Toast` (se repiten a propósito: si cambian, el test lo dice). */
const INFO_MS = 5000;

let toast: ReturnType<typeof useToast>;

/** Monta el proveedor (con su zona de avisos) y guarda su API para lanzar avisos desde el test. */
function renderToasts() {
  const { result } = renderHook(() => useToast(), { wrapper: ToastProvider });
  toast = result.current;
}

/** Lanza un aviso (dentro de `act`, para que React lo pinte antes de volver al test). */
function show(kind: 'info' | 'error' | 'success', message: string) {
  act(() => toast[kind](message));
}

beforeEach(() => {
  installManualTimers({ withDate: true });
  renderToasts();
});

afterEach(() => {
  vi.useRealTimers();
});

describe('Avisos sin cambios de visibilidad (como siempre)', () => {
  it('información y éxito se cierran a los 5 s; los errores NO se cierran solos (B5), solo con «Cerrar aviso»', () => {
    show('info', 'Guardado');
    show('error', 'Ha fallado');

    passTime(INFO_MS - 1);
    expect(screen.getByText('Guardado')).toBeInTheDocument();
    passTime(1);
    expect(screen.queryByText('Guardado')).not.toBeInTheDocument();
    expect(screen.getByText('Ha fallado')).toBeInTheDocument();

    // Antes se iba a los 9 s: si el usuario miraba a otro sitio, ya no podía releer el motivo.
    passTime(10 * 60_000);
    expect(screen.getByText('Ha fallado')).toBeInTheDocument();
    fireEvent.click(screen.getByRole('button', { name: 'Cerrar aviso' }));
    expect(screen.queryByText('Ha fallado')).not.toBeInTheDocument();
  });

  it('la zona de avisos es una región con nombre («Avisos») que contiene las dos regiones vivas', () => {
    const region = screen.getByRole('region', { name: 'Avisos' });
    expect(region).toContainElement(screen.getByRole('status'));
    expect(region).toContainElement(screen.getByRole('alert'));
  });

  it('un aviso igual a uno que ya está lo sustituye en lugar de apilarse', () => {
    show('error', 'No se pudo añadir a tu lista.');
    show('error', 'No se pudo añadir a tu lista.');
    show('error', 'Otro fallo');

    expect(screen.getAllByText('No se pudo añadir a tu lista.')).toHaveLength(1);
    expect(screen.getAllByRole('button', { name: 'Cerrar aviso' })).toHaveLength(2);
  });

  it('el puntero encima lo pausa y, al salir, vuelve a contar la duración completa', () => {
    show('info', 'Guardado');
    passTime(4000);

    const card = screen.getByText('Guardado').closest('div')!;
    fireEvent.mouseEnter(card);
    passTime(60_000);
    expect(screen.getByText('Guardado')).toBeInTheDocument();

    fireEvent.mouseLeave(card);
    passTime(INFO_MS - 1);
    expect(screen.getByText('Guardado')).toBeInTheDocument();
    passTime(1);
    expect(screen.queryByText('Guardado')).not.toBeInTheDocument();
  });

  it('se puede cerrar a mano', () => {
    show('info', 'Guardado');
    fireEvent.click(screen.getByRole('button', { name: 'Cerrar aviso' }));
    expect(screen.queryByText('Guardado')).not.toBeInTheDocument();
  });
});

describe('Avisos con la pestaña oculta', () => {
  it('uno que nace con la pestaña oculta no caduca: al volver aparece y dura sus 5 s completos', () => {
    setPageVisibility('hidden');
    show('info', 'Se ha cerrado la sesión en otra pestaña.');

    // Mucho más que su duración, con la pestaña en segundo plano.
    passTime(INFO_MS * 10);

    setPageVisibility('visible');
    expect(screen.getByText('Se ha cerrado la sesión en otra pestaña.')).toBeInTheDocument();
    passTime(INFO_MS - 1);
    expect(screen.getByText('Se ha cerrado la sesión en otra pestaña.')).toBeInTheDocument();
    passTime(1);
    expect(screen.queryByText('Se ha cerrado la sesión en otra pestaña.')).not.toBeInTheDocument();
  });

  it('uno visible que se oculta a mitad se pausa y, al volver, se cierra tras el tiempo que le quedaba', () => {
    show('success', 'Añadido');
    passTime(3000);

    setPageVisibility('hidden');
    passTime(INFO_MS * 10);
    expect(screen.getByText('Añadido')).toBeInTheDocument();

    setPageVisibility('visible');
    passTime(INFO_MS - 3000 - 1);
    expect(screen.getByText('Añadido')).toBeInTheDocument();
    passTime(1);
    expect(screen.queryByText('Añadido')).not.toBeInTheDocument();
  });

  it('varias idas y vueltas descuentan solo el tiempo que la pestaña estuvo a la vista', () => {
    show('info', 'Guardado');
    passTime(1000);
    setPageVisibility('hidden');
    passTime(20_000);
    setPageVisibility('visible');
    passTime(1000);
    setPageVisibility('hidden');
    passTime(20_000);
    setPageVisibility('visible');

    passTime(INFO_MS - 2000 - 1);
    expect(screen.getByText('Guardado')).toBeInTheDocument();
    passTime(1);
    expect(screen.queryByText('Guardado')).not.toBeInTheDocument();
  });

  it('cada aviso entra UNA vez en su región aria-live: los que esperaban, al volver; los ya visibles no se repintan', () => {
    show('success', 'Añadido a tu lista');
    const alreadyShown = screen.getByText('Añadido a tu lista');

    setPageVisibility('hidden');
    show('info', 'Se ha iniciado sesión en otra pestaña como «carlos».');
    show('error', 'No se pudo cargar tu lista.');
    // Con la pestaña oculta no se insertan: un lector de pantalla no los anunciaría.
    expect(screen.queryByText(/otra pestaña/)).not.toBeInTheDocument();
    expect(screen.queryByText('No se pudo cargar tu lista.')).not.toBeInTheDocument();

    setPageVisibility('visible');
    const polite = screen.getByRole('status');
    const assertive = screen.getByRole('alert');
    expect(polite).toHaveTextContent('Se ha iniciado sesión en otra pestaña como «carlos».');
    expect(assertive).toHaveTextContent('No se pudo cargar tu lista.');
    expect(screen.getAllByText(/otra pestaña/)).toHaveLength(1);
    // El que ya se veía es el MISMO nodo (no se desmontó ni se volvió a insertar): no se anuncia otra vez.
    expect(screen.getByText('Añadido a tu lista')).toBe(alreadyShown);

    // Si la pestaña se vuelve a ocultar, lo ya pintado se queda (no se anunciaría de nuevo al volver).
    const revealed = screen.getByText(/otra pestaña/);
    setPageVisibility('hidden');
    setPageVisibility('visible');
    expect(screen.getByText(/otra pestaña/)).toBe(revealed);
  });
});

/**
 * Incidencia de `qa` (tarea 2): pulsar el corazón varias veces durante la espera de un 429 dejaba cuatro avisos fijos
 * («espera 44 s», «31 s», «28 s», «25 s»): solo se sustituían los de texto idéntico y los errores no se cierran solos,
 * así que el primero ya mentía. Ahora un 429 de escrituras personales sustituye al anterior (una sola clave: el
 * servidor lleva un único contador por usuario), en el sitio, sin mover el foco y anunciándose una vez.
 */
describe('Avisos que se sustituyen (misma clave): los 429 de escrituras personales', () => {
  /** 429 del límite de escrituras personales, con la espera que diga el servidor. */
  const writesLimited = (seconds: number) =>
    new ApiError({ status: 429, code: 'RATE_LIMIT_EXCEEDED', message: 'x', retryAfterSeconds: seconds });

  const LIKE = 'No se pudo guardar el «Me gusta» de la película.';
  const LIST = 'No se pudo añadir la película a tu lista.';
  const advice = (wait: string) => `Has hecho demasiados cambios en poco tiempo: espera ${wait} y vuelve a intentarlo.`;

  function failWith(error: unknown, fallback: string) {
    act(() => toast.errorFrom(error, fallback));
  }

  /** Botón de la página que tenía el foco antes (el corazón, «Mi lista»...). */
  function pageButton(): HTMLButtonElement {
    const button = document.createElement('button');
    button.textContent = 'Me gusta';
    document.body.prepend(button);
    return button;
  }

  it('varios 429 seguidos, de la misma acción o de otra, dejan UN aviso con la última espera', () => {
    failWith(writesLimited(44), LIKE);
    failWith(writesLimited(31), LIKE);
    failWith(writesLimited(28), LIST);
    failWith(writesLimited(25), LIKE);

    const alert = screen.getByRole('alert');
    expect(alert).toHaveTextContent(`${LIKE} ${advice('25 s')}`);
    expect(alert).not.toHaveTextContent(/44 s|31 s|28 s/);
    expect(screen.getAllByRole('button', { name: 'Cerrar aviso' })).toHaveLength(1);
  });

  it('si el aviso sustituido tenía el foco, lo conserva: el mismo botón «Cerrar aviso» sigue enfocado', () => {
    failWith(writesLimited(44), LIKE);
    const close = screen.getByRole('button', { name: 'Cerrar aviso' });
    close.focus();

    failWith(writesLimited(31), LIST);

    expect(screen.getByRole('button', { name: 'Cerrar aviso' })).toBe(close);
    expect(close).toHaveFocus();
    expect(screen.getByRole('alert')).toHaveTextContent(`${LIST} ${advice('31 s')}`);
  });

  it('no roba el foco: quien estaba en la página (el corazón) sigue ahí', () => {
    const heart = pageButton();
    heart.focus();
    failWith(writesLimited(44), LIKE);
    failWith(writesLimited(31), LIKE);

    expect(heart).toHaveFocus();
    heart.remove();
  });

  it('se anuncia una vez: solo el texto entra de nuevo en la región viva; el aviso y su botón no se desmontan', () => {
    failWith(writesLimited(44), LIKE);
    const close = screen.getByRole('button', { name: 'Cerrar aviso' });
    const oldText = screen.getByText(`${LIKE} ${advice('44 s')}`);

    failWith(writesLimited(31), LIKE);

    // Texto nuevo = nodo nuevo insertado en `role="alert"` (eso es lo que anuncia el lector), y una sola vez.
    const newText = screen.getByText(`${LIKE} ${advice('31 s')}`);
    expect(newText).not.toBe(oldText);
    expect(oldText).not.toBeInTheDocument();
    expect(screen.getByRole('alert')).toContainElement(newText);
    expect(screen.getAllByText(new RegExp(LIKE.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')))).toHaveLength(1);
    expect(close).toBeInTheDocument();
  });

  it('otros errores conservan cada uno su aviso, y el 429 de la renovación de sesión (otro límite) no pisa al de escrituras', () => {
    failWith(writesLimited(44), LIKE);
    failWith(new ApiError({ status: 429, code: 'RATE_LIMIT_EXCEEDED', message: 'x', retryAfterSeconds: 12, fromSessionRefresh: true }), LIST);
    failWith(new ApiError({ status: 500, code: 'INTERNAL_ERROR', message: 'Error interno del servidor.' }), LIKE);
    failWith(new ApiError({ status: 503, code: 'SERVICE_UNAVAILABLE', message: 'Servicio no disponible.' }), LIST);

    expect(screen.getAllByRole('button', { name: 'Cerrar aviso' })).toHaveLength(4);
    expect(screen.getByText(`${LIKE} ${advice('44 s')}`)).toBeInTheDocument();
    expect(screen.getByText(`${LIST} Espera 12 s y vuelve a intentarlo.`)).toBeInTheDocument();
  });

  it('el aviso sustituido cuenta como reciente: al llenarse la pila se descarta otro más antiguo, no él', () => {
    failWith(writesLimited(44), LIKE);
    show('error', 'Fallo A');
    show('error', 'Fallo B');
    show('error', 'Fallo C');
    failWith(writesLimited(20), LIKE); // sustituye en el sitio (primera posición), pero es el más reciente
    show('error', 'Fallo D');

    expect(screen.queryByText('Fallo A')).not.toBeInTheDocument();
    expect(screen.getByText(`${LIKE} ${advice('20 s')}`)).toBeInTheDocument();
    expect(screen.getAllByRole('button', { name: 'Cerrar aviso' })).toHaveLength(4);
  });

  it('con `key` explícita, un aviso de otro tipo sustituye al anterior (cambia de región viva)', () => {
    act(() => toast.error('No se pudo vaciar tu lista.', { key: 'vaciar' }));
    act(() => toast.success('Tu lista se ha vaciado.', { key: 'vaciar' }));

    expect(screen.queryByText('No se pudo vaciar tu lista.')).not.toBeInTheDocument();
    expect(screen.getByRole('status')).toHaveTextContent('Tu lista se ha vaciado.');
  });

  it('un aviso de la página no se sustituye en el sitio con un diálogo abierto: el nuevo nace dentro del diálogo', () => {
    failWith(writesLimited(44), LIKE);
    const dialog = document.createElement('div');
    document.body.append(dialog);
    act(() => toast.registerHost(dialog));

    failWith(writesLimited(31), LIKE);

    expect(dialog).toHaveTextContent(`${LIKE} ${advice('31 s')}`);
    expect(screen.queryByText(`${LIKE} ${advice('44 s')}`)).not.toBeInTheDocument();
    expect(screen.getAllByRole('button', { name: 'Cerrar aviso' })).toHaveLength(1);
    act(() => toast.registerHost(null));
    dialog.remove();
  });

  it('un aviso de éxito repetido (mismo texto) vuelve a durar sus 5 s completos', () => {
    show('success', 'Guardado');
    passTime(4000);
    show('success', 'Guardado');

    passTime(INFO_MS - 1);
    expect(screen.getByText('Guardado')).toBeInTheDocument();
    passTime(1);
    expect(screen.queryByText('Guardado')).not.toBeInTheDocument();
  });
});

/**
 * B4: cerrar con el teclado un aviso que tiene el foco no debe dejarlo en `<body>` (el botón pulsado desaparece).
 * Guía «persistent-toast-notifications»: al siguiente aviso de la pila o, si no queda ninguno, a donde estaba antes.
 */
describe('Foco al cerrar un aviso a mano', () => {
  /** Botón de la página desde el que se «entra» en la zona de avisos (como con Tab o F6). */
  function pageButton(): HTMLButtonElement {
    const button = document.createElement('button');
    button.textContent = 'Guardar';
    document.body.prepend(button);
    return button;
  }

  /** Lleva el foco de `from` a `to` como lo haría el navegador: con `relatedTarget` en el `focusin`. */
  function moveFocus(from: HTMLElement, to: HTMLElement) {
    to.focus();
    fireEvent.focusIn(to, { relatedTarget: from });
  }

  it('con más avisos en la pila, el foco pasa al «Cerrar aviso» del siguiente', () => {
    const origin = pageButton();
    origin.focus();
    show('error', 'Primer fallo');
    show('error', 'Segundo fallo');
    const [first, second] = screen.getAllByRole('button', { name: 'Cerrar aviso' });
    moveFocus(origin, first);

    fireEvent.click(first);

    expect(screen.queryByText('Primer fallo')).not.toBeInTheDocument();
    expect(second).toHaveFocus();
    origin.remove();
  });

  it('si era el último, el foco vuelve a donde estaba antes de entrar en los avisos', () => {
    const origin = pageButton();
    origin.focus();
    show('error', 'Ha fallado');
    const close = screen.getByRole('button', { name: 'Cerrar aviso' });
    moveFocus(origin, close);

    fireEvent.click(close);

    expect(screen.queryByText('Ha fallado')).not.toBeInTheDocument();
    expect(origin).toHaveFocus();
    origin.remove();
  });

  it('si ese elemento ya no está, va al contenido principal (`<main id="contenido">`)', () => {
    const main = document.createElement('main');
    main.id = 'contenido';
    main.tabIndex = -1;
    document.body.prepend(main);
    const origin = pageButton();
    show('error', 'Ha fallado');
    const close = screen.getByRole('button', { name: 'Cerrar aviso' });
    moveFocus(origin, close);
    origin.remove();

    fireEvent.click(close);

    expect(main).toHaveFocus();
    main.remove();
  });

  it('cerrar con el ratón un aviso SIN foco no mueve el foco de donde esté', () => {
    const origin = pageButton();
    origin.focus();
    show('info', 'Guardado');

    fireEvent.click(screen.getByRole('button', { name: 'Cerrar aviso' }));

    expect(origin).toHaveFocus();
    origin.remove();
  });
});
