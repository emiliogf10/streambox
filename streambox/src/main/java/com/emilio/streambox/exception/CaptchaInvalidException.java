package com.emilio.streambox.exception;

/**
 * El token del CAPTCHA no vale: 400 {@code CAPTCHA_INVALID}.
 *
 * <p>
 * Falso, caducado (Turnstile da 300 s), ya usado (es de un solo uso),
 * demasiado largo, o resuelto en otro dominio o en otro formulario. Un único
 * mensaje para todos los casos: el usuario tiene que hacer lo mismo en todos
 * (volver a resolver el reto) y distinguirlos solo ayudaría a quien fabrica
 * tokens. No gasta ningún intento de login.
 * </p>
 */
public class CaptchaInvalidException extends RuntimeException {

    /** Mensaje único (en español, para mostrarlo tal cual). */
    public static final String MESSAGE =
            "La verificación de seguridad no es válida o ha caducado. Vuelve a hacerla.";

    /** Crea la excepción con el mensaje único. */
    public CaptchaInvalidException() {
        super(MESSAGE);
    }
}
