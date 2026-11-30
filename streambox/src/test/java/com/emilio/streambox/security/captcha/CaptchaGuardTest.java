package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import com.emilio.streambox.exception.CaptchaInvalidException;
import com.emilio.streambox.exception.CaptchaRequiredException;
import com.emilio.streambox.exception.CaptchaUnavailableException;

/**
 * Pruebas unitarias de {@link CaptchaGuard}: cómo se traduce cada resultado del
 * verificador y que sin token (o desactivado) no se llama al proveedor.
 */
class CaptchaGuardTest {

    private final CaptchaVerifier verifier = mock(CaptchaVerifier.class);

    private CaptchaGuard guard(boolean enabled) {
        CaptchaProperties properties = new CaptchaProperties(enabled,
                enabled ? "1x00000000000000000000AA" : null,
                enabled ? "1x0000000000000000000000000000000AA" : null,
                null, Duration.ofSeconds(3), Duration.ofSeconds(5), null, null);
        return new CaptchaGuard(properties, verifier);
    }

    @Test
    void sinTokenEsObligatorioYNoSeLlamaAlProveedor() {
        CaptchaGuard guard = guard(true);

        assertThatThrownBy(() -> guard.verifyRegistration(null, "10.0.0.1"))
                .isInstanceOf(CaptchaRequiredException.class);
        assertThatThrownBy(() -> guard.requireValid("  ", "10.0.0.1", CaptchaAction.LOGIN))
                .isInstanceOf(CaptchaRequiredException.class);
        verifyNoInteractions(verifier);
    }

    @Test
    void cadaResultadoTieneSuExcepcion() {
        CaptchaGuard guard = guard(true);
        when(verifier.verify(any(), any(), any()))
                .thenReturn(CaptchaVerdict.VALID, CaptchaVerdict.INVALID, CaptchaVerdict.UNAVAILABLE);

        assertThatCode(() -> guard.verifyRegistration("t", "10.0.0.1")).doesNotThrowAnyException();
        assertThatThrownBy(() -> guard.verifyRegistration("t", "10.0.0.1"))
                .isInstanceOf(CaptchaInvalidException.class);
        assertThatThrownBy(() -> guard.verifyRegistration("t", "10.0.0.1"))
                .isInstanceOf(CaptchaUnavailableException.class);
        verify(verifier, times(3)).verify("t", "10.0.0.1", CaptchaAction.REGISTER);
    }

    @Test
    void desactivadoNoPideNadaNiLlamaAlProveedor() {
        CaptchaGuard guard = guard(false);

        assertThatCode(() -> guard.verifyRegistration(null, "10.0.0.1")).doesNotThrowAnyException();
        assertThatCode(() -> guard.requireValid(null, "10.0.0.1", CaptchaAction.LOGIN)).doesNotThrowAnyException();
        verifyNoInteractions(verifier);
    }
}
