package com.emilio.streambox.exception;

/**
 * No se ha podido comprobar el CAPTCHA con Cloudflare (tiempo de espera, red,
 * 5xx o un fallo de configuración del servidor): 503 {@code CAPTCHA_UNAVAILABLE}.
 *
 * <p>
 * Se falla <b>cerrado</b>: ni se crea la cuenta ni se comprueba la contraseña.
 * El mensaje es fijo y nunca lleva el de la excepción original (que podría
 * incluir datos de la petición). El motivo real queda en un WARN del log, sin
 * el token ni la clave secreta (ver {@code TurnstileCaptchaVerifier}).
 * </p>
 */
public class CaptchaUnavailableException extends RuntimeException {

    /** Mensaje único (en español, para mostrarlo tal cual). */
    public static final String MESSAGE =
            "No se ha podido completar la verificación de seguridad. Inténtalo de nuevo en unos minutos.";

    /** Crea la excepción con el mensaje único. */
    public CaptchaUnavailableException() {
        super(MESSAGE);
    }
}
