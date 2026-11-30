package com.emilio.streambox.security.captcha;

/**
 * Comprueba un token de CAPTCHA con el proveedor.
 *
 * <p>
 * Es una interfaz (excepción a la regla de servicios sin interfaz del
 * proyecto) por dos motivos: hay dos implementaciones reales que se eligen por
 * configuración ({@link TurnstileCaptchaVerifier} y
 * {@link DisabledCaptchaVerifier}; ver {@link CaptchaConfig}), y los tests de
 * integración la sustituyen por un doble para no llamar nunca a Cloudflare.
 * Cambiar de proveedor (hCaptcha, reCAPTCHA...) sería otra implementación.
 * </p>
 *
 * <p>
 * Las implementaciones no lanzan excepciones por fallos del proveedor (red,
 * tiempo de espera, 5xx): devuelven {@link CaptchaVerdict#UNAVAILABLE}. Nunca
 * escriben en el log el token ni la clave secreta.
 * </p>
 */
public interface CaptchaVerifier {

    /**
     * Comprueba el token.
     *
     * @param token    token que generó el widget en el navegador (puede ser
     *                 {@code null} o estar vacío: entonces es
     *                 {@link CaptchaVerdict#INVALID} sin llamar al proveedor)
     * @param remoteIp IP del cliente ({@code getRemoteAddr()}), que se envía
     *                 al proveedor como señal adicional; puede ser {@code null}
     * @param action   formulario en el que debe haberse resuelto
     * @return el resultado; nunca {@code null}
     */
    CaptchaVerdict verify(String token, String remoteIp, CaptchaAction action);
}
