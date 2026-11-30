package com.emilio.streambox.security.captcha;

/**
 * Formulario en el que se resolvió el CAPTCHA.
 *
 * <p>
 * El widget de Turnstile admite un {@code action} (hasta 32 caracteres:
 * letras, números, {@code -} y {@code _}) que Cloudflare devuelve en
 * {@code siteverify}. El frontend debe pintar el widget del login con
 * {@code action="login"} y el del registro con {@code action="register"}: así
 * un token resuelto en un formulario no sirve en el otro (defensa en
 * profundidad; ver {@link TurnstileCaptchaVerifier}).
 * </p>
 */
public enum CaptchaAction {

    /** {@code POST /api/auth/login}. */
    LOGIN("login"),

    /** {@code POST /api/users} (registro). */
    REGISTER("register");

    private final String value;

    CaptchaAction(String value) {
        this.value = value;
    }

    /**
     * @return valor que el frontend pone en el {@code action} del widget y que
     *         Cloudflare devuelve en {@code siteverify}
     */
    public String value() {
        return value;
    }
}
