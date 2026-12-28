import { createContext, useCallback, useContext, useEffect, useMemo, useRef, useState } from 'react';
import type { ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { ToastViewport } from '../components/ToastViewport';
import { actionErrorMessage, getErrorMessage, isAbortError, rateLimitToastKey, ApiError } from '../lib/api';
import { isPageVisible } from '../hooks/usePageVisible';

/** Tipos de aviso. */
export type ToastType = 'success' | 'error' | 'info';

/** Un aviso en pantalla. */
export interface ToastItem {
  id: number;
  type: ToastType;
  message: string;
  /**
   * Cuántas veces se ha sustituido su texto en el sitio (0 o ausente: nunca).
   * `Toast` lo usa para volver a insertar el texto en la región viva (y que se
   * anuncie) sin desmontar el aviso entero (ver {@link ToastProvider}).
   */
  version?: number;
}

/** Opciones de un aviso. */
export interface ToastOptions {
  /**
   * Identifica «el mismo asunto»: un aviso nuevo con la misma clave sustituye al
   * que ya está en lugar de apilarse. Ejemplo: los 429 de las escrituras
   * personales (`rateLimitToastKey` de `lib/api.ts`), que comparten una espera.
   */
  key?: string;
}

/** API que expone {@link useToast}. */
interface ToastApi {
  /** Aviso de operación correcta. */
  success: (message: string, options?: ToastOptions) => void;
  /** Aviso de fallo. */
  error: (message: string, options?: ToastOptions) => void;
  /** Aviso neutro. */
  info: (message: string, options?: ToastOptions) => void;
  /**
   * Muestra como error el mensaje de un error capturado en un `catch`.
   * Ignora las cancelaciones y el 401 que ya cerró la sesión (ese aviso lo
   * da `AuthProvider` una sola vez).
   *
   * `fallback` dice qué no se ha podido hacer («No se pudo guardar tu
   * valoración.»). Se muestra tal cual si el error no viene de la API y, ante un
   * 429, va delante de la espera (`actionErrorMessage` de `lib/api.ts`): así un
   * límite de frecuencia nunca se queda en un «Demasiados intentos» sin contexto.
   * Por eso no debe acabar en «Inténtalo de nuevo».
   *
   * Un 429 se muestra con la clave de su límite (`rateLimitToastKey`): el aviso
   * de un 429 nuevo sustituye al anterior, aunque venga de otra acción, en vez
   * de dejar varias esperas que se contradicen.
   */
  errorFrom: (error: unknown, fallback?: string) => void;
  /**
   * Traslada la zona de avisos a `element` (o la devuelve a la página con `null`).
   * Lo usa `Modal`: un `<dialog>` modal vuelve inerte —y tapa— todo lo que hay
   * fuera de él, así que mientras está abierto los avisos tienen que vivir dentro.
   *
   * Solo se trasladan los avisos que nacen **con el diálogo ya abierto**. Los
   * anteriores (que ya se vieron y se anunciaron) se quedan en la página, detrás
   * del fondo, hasta que caducan: si se movieran dentro, el aviso de la acción
   * anterior taparía los botones del diálogo recién abierto (abajo a la
   * derecha, donde están «Cancelar» y «Guardar») durante sus 5 segundos. Pasaba
   * al añadir episodios seguidos: «Añadido» tapaba el «Añadir episodio» del siguiente.
   */
  registerHost: (element: HTMLElement | null) => void;
}

/** Máximo de avisos simultáneos; al superarlo se descarta el que lleva más tiempo sin cambiar. */
const MAX_TOASTS = 4;

/**
 * Un aviso en la cola interna del proveedor. `revealed` dice si ya se ha
 * pintado con la pestaña visible (ver {@link ToastProvider}); `key`, su clave
 * ({@link ToastOptions}); `stamp`, el orden de su última llegada o sustitución
 * (decide cuál se descarta al pasar de {@link MAX_TOASTS}).
 */
interface QueuedToast extends ToastItem {
  revealed: boolean;
  key?: string;
  stamp: number;
}

/**
 * Añade a la cola un aviso nuevo, o sustituye al que trata de lo mismo: la
 * misma `key` o, sin ella, el mismo tipo y texto. Función pura (la usa
 * `setToasts`) para poder razonar sobre ella sin React.
 *
 * **Sustitución en el sitio.** Si el aviso anterior es del mismo tipo, sigue en
 * el mismo contenedor (ver `hostFirstId`) y no hace falta esperar a que se vea la
 * pestaña, conserva su `id` (y por tanto su nodo y su botón «Cerrar aviso») y
 * solo cambia el texto y sube `version`. Así:
 * - **el foco no se pierde**: si estaba en su «Cerrar aviso», sigue ahí (al
 *   desmontar y montar otro, caía en `<body>`);
 * - **no roba el foco**: no se mueve nada;
 * - **se anuncia una vez**: `Toast` vuelve a insertar solo el texto en la región
 *   viva (clave `version`), y una inserción es un cambio que se anuncia.
 *
 * No se mueve al final de la pila: React movería su nodo, y mover un elemento
 * con el foco lo pierde. Para que no sea el primero en descartarse, el orden de
 * descarte va por `stamp` (última llegada), no por la posición.
 *
 * Si no se puede en el sitio (otro tipo, que va en otra región viva; un aviso de
 * la página mientras hay un diálogo abierto, que tiene que nacer dentro de él; o
 * uno ya visto cuando la pestaña está oculta, que se anunciaría a nadie), se
 * quita el anterior y se añade uno nuevo, como antes.
 *
 * @param current cola actual
 * @param incoming aviso que llega (con `id` y `stamp` nuevos)
 * @param hostFirstId primer `id` que pertenece al diálogo abierto, o `null` si no hay
 */
function enqueue(current: QueuedToast[], incoming: QueuedToast, hostFirstId: number | null): QueuedToast[] {
  const sameTopic = (t: QueuedToast) =>
    (incoming.key !== undefined && t.key === incoming.key) || (t.type === incoming.type && t.message === incoming.message);
  const previous = current.filter(sameTopic);
  const reusable = previous.find(
    (t) =>
      t.type === incoming.type &&
      (hostFirstId === null || t.id >= hostFirstId) &&
      (incoming.revealed || !t.revealed),
  );
  const next = reusable
    ? current
        .filter((t) => t === reusable || !previous.includes(t))
        .map((t) =>
          t === reusable
            ? {
                ...t,
                message: incoming.message,
                key: incoming.key ?? t.key,
                version: (t.version ?? 0) + 1,
                stamp: incoming.stamp,
                revealed: t.revealed || incoming.revealed,
              }
            : t,
        )
    : [...current.filter((t) => !previous.includes(t)), incoming];
  while (next.length > MAX_TOASTS) {
    const oldest = next.reduce((a, b) => (b.stamp < a.stamp ? b : a));
    next.splice(next.indexOf(oldest), 1);
  }
  return next;
}

const ToastContext = createContext<ToastApi | null>(null);

/**
 * Proveedor del sistema de avisos (toasts), implementado sin librerías.
 * Debe envolver a cualquier componente que use {@link useToast}.
 *
 * **Avisos que nacen con la pestaña oculta.** Se guardan, pero no se pintan
 * hasta que la pestaña vuelve a verse (`visibilitychange`). Caso real: con dos
 * pestañas abiertas se cierra la sesión en una; la otra, en segundo plano, recibe
 * la señal `session-changed` y avisa «Se ha cerrado la sesión en otra pestaña…».
 * Antes ese aviso se pintaba y caducaba a los 5 s sin que nadie lo viera. Al
 * esperar a que se vea se consiguen dos cosas:
 * - Su cuenta atrás (que vive en `Toast`, y empieza al montarse) no empieza hasta
 *   que alguien puede leerlo, así que dura sus segundos completos.
 * - Los lectores de pantalla lo anuncian al volver, cuando se inserta en la región
 *   `aria-live`: los cambios en una pestaña de fondo no se anuncian, y uno que ya
 *   estaba al volver tampoco (las regiones vivas solo anuncian cambios). Se anuncia
 *   una sola vez, porque solo se inserta una vez.
 *
 * Los avisos que ya estaban a la vista cuando la pestaña se oculta siguen
 * montados (no se vuelven a anunciar al volver) y solo pausan su cuenta atrás:
 * eso lo hace `Toast`.
 */
export function ToastProvider({ children }: { children: ReactNode }) {
  const [toasts, setToasts] = useState<QueuedToast[]>([]);
  const nextId = useRef(1);
  // Contenedor alternativo de los avisos (el interior de un modal abierto), si lo hay, y el id del primer
  // aviso que le corresponde: los de id menor ya existían al abrirse el diálogo y se quedan en la página.
  const [host, setHost] = useState<{ element: HTMLElement; firstId: number } | null>(null);
  // Copia de `host.firstId` para `push`, que es estable y no puede leer el estado de un render concreto.
  const hostFirstId = useRef<number | null>(null);

  const dismiss = useCallback((id: number) => {
    setToasts((current) => current.filter((t) => t.id !== id));
  }, []);

  const push = useCallback((type: ToastType, message: string, options?: ToastOptions) => {
    const id = nextId.current++;
    // Se mira la visibilidad en el momento de crearlo: la de un render anterior podría estar desfasada.
    const revealed = isPageVisible();
    // Un aviso del mismo asunto que otro que ya está (misma clave, o mismo tipo y texto) lo sustituye en vez de
    // apilarse: los errores ya no se cierran solos, y cuatro esperas distintas de un mismo límite («espera 44 s»,
    // «31 s»...) solo ocupaban la pantalla y la más antigua mentía. Ver `enqueue`.
    const incoming: QueuedToast = { id, type, message, key: options?.key, version: 0, stamp: id, revealed };
    const firstId = hostFirstId.current;
    setToasts((current) => enqueue(current, incoming, firstId));
  }, []);

  // Al volver a la pestaña se pintan los avisos que esperaban. Se marca cada uno como
  // «ya visto» (y no se filtra solo por la visibilidad actual) para que, si la pestaña
  // se vuelve a ocultar, los que ya se pintaron no se desmonten: al reaparecer se
  // anunciarían otra vez y su cuenta atrás empezaría de cero.
  useEffect(() => {
    const revealPending = () => {
      if (!isPageVisible()) return;
      setToasts((current) =>
        current.some((t) => !t.revealed) ? current.map((t) => (t.revealed ? t : { ...t, revealed: true })) : current,
      );
    };
    document.addEventListener('visibilitychange', revealPending);
    return () => document.removeEventListener('visibilitychange', revealPending);
  }, []);

  // El objeto de la API es estable (no cambia entre renders) para que usarlo
  // como dependencia de un efecto no lo dispare de nuevo.
  const api = useMemo<ToastApi>(
    () => ({
      success: (message, options) => push('success', message, options),
      error: (message, options) => push('error', message, options),
      info: (message, options) => push('info', message, options),
      errorFrom: (error, fallback) => {
        if (isAbortError(error)) return;
        if (error instanceof ApiError && error.sessionExpired) return;
        push('error', fallback === undefined ? getErrorMessage(error) : actionErrorMessage(error, fallback), {
          key: rateLimitToastKey(error),
        });
      },
      registerHost: (element) => {
        hostFirstId.current = element ? nextId.current : null;
        setHost(element ? { element, firstId: nextId.current } : null);
      },
    }),
    [push],
  );

  const shown = toasts.filter((t) => t.revealed);
  const inHost = host ? shown.filter((t) => t.id >= host.firstId) : [];
  const onPage = host ? shown.filter((t) => t.id < host.firstId) : shown;

  return (
    <ToastContext.Provider value={api}>
      {children}
      <ToastViewport toasts={onPage} onDismiss={dismiss} />
      {host && createPortal(<ToastViewport toasts={inHost} onDismiss={dismiss} inDialog />, host.element)}
    </ToastContext.Provider>
  );
}

/**
 * Acceso al sistema de avisos: `const toast = useToast(); toast.success('Hecho')`.
 *
 * @throws si se usa fuera de {@link ToastProvider}
 */
// oxlint-disable-next-line react/only-export-components -- patrón habitual: proveedor y hook comparten archivo
export function useToast(): ToastApi {
  const ctx = useContext(ToastContext);
  if (!ctx) throw new Error('useToast debe usarse dentro de <ToastProvider>.');
  return ctx;
}
