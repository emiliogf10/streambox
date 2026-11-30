/**
 * Carga del script de Cloudflare Turnstile (el CAPTCHA del registro y del login)
 * y sus tipos, sin ninguna dependencia de npm.
 *
 * **Por qué un cargador propio y no `<script>` en `index.html`.** El script es
 * de un tercero: solo debe descargarse donde hace falta (login y registro) y solo
 * si el servidor tiene el CAPTCHA activado (`GET /api/auth/captcha`). El resto de
 * la aplicación no lo descarga nunca, así que Cloudflare no ve cada página que se
 * visita y la portada no paga su peso.
 *
 * **Promesa única.** Varios widgets (o el doble montaje de `StrictMode`) que lo
 * pidan a la vez comparten la MISMA descarga: el `<script>` se inyecta una sola
 * vez. Si falla (red caída, bloqueador de contenido, tiempo agotado), se olvida
 * la promesa y se quita la etiqueta, para que «Reintentar» vuelva a probar desde
 * cero en lugar de quedarse con un error para siempre.
 *
 * **Sin `integrity` (SRI).** Cloudflare actualiza este archivo en el sitio (la URL
 * no lleva versión) y exige cargarlo tal cual: un hash fijo lo rompería en la
 * siguiente actualización. Lo acota la CSP de nginx, que solo abre
 * `https://challenges.cloudflare.com` en `script-src` y `frame-src`.
 */

/** Origen del script y del `<iframe>` del widget (el único que abre la CSP). */
export const TURNSTILE_ORIGIN = 'https://challenges.cloudflare.com';

/**
 * URL del script. `render=explicit`: el widget no se pinta solo al buscar
 * elementos `.cf-turnstile` en la página, sino cuando el componente llama a
 * `turnstile.render()` sobre su contenedor (React decide cuándo existe).
 */
export const TURNSTILE_SCRIPT_URL = `${TURNSTILE_ORIGIN}/turnstile/v0/api.js?render=explicit`;

/**
 * Tiempo máximo de la descarga del script. Un bloqueador suele cortarla al
 * momento (evento `error`), pero una red que se queda colgada no avisaría nunca:
 * sin este límite el formulario se quedaría en «Cargando…» sin salida.
 */
export const TURNSTILE_LOAD_TIMEOUT_MS = 15_000;

/**
 * Formulario en el que se resuelve el widget. El servidor comprueba que el token
 * se resolvió con la `action` de SU formulario: uno del login no vale para el
 * registro ni al revés.
 */
export type TurnstileAction = 'login' | 'register';

/** Opciones de `turnstile.render()` que usa la aplicación (subconjunto de las de Cloudflare). */
export interface TurnstileRenderOptions {
  sitekey: string;
  action?: TurnstileAction;
  /** Idioma de los textos del widget (`es`); sin él, el del navegador. */
  language?: string;
  theme?: 'auto' | 'light' | 'dark';
  /** `flexible`: ocupa el ancho del contenedor (mínimo 300 px). */
  size?: 'normal' | 'flexible' | 'compact';
  /**
   * Qué hacer cuando el token caduca (300 s sin usarlo): `auto` vuelve a
   * resolverlo solo y avisa con `expired-callback` y después con `callback`.
   */
  'refresh-expired'?: 'auto' | 'manual' | 'never';
  /**
   * `false`: no crea el `<input name="cf-turnstile-response">` oculto. El token
   * viaja en el cuerpo JSON (`captchaToken`), no en un formulario HTML.
   */
  'response-field'?: boolean;
  /** Token nuevo y válido (un solo uso). */
  callback?: (token: string) => void;
  /** El token ha caducado sin usarse. */
  'expired-callback'?: () => void;
  /** El desafío interactivo no se resolvió a tiempo. */
  'timeout-callback'?: () => void;
  /**
   * Error del widget (red, configuración, desafío fallido). Devolver `true` le
   * dice a Turnstile que ya se ha gestionado (no lo lanza ni lo escribe en la consola).
   */
  'error-callback'?: (errorCode: string) => boolean | void;
  /** El navegador no es compatible con Turnstile. */
  'unsupported-callback'?: () => void;
}

/** La parte de `window.turnstile` que usa la aplicación. */
export interface TurnstileApi {
  /** Pinta un widget dentro de `container` y devuelve su id (o `undefined` si no pudo). */
  render: (container: HTMLElement, options: TurnstileRenderOptions) => string | null | undefined;
  /** Descarta el token del widget y empieza un desafío nuevo. */
  reset: (widgetId: string) => void;
  /** Quita el widget del DOM y libera sus recursos. */
  remove: (widgetId: string) => void;
}

declare global {
  interface Window {
    /** Lo define el script de Turnstile al cargarse. */
    turnstile?: TurnstileApi;
  }
}

/** Descarga en curso o terminada; `null` = no empezada (o falló y se puede reintentar). */
let loading: Promise<TurnstileApi> | null = null;

/** Error de carga del script: lo distingue de cualquier otro fallo. */
export class TurnstileLoadError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'TurnstileLoadError';
  }
}

/**
 * Devuelve la API de Turnstile, descargando el script la primera vez.
 *
 * - Si `window.turnstile` ya existe, se usa sin inyectar nada.
 * - Si hay una descarga en curso, se espera a ESA (nunca dos `<script>`).
 * - Si falla, rechaza con {@link TurnstileLoadError} y deja todo listo para
 *   reintentar (sin etiqueta ni promesa colgadas).
 *
 * El `<script>` va sin `async`/`defer` en el atributo porque se inyecta por
 * código (ya es asíncrono) y se espera a su evento `load`, no a `turnstile.ready()`.
 */
export function loadTurnstile(): Promise<TurnstileApi> {
  if (window.turnstile) return Promise.resolve(window.turnstile);
  if (loading) return loading;

  const attempt = new Promise<TurnstileApi>((resolve, reject) => {
    const script = document.createElement('script');
    script.src = TURNSTILE_SCRIPT_URL;

    const fail = (message: string) => {
      cleanup();
      script.remove();
      if (loading === attempt) loading = null;
      reject(new TurnstileLoadError(message));
    };
    const onLoad = () => {
      cleanup();
      if (window.turnstile) resolve(window.turnstile);
      else fail('El script de Turnstile se ha cargado pero no ha definido window.turnstile.');
    };
    const onError = () => fail('No se ha podido descargar el script de Turnstile.');
    const timer = window.setTimeout(() => fail('La descarga del script de Turnstile ha tardado demasiado.'), TURNSTILE_LOAD_TIMEOUT_MS);
    function cleanup() {
      window.clearTimeout(timer);
      script.removeEventListener('load', onLoad);
      script.removeEventListener('error', onError);
    }

    script.addEventListener('load', onLoad);
    script.addEventListener('error', onError);
    document.head.append(script);
  });
  loading = attempt;
  return attempt;
}

/**
 * Olvida la descarga en curso o terminada. **Solo para los tests**: cada uno
 * empieza como si la página acabara de abrirse (en la aplicación, el script se
 * descarga como mucho una vez por carga de página).
 */
export function resetTurnstileLoaderForTests(): void {
  loading = null;
}
