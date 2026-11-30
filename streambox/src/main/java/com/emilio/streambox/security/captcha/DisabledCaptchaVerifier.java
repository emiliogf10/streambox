package com.emilio.streambox.security.captcha;

/**
 * Verificador del CAPTCHA desactivado ({@code streambox.captcha.enabled=false}).
 *
 * <p>
 * Da por bueno cualquier token sin llamar a nadie. En la práctica no llega a
 * usarse: con el CAPTCHA desactivado, {@link CaptchaGuard} y
 * {@link LoginCaptchaPolicy} no piden ningún token. Existe para que siempre
 * haya un {@link CaptchaVerifier} que inyectar y para que, si algún día se
 * llamara por error, el resultado coincida con la configuración («sin CAPTCHA»)
 * en lugar de bloquear el login y el registro de todo el mundo.
 * </p>
 */
public final class DisabledCaptchaVerifier implements CaptchaVerifier {

    /**
     * @return siempre {@link CaptchaVerdict#VALID}
     */
    @Override
    public CaptchaVerdict verify(String token, String remoteIp, CaptchaAction action) {
        return CaptchaVerdict.VALID;
    }
}
