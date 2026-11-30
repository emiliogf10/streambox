package com.emilio.streambox.security.captcha;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Elige el {@link CaptchaVerifier} según {@code streambox.captcha.enabled}.
 *
 * <p>
 * Un único {@code @Bean} con un {@code if} (y no dos con
 * {@code @ConditionalOnProperty}) para que la decisión salga de
 * {@link CaptchaProperties} ya validada: si está activado sin claves, la
 * aplicación ya ha fallado al arrancar antes de llegar aquí.
 * </p>
 */
@Configuration(proxyBeanMethods = false)
public class CaptchaConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(CaptchaConfig.class);

    /**
     * @param properties configuración validada
     * @return Turnstile si está activado; si no, el verificador desactivado
     */
    @Bean
    public CaptchaVerifier captchaVerifier(CaptchaProperties properties) {
        if (!properties.enabled()) {
            LOGGER.info("CAPTCHA (Cloudflare Turnstile) desactivado: el registro y el login no lo piden");
            return new DisabledCaptchaVerifier();
        }
        if (properties.allowedHostnames().isEmpty()) {
            LOGGER.warn("CAPTCHA activado sin streambox.captcha.allowed-hostnames: no se comprueba en qué "
                    + "dominio se resolvió el reto. En producción, fija el dominio de la web");
        }
        LOGGER.info("CAPTCHA (Cloudflare Turnstile) activado en el registro y, tras varios fallos, en el login");
        return new TurnstileCaptchaVerifier(properties, TurnstileCaptchaVerifier.restClientBuilder(properties));
    }
}
