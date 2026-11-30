import { useCallback, useRef, useState } from 'react';
import type { RefObject } from 'react';
import { useQuery } from '@tanstack/react-query';
import type { CaptchaFieldHandle, TurnstileHandle } from '../components/TurnstileWidget';
import { ApiError, apiFetch } from '../lib/api';
import { queryKeys } from '../lib/queryKeys';
import type { TurnstileAction } from '../lib/turnstile';
import type { CaptchaConfig } from '../lib/types';

/**
 * Configuración pública del CAPTCHA (`GET /api/auth/captcha`, público y sin
 * cabecera CSRF). No cambia sin reiniciar el servidor: se guarda para siempre en
 * la caché (`staleTime`/`gcTime` infinitos) y no se vuelve a pedir al volver a la
 * pestaña. Si la carga falla, la pantalla sigue funcionando como sin CAPTCHA y
 * vuelve a pedirla cuando el servidor conteste `CAPTCHA_REQUIRED` (ver {@link useCaptcha}).
 */
export function useCaptchaConfig() {
  return useQuery({
    queryKey: queryKeys.captcha.config,
    queryFn: ({ signal }) => apiFetch<CaptchaConfig>('/auth/captcha', { public: true, signal }),
    staleTime: Infinity,
    gcTime: Infinity,
    refetchOnWindowFocus: false,
  });
}

/** Los tres errores del CAPTCHA que devuelve el servidor (por `code`, nunca por el texto). */
export type CaptchaErrorKind =
  /** 400 `CAPTCHA_REQUIRED`: no iba token (o iba vacío). No ha gastado nada. */
  | 'required'
  /** 400 `CAPTCHA_INVALID`: token falso, caducado, ya usado, de otro dominio u otro formulario. */
  | 'invalid'
  /** 503 `CAPTCHA_UNAVAILABLE`: Cloudflare no responde o la configuración del servidor falla. */
  | 'unavailable';

/**
 * Qué error del CAPTCHA es `error`, o `null` si no es ninguno. Se decide por el
 * `code` estable del contrato, nunca por el texto del mensaje.
 *
 * @param error lo capturado al enviar el formulario
 */
export function captchaErrorKind(error: unknown): CaptchaErrorKind | null {
  if (!(error instanceof ApiError)) return null;
  switch (error.code) {
    case 'CAPTCHA_REQUIRED':
      return 'required';
    case 'CAPTCHA_INVALID':
      return 'invalid';
    case 'CAPTCHA_UNAVAILABLE':
      return 'unavailable';
    default:
      return null;
  }
}

/**
 * Qué aviso de formulario corresponde a un error del CAPTCHA: los tres del
 * servidor ({@link CaptchaErrorKind}) más `required-no-widget`, que es un
 * `CAPTCHA_REQUIRED` cuando la configuración ya ha llegado y dice que el CAPTCHA
 * está desactivado (o no trae clave). Pasa con réplicas configuradas de forma
 * distinta o con un despliegue a medias: el servidor pide una verificación que
 * esta pantalla no puede pintar, así que el aviso no puede decir «complétala».
 */
export type CaptchaErrorOutcome = CaptchaErrorKind | 'required-no-widget';

/**
 * En qué punto está la configuración, vista desde el bloque «Verificación de
 * seguridad» (solo importa cuando el bloque se enseña):
 * - `ready`: hay clave; el widget se puede pintar.
 * - `loading`: se está pidiendo (primera carga o reintento).
 * - `error`: no llegó (red caída, 5xx, sin conexión): tiene sentido «Comprueba tu conexión» y reintentar.
 * - `disabled`: llegó y dice `enabled: false` (o no trae clave): no hay widget
 *   posible y reintentar daría lo mismo; el formulario se envía y decide el servidor.
 */
export type CaptchaConfigState = 'ready' | 'loading' | 'error' | 'disabled';

/** Opciones de {@link useCaptcha}. */
interface UseCaptchaOptions {
  /** Formulario del widget: el servidor rechaza un token resuelto para el otro. */
  action: TurnstileAction;
  /**
   * `true` en el registro: con el CAPTCHA activado se exige SIEMPRE, así que el
   * widget sale desde el principio. `false` en el login: solo aparece cuando el
   * servidor lo pide (`CAPTCHA_REQUIRED`), porque depende de los fallos de la
   * cuenta, de la IP y del tráfico global, y el cliente no puede predecirlo.
   */
  requiredFromStart: boolean;
}

/** Estado del CAPTCHA de un formulario; ver {@link useCaptcha}. */
export interface CaptchaState {
  action: TurnstileAction;
  /** Si el formulario debe enseñar la «Verificación de seguridad». */
  shown: boolean;
  /** Clave pública del widget, o `null` si no se conoce (cargando, fallo o desactivado). */
  siteKey: string | null;
  /** En qué punto está la configuración (ver {@link CaptchaConfigState}). */
  configState: CaptchaConfigState;
  /** Token listo para enviar (un solo uso), o `null`. */
  token: string | null;
  /** Recibe cada cambio de token del widget (`null` al caducar, fallar o reiniciarse). */
  onTokenChange: (token: string | null) => void;
  /** `ref` del widget, para reiniciarlo tras gastar el token. */
  widgetRef: RefObject<TurnstileHandle | null>;
  /** `ref` del bloque «Verificación de seguridad», para llevarle el foco cuando falta el token. */
  fieldRef: RefObject<CaptchaFieldHandle | null>;
  /** Vuelve a pedir la configuración (si no llegó). */
  retryConfig: () => void;
  /**
   * Se llama al enviar, DESPUÉS de validar los campos. Si el envío tiene que
   * esperar al token (hay widget y aún no lo ha dado), lleva el foco al bloque
   * «Verificación de seguridad», cuyo estado dice qué falta, y devuelve `true`:
   * el formulario no envía nada. Si no, devuelve `false` y se envía.
   */
  holdForToken: () => boolean;
  /**
   * Tras CADA envío que llevaba token, salga lo que salga: el token ya no vale
   * (un solo uso), así que se olvida y el widget empieza un desafío nuevo.
   */
  consumeToken: () => void;
  /**
   * Interpreta el error de un envío: si es del CAPTCHA, ajusta el estado (el
   * login pasa a mostrar el widget; una configuración sin clave se vuelve a
   * pedir) y devuelve qué aviso corresponde; si no, `null`.
   */
  handleError: (error: unknown) => CaptchaErrorOutcome | null;
}

/**
 * CAPTCHA (Cloudflare Turnstile) de un formulario público: configuración,
 * cuándo mostrarlo, el token y qué hacer con los errores del servidor.
 *
 * **Sin CAPTCHA activado (`enabled: false`) no cambia nada**: `shown` es `false`,
 * no se descarga el script y el formulario funciona exactamente como antes.
 *
 * **El botón de envío nunca se bloquea por el CAPTCHA** (pauta de formularios:
 * no desactivar el envío para impedirlo, sino dejar pulsar y señalar qué falta).
 * Al pulsar, el formulario valida sus campos y enseña sus errores; después
 * pregunta a {@link CaptchaState.holdForToken}: si falta el token y hay un widget
 * que puede darlo, no se envía y el foco va al bloque, que dice qué pasa.
 *
 * **Sin clave con la que pintar el widget, se envía igual y decide el servidor.**
 * Vale para la configuración que no llega (red caída, servidor arrancando) y para
 * la que dice «desactivado» mientras el servidor pide CAPTCHA: bloquear el botón
 * sería un callejón sin salida, porque ningún token podría llegar. Un
 * `CAPTCHA_REQUIRED` no gasta nada (ni intentos de login ni token): se vuelve a
 * pedir la configuración y, si ahora trae clave, se muestra el widget.
 *
 * @param options formulario y si el CAPTCHA se exige desde el principio
 */
export function useCaptcha({ action, requiredFromStart }: UseCaptchaOptions): CaptchaState {
  const config = useCaptchaConfig();
  /** El servidor ya ha pedido CAPTCHA en esta pantalla: desde entonces se muestra siempre. */
  const [serverRequired, setServerRequired] = useState(false);
  const [token, setToken] = useState<string | null>(null);
  const widgetRef = useRef<TurnstileHandle | null>(null);
  const fieldRef = useRef<CaptchaFieldHandle | null>(null);
  const { refetch } = config;
  /**
   * Última configuración recibida. Hace falta porque `AuthProvider` vacía la
   * caché en cada cambio de sesión (también al descubrir que no hay ninguna, o
   * cuando otra pestaña entra o sale): sin esta copia, la configuración
   * desaparecería un instante mientras se vuelve a pedir, el widget se quitaría
   * y se volvería a pintar, y el token ya resuelto se perdería. La configuración
   * no cambia sin reiniciar el servidor, así que la copia sigue siendo verdad.
   * (Patrón de React «guardar un valor del render anterior»: `setState` durante
   * el render, solo cuando cambia.)
   */
  const [lastConfig, setLastConfig] = useState<CaptchaConfig | undefined>(undefined);
  if (config.data !== undefined && config.data !== lastConfig) setLastConfig(config.data);
  const known = config.data ?? lastConfig;

  const enabled = known?.enabled === true;
  const siteKey = enabled ? (known?.siteKey ?? null) : null;
  const shown = (requiredFromStart && enabled) || serverRequired;

  // Una petición que falla (o que espera a que vuelva la red) es `error` aunque quede una respuesta anterior:
  // la causa probable es la conexión. Solo una respuesta que llegó bien y dice «desactivado» es `disabled`.
  let configState: CaptchaConfigState;
  if (siteKey !== null) configState = 'ready';
  else if (config.isFetching) configState = 'loading';
  else if (known !== undefined && !config.isError) configState = 'disabled';
  else configState = 'error';

  /** Hay un widget que puede dar el token y aún no lo ha dado: el envío espera. */
  const awaitingToken = shown && siteKey !== null && token === null;

  const retryConfig = useCallback(() => {
    void refetch();
  }, [refetch]);

  const holdForToken = useCallback(() => {
    if (!awaitingToken) return false;
    fieldRef.current?.focus();
    return true;
  }, [awaitingToken]);

  const consumeToken = useCallback(() => {
    setToken(null);
    widgetRef.current?.reset();
  }, []);

  const handleError = useCallback(
    (error: unknown): CaptchaErrorOutcome | null => {
      const kind = captchaErrorKind(error);
      if (kind === 'required' || kind === 'invalid') {
        setServerRequired(true);
        // Sin clave no hay widget que pintar: se vuelve a pedir la configuración (otra réplica, o la red ya ha vuelto).
        if (siteKey === null) void refetch();
      }
      // Lo que se sabe AHORA: llegó y dice «desactivado». Si la nueva petición trae clave, el bloque de abajo
      // lo dirá; el aviso del formulario no puede prometer un widget que ahora mismo no hay.
      if (kind === 'required' && configState === 'disabled') return 'required-no-widget';
      return kind;
    },
    [siteKey, configState, refetch],
  );

  return {
    action,
    shown,
    siteKey,
    configState,
    token,
    onTokenChange: setToken,
    widgetRef,
    fieldRef,
    retryConfig,
    holdForToken,
    consumeToken,
    handleError,
  };
}

