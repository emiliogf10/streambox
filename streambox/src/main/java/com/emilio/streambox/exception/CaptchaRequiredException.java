package com.emilio.streambox.exception;

/**
 * La petición necesita un CAPTCHA y no trae token ({@code captchaToken}
 * ausente o vacío): 400 {@code CAPTCHA_REQUIRED}.
 *
 * <p>
 * Sale en el registro (siempre que el CAPTCHA esté activado) y en el login
 * cuando hay señales de ataque (ver {@code LoginCaptchaPolicy}). Es la señal
 * para que el frontend pinte el widget de Turnstile. No gasta ningún intento
 * de login ni llama a Cloudflare.
 * </p>
 */
public class CaptchaRequiredException extends RuntimeException {

    /** Mensaje único (en español, para mostrarlo tal cual). */
    public static final String MESSAGE = "Completa la verificación de seguridad para continuar.";

    /** Crea la excepción con el mensaje único. */
    public CaptchaRequiredException() {
        super(MESSAGE);
    }
}
