package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.StandardEnvironment;

/**
 * Validación de {@link CaptchaProperties} y arranque de {@link CaptchaConfig}.
 *
 * <p>
 * Lo importante: activado sin las dos claves, la aplicación <b>no arranca</b>
 * (con un mensaje que dice qué variables faltan), y la clave secreta nunca
 * aparece en {@code toString()}.
 * </p>
 */
class CaptchaPropertiesTest {

    private static final String SITE = "1x00000000000000000000AA";
    private static final String SECRET = "1x0000000000000000000000000000000AA";

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(CaptchaProperties.class)
    static class PropertiesConfig {
    }

    /**
     * Sin las variables de entorno ni las propiedades del sistema de la
     * máquina: una STREAMBOX_CAPTCHA_* del desarrollador no debe cambiar el
     * resultado.
     */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(context -> {
                var sources = context.getEnvironment().getPropertySources();
                sources.remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                sources.remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
            })
            .withUserConfiguration(PropertiesConfig.class, CaptchaConfig.class);

    private static CaptchaProperties withKeys(boolean enabled, String site, String secret) {
        return new CaptchaProperties(enabled, site, secret, null, Duration.ofSeconds(3), Duration.ofSeconds(5),
                null, null);
    }

    // ------------------------------------------------------------------
    // Arranque
    // ------------------------------------------------------------------

    @Test
    void activadoSinClavesLaAplicacionNoArranca() {
        runner.withPropertyValues("streambox.captcha.enabled=true").run(context ->
                assertThat(context).hasFailed()
                        .getFailure().hasStackTraceContaining(CaptchaProperties.MISSING_KEYS_MESSAGE));
    }

    @Test
    void activadoSinLaClaveSecretaLaAplicacionNoArranca() {
        runner.withPropertyValues("streambox.captcha.enabled=true", "streambox.captcha.site-key=" + SITE)
                .run(context -> assertThat(context).hasFailed()
                        .getFailure().hasStackTraceContaining("STREAMBOX_CAPTCHA_SECRET_KEY"));
    }

    /** Como deja docker-compose.yml una variable sin valor: «KEY=» cuenta como ausente. */
    @Test
    void activadoConLasClavesVaciasLaAplicacionNoArranca() {
        runner.withPropertyValues("streambox.captcha.enabled=true", "streambox.captcha.site-key=",
                "streambox.captcha.secret-key=  ").run(context -> assertThat(context).hasFailed());
    }

    @Test
    void activadoConClavesUsaTurnstile() {
        runner.withPropertyValues("streambox.captcha.enabled=true", "streambox.captcha.site-key=" + SITE,
                "streambox.captcha.secret-key=" + SECRET,
                "streambox.captcha.allowed-hostnames=streambox.example.com, Otro.Example.com")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(CaptchaVerifier.class)).isInstanceOf(TurnstileCaptchaVerifier.class);
                    CaptchaProperties properties = context.getBean(CaptchaProperties.class);
                    assertThat(properties.allowedHostnames())
                            .containsExactly("streambox.example.com", "otro.example.com");
                    assertThat(properties.login().accountFailures()).isEqualTo(3);
                    assertThat(properties.login().ipFailures()).isEqualTo(10);
                    assertThat(properties.login().globalFailures()).isEqualTo(100);
                    assertThat(properties.login().window()).isEqualTo(Duration.ofMinutes(15));
                });
    }

    @Test
    void desactivadoPorDefectoYSinClavesArrancaConElVerificadorDesactivado() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(CaptchaProperties.class).enabled()).isFalse();
            assertThat(context.getBean(CaptchaVerifier.class)).isInstanceOf(DisabledCaptchaVerifier.class);
        });
    }

    // ------------------------------------------------------------------
    // Validaciones del registro
    // ------------------------------------------------------------------

    @Test
    void elToStringNoLlevaLaClaveSecreta() {
        CaptchaProperties properties = withKeys(true, SITE, SECRET);

        assertThat(properties.toString()).doesNotContain(SECRET).contains("******").contains(SITE);
    }

    @Test
    void unMarcadorSinResolverCuentaComoClaveAusente() {
        assertThatThrownBy(() -> withKeys(true, SITE, "${STREAMBOX_CAPTCHA_SECRET_KEY}"))
                .hasMessage(CaptchaProperties.MISSING_KEYS_MESSAGE);
    }

    @ParameterizedTest
    @ValueSource(strings = { "con espacio", "\"comillas\"", "salto\nde-linea" })
    void unaClaveDeSitioMalCopiadaNoArranca(String siteKey) {
        assertThatThrownBy(() -> withKeys(true, siteKey, SECRET))
                .hasMessage(CaptchaProperties.INVALID_SITE_KEY_MESSAGE);
    }

    @ParameterizedTest
    @ValueSource(strings = { "http://challenges.cloudflare.com/turnstile/v0/siteverify", "ftp://x.test/",
            "https:///sin-host" })
    void laUrlDeVerificacionDebeSerHttps(String url) {
        assertThatThrownBy(() -> new CaptchaProperties(true, SITE, SECRET, URI.create(url),
                Duration.ofSeconds(3), Duration.ofSeconds(5), null, null))
                .hasMessage(CaptchaProperties.INSECURE_VERIFY_URL_MESSAGE);
    }

    @Test
    void enLoopbackSeAdmiteHttpParaLosTests() {
        assertThat(new CaptchaProperties(true, SITE, SECRET, URI.create("http://127.0.0.1:9999/siteverify"),
                Duration.ofSeconds(3), Duration.ofSeconds(5), null, null).verifyUrl().getPort()).isEqualTo(9999);
    }

    @Test
    void losTiemposDeEsperaDebenSerCortosYPositivos() {
        for (Duration bad : Arrays.asList(Duration.ZERO, Duration.ofSeconds(-1), Duration.ofSeconds(11), null)) {
            assertThatThrownBy(() -> new CaptchaProperties(true, SITE, SECRET, null, bad, Duration.ofSeconds(5),
                    null, null)).hasMessage(CaptchaProperties.INVALID_TIMEOUT_MESSAGE);
            assertThatThrownBy(() -> new CaptchaProperties(true, SITE, SECRET, null, Duration.ofSeconds(3), bad,
                    null, null)).hasMessage(CaptchaProperties.INVALID_TIMEOUT_MESSAGE);
        }
    }

    @Test
    void losUmbralesDelLoginDebenSerPositivos() {
        assertThatThrownBy(() -> new CaptchaProperties.Login(0, 10, 100, Duration.ofMinutes(15)))
                .hasMessage(CaptchaProperties.Login.INVALID_LOGIN_MESSAGE);
        assertThatThrownBy(() -> new CaptchaProperties.Login(3, 0, 100, Duration.ofMinutes(15)))
                .hasMessage(CaptchaProperties.Login.INVALID_LOGIN_MESSAGE);
        assertThatThrownBy(() -> new CaptchaProperties.Login(3, 10, -1, Duration.ofMinutes(15)))
                .hasMessage(CaptchaProperties.Login.INVALID_LOGIN_MESSAGE);
        assertThatThrownBy(() -> new CaptchaProperties.Login(3, 10, 100, Duration.ZERO))
                .hasMessage(CaptchaProperties.Login.INVALID_LOGIN_MESSAGE);
    }

    @Test
    void losDominiosSeNormalizanYSeDescartanLosVacios() {
        CaptchaProperties properties = new CaptchaProperties(true, SITE, SECRET, null, Duration.ofSeconds(3),
                Duration.ofSeconds(5), Arrays.asList(" StreamBox.Example.com ", "", null, "streambox.example.com"),
                null);

        assertThat(properties.allowedHostnames()).isEqualTo(List.of("streambox.example.com"));
    }
}
