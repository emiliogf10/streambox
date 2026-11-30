import { useEffect, useId, useImperativeHandle, useRef, useState } from 'react';
import type { RefObject } from 'react';
import { Button } from './Button';
import type { CaptchaState } from '../hooks/useCaptcha';
import { loadTurnstile } from '../lib/turnstile';
import type { TurnstileAction, TurnstileApi } from '../lib/turnstile';

/** Lo que el formulario puede pedirle al widget: empezar un desafío nuevo tras gastar el token. */
export interface TurnstileHandle {
  reset: () => void;
}

/**
 * Lo que el formulario puede pedirle al bloque «Verificación de seguridad»:
 * llevarle el foco cuando se pulsa el botón de envío y aún falta el token.
 */
export interface CaptchaFieldHandle {
  focus: () => void;
}

/** Título visible del bloque (también su nombre accesible). */
export const CAPTCHA_LABEL = 'Verificación de seguridad';
/** Mientras se descarga el script o se pide la configuración. */
export const CAPTCHA_LOADING_TEXT = 'Cargando la verificación de seguridad...';
/** Hay token: se puede enviar. */
export const CAPTCHA_SOLVED_TEXT = 'Verificación completada.';
/** El token caducó sin usarse (300 s) y Turnstile lo está renovando solo (`refresh-expired: 'auto'`). */
export const CAPTCHA_EXPIRED_TEXT = 'La verificación ha caducado y se está repitiendo sola. Espera unos segundos.';
/**
 * Pista del bloqueador de contenido, común a los fallos en los que suele ser la
 * causa: el script no carga, el `<iframe>` de Cloudflare no llega a responder
 * (el widget avisa con `error-callback` al cabo de ~40 s) o el desafío no
 * termina nunca. Es condicional («si usas…»), así que es verdad aunque la causa sea otra.
 */
const BLOCKER_HINT = 'si usas un bloqueador de contenido, permite challenges.cloudflare.com en esta página';
/** No se pudo descargar el script (red, bloqueador de contenido, tiempo agotado). */
export const CAPTCHA_LOAD_ERROR_TEXT =
  `No se ha podido cargar la verificación de seguridad. Comprueba tu conexión; ${BLOCKER_HINT}. ` +
  'Después, pulsa «Reintentar la verificación».';
/** El widget avisó de un error (desafío fallido, `<iframe>` bloqueado, navegador no compatible, clave mal configurada). */
export const CAPTCHA_WIDGET_ERROR_TEXT =
  `La verificación de seguridad no se ha podido completar. Si usas un bloqueador de contenido, permite ` +
  'challenges.cloudflare.com en esta página. Después, pulsa «Reintentar la verificación».';
/**
 * Pasan {@link CAPTCHA_SLOW_AFTER_MS} sin token. El widget puede seguir vivo (un
 * desafío con casilla, una red lenta) o no haber llegado nunca (un bloqueador
 * corta su `<iframe>` y el aviso de error tarda ~40 s): el texto vale para los
 * dos y ofrece el reintento sin quitar el hueco del widget, por si está ahí.
 */
export const CAPTCHA_SLOW_TEXT =
  'La verificación está tardando más de lo normal. Si ves una casilla, márcala. Si no aparece nada, pulsa ' +
  `«Reintentar la verificación» (antes, ${BLOCKER_HINT}).`;
/** El servidor pide CAPTCHA pero no se pudo saber con qué clave pintarlo (la configuración no llegó). */
export const CAPTCHA_CONFIG_ERROR_TEXT =
  'No se ha podido preparar la verificación de seguridad. Comprueba tu conexión y pulsa «Reintentar la verificación».';
/**
 * El servidor pide CAPTCHA pero su configuración dice que está desactivado (réplicas
 * configuradas de forma distinta, despliegue a medias). No es culpa de la conexión
 * y reintentar daría lo mismo, así que no hay botón: el formulario se puede enviar
 * (decide el servidor) y cada nuevo `CAPTCHA_REQUIRED` vuelve a pedir la configuración.
 */
export const CAPTCHA_UNAVAILABLE_TEXT =
  'La verificación de seguridad no está disponible ahora mismo. Inténtalo de nuevo más tarde.';
/** Texto del botón de reintento, el mismo en todos los fallos (los textos de arriba lo citan). */
export const CAPTCHA_RETRY_LABEL = 'Reintentar la verificación';

/**
 * Tiempo sin token tras el que la espera pasa a {@link CAPTCHA_SLOW_TEXT}. El
 * desafío no interactivo suele resolverse en 1–5 s; 15 s es el mismo margen que
 * la descarga del script (`TURNSTILE_LOAD_TIMEOUT_MS`).
 */
export const CAPTCHA_SLOW_AFTER_MS = 15_000;

/** En qué punto está el widget. */
type WidgetPhase = 'loading' | 'waiting' | 'slow' | 'solved' | 'expired' | 'load-error' | 'widget-error';

/** Widget pintado: la API con la que se pintó y su id (para `reset` y `remove`). */
interface RenderedWidget {
  api: TurnstileApi;
  id: string;
}

/**
 * Pinta el widget de Turnstile en `containerRef` cuando hay clave y lleva su
 * ciclo de vida: descarga del script, `render`, avisos de token, `reset` (vía
 * `widgetRef`) y `remove` al desmontarse o reintentar.
 *
 * Los textos del widget van en español (`language: 'es'`) y con el tema oscuro
 * de la aplicación. `size: 'flexible'` ocupa el ancho del formulario (mínimo
 * 300 px; a 375 px de pantalla el formulario mide 335).
 *
 * @returns la fase actual y `retry`, que lo vuelve a montar desde cero
 */
function useTurnstileWidget(
  containerRef: RefObject<HTMLDivElement | null>,
  siteKey: string | null,
  action: TurnstileAction,
  onTokenChange: (token: string | null) => void,
  widgetRef: RefObject<TurnstileHandle | null>,
) {
  const [phase, setPhase] = useState<WidgetPhase>('loading');
  /** Cada reintento lo incrementa: el efecto quita el widget y lo vuelve a pintar. */
  const [attempt, setAttempt] = useState(0);
  const rendered = useRef<RenderedWidget | null>(null);

  useImperativeHandle(
    widgetRef,
    () => ({
      reset() {
        const widget = rendered.current;
        if (!widget) return;
        setPhase('waiting');
        try {
          widget.api.reset(widget.id);
        } catch {
          // Un widget que ya no existe no se puede reiniciar: se ofrece montarlo de nuevo.
          setPhase('widget-error');
        }
      },
    }),
    [],
  );

  useEffect(() => {
    const container = containerRef.current;
    if (!siteKey || !container) return;
    let cancelled = false;
    loadTurnstile().then(
      (api) => {
        if (cancelled) return;
        // Antes de `render`: si el widget avisara al instante, su aviso no debe quedar pisado por este.
        setPhase('waiting');
        try {
          const id = api.render(container, {
            sitekey: siteKey,
            action,
            language: 'es',
            theme: 'dark',
            size: 'flexible',
            'refresh-expired': 'auto',
            'response-field': false,
            callback: (token) => {
              setPhase('solved');
              onTokenChange(token);
            },
            'expired-callback': () => {
              setPhase('expired');
              onTokenChange(null);
            },
            'timeout-callback': () => {
              setPhase('waiting');
              onTokenChange(null);
            },
            'error-callback': () => {
              setPhase('widget-error');
              onTokenChange(null);
              return true;
            },
            'unsupported-callback': () => {
              setPhase('widget-error');
              onTokenChange(null);
            },
          });
          if (id) rendered.current = { api, id };
          else setPhase('widget-error');
        } catch {
          setPhase('widget-error');
        }
      },
      () => {
        if (!cancelled) setPhase('load-error');
      },
    );
    return () => {
      cancelled = true;
      const widget = rendered.current;
      rendered.current = null;
      // El token de un widget que se va ya no debe enviarse.
      onTokenChange(null);
      if (!widget) return;
      try {
        widget.api.remove(widget.id);
      } catch {
        // Ya no estaba: nada que liberar.
      }
    };
  }, [containerRef, siteKey, action, attempt, onTokenChange]);

  // Espera sin token demasiado larga (también tras caducar: la renovación automática puede atascarse igual).
  // Cualquier cambio de fase (token, error, reintento) cancela el temporizador.
  useEffect(() => {
    if (phase !== 'waiting' && phase !== 'expired') return;
    const timer = window.setTimeout(() => setPhase('slow'), CAPTCHA_SLOW_AFTER_MS);
    return () => window.clearTimeout(timer);
  }, [phase]);

  const retry = () => {
    setPhase('loading');
    setAttempt((n) => n + 1);
  };
  return { phase, retry };
}

/** Propiedades de {@link CaptchaField}. */
interface CaptchaFieldProps {
  /** Estado de `useCaptcha` del formulario. */
  captcha: CaptchaState;
  /**
   * Qué hacer mientras falta el token, dicho para ESTE formulario («Para crear
   * la cuenta…», «Para iniciar sesión…»). Es lo que se lee al llevar el foco al
   * bloque cuando se pulsa el botón de envío antes de tiempo.
   */
  waitingText: string;
}

/**
 * Bloque «Verificación de seguridad» de los formularios públicos (registro y,
 * cuando el servidor lo pide, login): el widget de Cloudflare Turnstile con su
 * título visible y un texto de estado que dice en cada momento qué pasa
 * (cargando, qué hay que hacer, completada, caducada o el fallo y cómo salir).
 *
 * Sin CAPTCHA (`captcha.shown === false`) no pinta nada ni descarga el script.
 *
 * **Accesibilidad.**
 * - Es un grupo (`role="group"`) nombrado por su título, así el `<iframe>` de
 *   Cloudflare (que tiene su propio texto accesible) no aparece suelto, y
 *   descrito por su texto de estado (`aria-describedby`).
 * - El texto de estado es una región `role="status"` (cortés) que existe desde
 *   que aparece el bloque: los lectores anuncian «Verificación completada» o el
 *   fallo sin robar el foco. El botón de reintento va fuera de la región.
 * - **Pulsar el botón de envío antes de tener token** (con los campos ya bien)
 *   no envía nada y lleva el foco al grupo (`tabIndex={-1}`, enfocable solo por
 *   código; ver `holdForToken` en `useCaptcha`): el lector lee su nombre y su
 *   estado, que dice qué falta. El anillo sale con `:focus` y no solo con
 *   `:focus-visible`, porque tras un clic de ratón el navegador no pintaría el
 *   `focus-visible` de un foco movido por código, y quien usa ratón también
 *   necesita ver adónde ha ido. Por eso el botón de envío ya no lleva
 *   `aria-describedby` hacia este estado: está disponible y la explicación llega
 *   justo cuando hace falta, al pulsarlo, sin repetirse cada vez que se tabula por él.
 * - Al reintentar, el botón desaparece mientras carga: el foco pasa al grupo
 *   en lugar de caer al `<body>`.
 *
 * **Sin callejones sin salida.** Cualquier fallo (el script no carga, el widget
 * falla o tarda demasiado, la configuración no llegó) dice qué hacer y ofrece
 * «Reintentar la verificación». Si la configuración llegó y dice «desactivado»
 * mientras el servidor pide CAPTCHA, reintentar daría lo mismo: el texto lo dice
 * sin culpar a la conexión y el formulario se puede enviar (decide el servidor).
 */
export function CaptchaField(props: CaptchaFieldProps) {
  if (!props.captcha.shown) return null;
  return <CaptchaFieldContent {...props} />;
}

/** El bloque ya visible; ver {@link CaptchaField}. */
function CaptchaFieldContent({ captcha, waitingText }: CaptchaFieldProps) {
  const labelId = useId();
  const statusId = useId();
  const groupRef = useRef<HTMLDivElement>(null);
  const containerRef = useRef<HTMLDivElement>(null);
  // El formulario no toca el DOM del bloque: solo puede pedirle que se enfoque (cuando falta el token).
  useImperativeHandle(captcha.fieldRef, () => ({ focus: () => groupRef.current?.focus() }), []);
  const { phase, retry } = useTurnstileWidget(
    containerRef,
    captcha.siteKey,
    captcha.action,
    captcha.onTokenChange,
    captcha.widgetRef,
  );

  let status: string;
  let onRetry: (() => void) | null = null;
  if (captcha.siteKey === null) {
    switch (captcha.configState) {
      case 'disabled':
        status = CAPTCHA_UNAVAILABLE_TEXT;
        break;
      case 'error':
        status = CAPTCHA_CONFIG_ERROR_TEXT;
        onRetry = captcha.retryConfig;
        break;
      default:
        status = CAPTCHA_LOADING_TEXT;
    }
  } else {
    switch (phase) {
      case 'loading':
        status = CAPTCHA_LOADING_TEXT;
        break;
      case 'waiting':
        status = waitingText;
        break;
      case 'slow':
        status = CAPTCHA_SLOW_TEXT;
        onRetry = retry;
        break;
      case 'solved':
        status = CAPTCHA_SOLVED_TEXT;
        break;
      case 'expired':
        status = CAPTCHA_EXPIRED_TEXT;
        break;
      case 'load-error':
        status = CAPTCHA_LOAD_ERROR_TEXT;
        onRetry = retry;
        break;
      case 'widget-error':
        status = CAPTCHA_WIDGET_ERROR_TEXT;
        onRetry = retry;
        break;
    }
  }

  // El hueco del widget (65 px, su alto) se reserva mientras carga para que el botón no salte al aparecer.
  // Sin clave, sin script o con el widget en error no hay nada útil que enseñar ahí (con el `<iframe>`
  // bloqueado sería un hueco vacío): se pliega y queda el aviso con el reintento. Con el atributo `hidden`
  // (no una clase), que también entiende el árbol de accesibilidad.
  const showContainer = captcha.siteKey !== null && phase !== 'load-error' && phase !== 'widget-error';
  const retryAction = onRetry;

  // Aire del anillo de foco: `p-2` separa el anillo 8 px del título y del botón de reintento (sin él quedaba
  // a 2 px del texto y, a 375 px, casi encima del borde del botón, como un doble borde) y `-m-2` lo compensa,
  // así que ni el contenido ni los campos vecinos se mueven: el contenido sigue midiendo lo que el formulario
  // (335 px a 375 px, lo que necesita el widget `flexible`). Los 8 px de más a cada lado caen dentro del
  // `px-5` de `AuthLayout` y los de arriba y abajo dentro del `gap-4` del formulario, sin pisar nada.
  return (
    <div
      ref={groupRef}
      role="group"
      aria-labelledby={labelId}
      aria-describedby={statusId}
      tabIndex={-1}
      className="-m-2 flex flex-col gap-2 rounded-lg p-2 focus:outline-2 focus:outline-offset-2 focus:outline-accent"
    >
      <p id={labelId} className="text-sm font-medium text-white">
        {CAPTCHA_LABEL}
      </p>
      <div ref={containerRef} hidden={!showContainer} className="min-h-[65px]" />
      <p id={statusId} role="status" className="text-sm text-gray-300">
        {status}
      </p>
      {retryAction && (
        <Button
          variant="outline"
          className="w-full"
          onClick={() => {
            // El botón desaparece al reintentar: el foco va al grupo, no al `<body>`.
            groupRef.current?.focus();
            retryAction();
          }}
        >
          {CAPTCHA_RETRY_LABEL}
        </Button>
      )}
    </div>
  );
}
