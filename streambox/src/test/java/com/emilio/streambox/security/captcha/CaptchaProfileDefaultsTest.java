package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

/**
 * Valor por defecto del CAPTCHA en cada perfil, leído de los archivos reales
 * (nombrados uno a uno: {@code application.properties} y
 * {@code application-prod.properties}).
 *
 * <p>
 * Protege la decisión de seguridad: en {@code prod} el CAPTCHA está activado
 * salvo que se desactive a propósito con {@code STREAMBOX_CAPTCHA_ENABLED=false}
 * (lo hace {@code docker-compose.yml}), y sin claves la aplicación no arranca;
 * en el resto de perfiles, desactivado. {@link CaptchaPropertiesTest} prueba el
 * registro de propiedades, pero no qué valor ponen los archivos.
 * </p>
 */
class CaptchaProfileDefaultsTest {

    private static final String PROPERTY = "streambox.captcha.enabled";

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(CaptchaProperties.class)
    static class PropertiesConfig {
    }

    /** Sin las variables de la máquina: una STREAMBOX_CAPTCHA_* del desarrollador no cuenta. */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(context -> {
                var sources = context.getEnvironment().getPropertySources();
                sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            })
            .withUserConfiguration(PropertiesConfig.class, CaptchaConfig.class);

    private static String valueIn(String file) throws IOException {
        return valueIn(file, PROPERTY);
    }

    private static String valueIn(String file, String property) throws IOException {
        Properties properties = new Properties();
        try (InputStream in = new ClassPathResource(file).getInputStream()) {
            properties.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        return properties.getProperty(property);
    }

    /**
     * Refuerzo de QA-CAP-2: el log de {@code DefaultRestClient} (que en DEBUG
     * escribe el cuerpo de cada petición) queda fijado a {@code INFO} en la
     * base, y {@code prod} no lo cambia. El arreglo principal (el formulario
     * de {@code siteverify} sin datos en su {@code toString()}) lo prueba
     * {@code TurnstileCaptchaVerifierQaTest}.
     */
    @Test
    void elLogDeDefaultRestClientQuedaFijadoAInfoEnTodosLosPerfiles() throws IOException {
        String logger = "logging.level.org.springframework.web.client.DefaultRestClient";
        assertThat(valueIn("application.properties", logger)).isEqualTo("INFO");
        assertThat(valueIn("application-prod.properties", logger)).isNull();
    }

    @Test
    void desactivadoPorDefectoEnLaBaseYActivadoPorDefectoEnProd() throws IOException {
        assertThat(valueIn("application.properties")).isEqualTo("${STREAMBOX_CAPTCHA_ENABLED:false}");
        assertThat(valueIn("application-prod.properties")).isEqualTo("${STREAMBOX_CAPTCHA_ENABLED:true}");
    }

    /** El valor de {@code prod} sin variable y sin claves: la aplicación no arranca. */
    @Test
    void enProdSinVariableNiClavesNoArranca() throws IOException {
        String prod = valueIn("application-prod.properties");
        runner.withPropertyValues(PROPERTY + "=" + prod).run(context ->
                assertThat(context).hasFailed()
                        .getFailure().hasStackTraceContaining(CaptchaProperties.MISSING_KEYS_MESSAGE));
    }

    /** {@code STREAMBOX_CAPTCHA_ENABLED=false} (lo que fija docker-compose.yml) lo desactiva en prod. */
    @Test
    void enProdConLaVariableAFalseArrancaSinCaptcha() throws IOException {
        String prod = valueIn("application-prod.properties");
        runner.withPropertyValues(PROPERTY + "=" + prod, "STREAMBOX_CAPTCHA_ENABLED=false").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(CaptchaVerifier.class)).isInstanceOf(DisabledCaptchaVerifier.class);
        });
    }
}
