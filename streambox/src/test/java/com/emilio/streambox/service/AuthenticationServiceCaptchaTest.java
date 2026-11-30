package com.emilio.streambox.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.emilio.streambox.exception.CaptchaInvalidException;
import com.emilio.streambox.exception.CaptchaRequiredException;
import com.emilio.streambox.exception.InvalidCredentialsException;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.JwtService;
import com.emilio.streambox.security.captcha.CaptchaAction;
import com.emilio.streambox.security.captcha.CaptchaGuard;
import com.emilio.streambox.security.captcha.LoginCaptchaPolicy;
import com.emilio.streambox.security.device.DeviceCookieService;
import com.emilio.streambox.security.ratelimit.LoginAttemptService;
import com.emilio.streambox.security.ratelimit.LoginAttemptService.LoginAttempt;
import com.emilio.streambox.security.ratelimit.SlidingWindowCounter.Reservation;
import com.emilio.streambox.security.refresh.RefreshTokenService;

/**
 * Orden del CAPTCHA dentro de {@link AuthenticationService#login}: cuando hace
 * falta, se comprueba <b>antes</b> de reservar el intento y de BCrypt, así que
 * un token que falta o no vale ni gasta intento ni compara la contraseña; y
 * cada fallo de contraseña se anota en las señales del CAPTCHA.
 */
class AuthenticationServiceCaptchaTest {

    private static final String EMAIL = "ana@test.com";
    private static final String IP = "10.0.0.1";

    private UserRepository userRepository;
    private PasswordEncoder passwordEncoder;
    private LoginAttemptService loginAttemptService;
    private LoginCaptchaPolicy policy;
    private CaptchaGuard guard;
    private AuthenticationService service;

    @BeforeEach
    void setUp() {
        userRepository = mock(UserRepository.class);
        passwordEncoder = mock(PasswordEncoder.class);
        loginAttemptService = mock(LoginAttemptService.class);
        policy = mock(LoginCaptchaPolicy.class);
        guard = mock(CaptchaGuard.class);
        DeviceCookieService deviceCookieService = mock(DeviceCookieService.class);
        when(passwordEncoder.encode(any())).thenReturn("hash-falso");
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.empty());
        when(deviceCookieService.deviceIdForAny(any(), any())).thenReturn(Optional.empty());
        service = new AuthenticationService(userRepository, passwordEncoder, loginAttemptService,
                mock(JwtService.class), mock(RefreshTokenService.class), deviceCookieService, policy, guard);
    }

    @Test
    void sinTokenCuandoHaceFaltaNoSeReservaIntentoNiSeCompruebaLaContrasena() {
        when(policy.isRequired(EMAIL, IP, null)).thenReturn(true);
        doThrow(new CaptchaRequiredException())
                .when(guard).requireValid(null, IP, CaptchaAction.LOGIN);

        assertThatThrownBy(() -> service.login(" Ana@Test.com ", "mal", IP, null, null))
                .isInstanceOf(CaptchaRequiredException.class);

        verify(loginAttemptService, never()).reserveAttempt(anyString(), any(), any());
        verify(passwordEncoder, never()).matches(any(), any());
        verify(policy, never()).recordFailure(any());
    }

    @Test
    void conTokenInvalidoTampocoSeLlegaABcrypt() {
        when(policy.isRequired(EMAIL, IP, null)).thenReturn(true);
        doThrow(new CaptchaInvalidException())
                .when(guard).requireValid("malo", IP, CaptchaAction.LOGIN);

        assertThatThrownBy(() -> service.login(EMAIL, "mal", IP, null, "malo"))
                .isInstanceOf(CaptchaInvalidException.class);

        verify(loginAttemptService, never()).reserveAttempt(anyString(), any(), any());
        verify(passwordEncoder, never()).matches(any(), any());
    }

    @Test
    void cuandoNoHaceFaltaNoSeMiraElTokenYElFalloSeAnotaEnLasSenales() {
        LoginAttempt attempt = new LoginAttempt(EMAIL, IP, false, new Reservation(1, 1));
        when(policy.isRequired(EMAIL, IP, null)).thenReturn(false);
        when(loginAttemptService.reserveAttempt(EMAIL, IP, null)).thenReturn(attempt);
        when(loginAttemptService.recordFailure(attempt)).thenReturn(4);

        assertThatThrownBy(() -> service.login(EMAIL, "mal", IP, null, "cualquiera"))
                .isInstanceOf(InvalidCredentialsException.class);

        verify(guard, never()).requireValid(any(), any(), any());
        InOrder order = inOrder(policy, loginAttemptService);
        order.verify(policy).isRequired(EMAIL, IP, null);
        order.verify(loginAttemptService).reserveAttempt(EMAIL, IP, null);
        order.verify(policy).recordFailure(IP);
        order.verify(loginAttemptService).recordFailure(attempt);
    }
}
