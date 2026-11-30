package com.emilio.streambox.security.captcha;

import org.springframework.stereotype.Component;

import com.emilio.streambox.exception.CaptchaInvalidException;
import com.emilio.streambox.exception.CaptchaRequiredException;
import com.emilio.streambox.exception.CaptchaUnavailableException;

/**
 * Exige un CAPTCHA válido y traduce el resultado a las excepciones que
 * convierte {@code GlobalExceptionHandler} en respuestas.
 *
 * <ul>
 * <li>Sin token (ausente o vacío): {@link CaptchaRequiredException}, 400
 * {@code CAPTCHA_REQUIRED}. No se llama a Cloudflare.</li>
 * <li>Token rechazado: {@link CaptchaInvalidException}, 400
 * {@code CAPTCHA_INVALID}.</li>
 * <li>No se pudo comprobar: {@link CaptchaUnavailableException}, 503
 * {@code CAPTCHA_UNAVAILABLE}.</li>
 * </ul>
 *
 * <p>
 * Quien lo llama debe hacerlo <b>antes</b> de cualquier trabajo que revele
 * algo o que cueste (consultas, BCrypt, correos) y <b>fuera de cualquier
 * transacción</b>: la llamada a Cloudflare puede tardar unos segundos y no
 * debe tener ocupada una conexión de la base de datos mientras tanto.
 * </p>
 */
@Component
public class CaptchaGuard {

    private final CaptchaProperties properties;

    private final CaptchaVerifier verifier;

    /**
     * @param properties configuración (si está activado)
     * @param verifier   verificador elegido por {@link CaptchaConfig}
     */
    public CaptchaGuard(CaptchaProperties properties, CaptchaVerifier verifier) {
        this.properties = properties;
        this.verifier = verifier;
    }

    /**
     * Registro: con el CAPTCHA activado, siempre exige un token válido.
     *
     * @param token    {@code captchaToken} del cuerpo, o {@code null}
     * @param remoteIp {@code getRemoteAddr()} de la petición
     * @throws CaptchaRequiredException    si falta el token
     * @throws CaptchaInvalidException     si Cloudflare lo rechaza
     * @throws CaptchaUnavailableException si no se pudo comprobar
     */
    public void verifyRegistration(String token, String remoteIp) {
        if (properties.enabled()) {
            requireValid(token, remoteIp, CaptchaAction.REGISTER);
        }
    }

    /**
     * Exige un token válido para la acción dada (con el CAPTCHA desactivado no
     * hace nada). El login lo llama solo cuando {@link LoginCaptchaPolicy}
     * decide que hace falta.
     *
     * @param token    token del widget, o {@code null}
     * @param remoteIp {@code getRemoteAddr()} de la petición
     * @param action   formulario
     * @throws CaptchaRequiredException    si falta el token
     * @throws CaptchaInvalidException     si Cloudflare lo rechaza
     * @throws CaptchaUnavailableException si no se pudo comprobar
     */
    public void requireValid(String token, String remoteIp, CaptchaAction action) {
        if (!properties.enabled()) {
            return;
        }
        if (token == null || token.isBlank()) {
            throw new CaptchaRequiredException();
        }
        CaptchaVerdict verdict = verifier.verify(token, remoteIp, action);
        switch (verdict) {
            case VALID -> {
                // Sigue la petición.
            }
            case INVALID -> throw new CaptchaInvalidException();
            case UNAVAILABLE -> throw new CaptchaUnavailableException();
            default -> throw new CaptchaUnavailableException();
        }
    }
}
