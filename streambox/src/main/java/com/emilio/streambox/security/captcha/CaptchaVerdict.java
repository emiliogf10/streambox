package com.emilio.streambox.security.captcha;

/**
 * Resultado de comprobar un token de CAPTCHA.
 *
 * <p>
 * Son tres y no un {@code boolean} porque la respuesta al usuario es distinta:
 * con un token rechazado tiene que volver a hacer el reto (400
 * {@code CAPTCHA_INVALID}); si no se pudo preguntar a Cloudflare, el reto no
 * tiene la culpa y lo que toca es reintentar más tarde (503
 * {@code CAPTCHA_UNAVAILABLE}). En los dos casos se falla <b>cerrado</b>: ni
 * se crea la cuenta ni se comprueba la contraseña.
 * </p>
 */
public enum CaptchaVerdict {

    /** Cloudflare confirma el token (y coinciden el dominio y la acción). */
    VALID,

    /**
     * Token rechazado: vacío, demasiado largo, falso, caducado (dura 300 s),
     * ya usado (es de un solo uso), de otro dominio o de otro formulario.
     */
    INVALID,

    /**
     * No se ha podido comprobar: Cloudflare no responde a tiempo, devuelve un
     * error 5xx o una respuesta ilegible, o rechaza la propia petición del
     * servidor (clave secreta incorrecta: un fallo de configuración, no del
     * usuario).
     */
    UNAVAILABLE
}
