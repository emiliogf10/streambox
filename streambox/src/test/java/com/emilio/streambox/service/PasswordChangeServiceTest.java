package com.emilio.streambox.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.exception.CurrentPasswordIncorrectException;
import com.emilio.streambox.exception.InvalidParameterException;
import com.emilio.streambox.exception.TooManyRequestsException;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.JwtService;
import com.emilio.streambox.security.device.DeviceCookieService;
import com.emilio.streambox.security.device.IssuedDeviceToken;
import com.emilio.streambox.security.ratelimit.LoginAttemptService;
import com.emilio.streambox.security.ratelimit.PasswordChangeAttemptService;
import com.emilio.streambox.security.ratelimit.PasswordChangeAttemptService.Attempt;
import com.emilio.streambox.security.ratelimit.SlidingWindowCounter.Reservation;
import com.emilio.streambox.security.refresh.IssuedRefreshToken;
import com.emilio.streambox.security.refresh.RefreshTokenService;
import com.emilio.streambox.security.refresh.SessionTokens;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;

/**
 * Tests unitarios de {@link PasswordChangeService}: el orden de las
 * comprobaciones y la carrera entre dos cambios de contraseña, que no se puede
 * reproducir con MockMvc.
 */
class PasswordChangeServiceTest {

    private static final Long USER_ID = 7L;
    private static final String CURRENT = "Contraseña-Actual-2026";
    private static final String NEW = "Otra-Clave-Distinta-2026!";
    private static final String HASH = "$2a$10$hash-verificado";
    private static final String IP = "203.0.113.77";

    private final UserRepository userRepository = mock(UserRepository.class);
    private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
    private final PasswordChangeAttemptService attempts = mock(PasswordChangeAttemptService.class);
    private final RefreshTokenService refreshTokenService = mock(RefreshTokenService.class);
    private final JwtService jwtService = mock(JwtService.class);
    private final LoginAttemptService loginAttempts = mock(LoginAttemptService.class);
    private final DeviceCookieService deviceCookieService = mock(DeviceCookieService.class);
    private final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
    private final EntityManager entityManager = mock(EntityManager.class);
    private final Attempt attempt = new Attempt("7", new Reservation(1, 1));

    private PasswordChangeService service;

    @BeforeEach
    void setUp() {
        service = new PasswordChangeService(userRepository, passwordEncoder, attempts, refreshTokenService,
                jwtService, loginAttempts, deviceCookieService, transactionManager);
        ReflectionTestUtils.setField(service, "entityManager", entityManager);
        when(transactionManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        when(userRepository.findById(USER_ID)).thenReturn(Optional.of(user(HASH)));
        when(attempts.reserve(USER_ID)).thenReturn(attempt);
        when(passwordEncoder.matches(CURRENT, HASH)).thenReturn(true);
        when(passwordEncoder.matches(NEW, HASH)).thenReturn(false);
        when(passwordEncoder.encode(NEW)).thenReturn("$2a$10$hash-nuevo");
    }

    /**
     * Guarda el hash, revoca todo y solo después emite el JWT de la sesión
     * actual (con la versión releída tras el incremento, no la de la entidad
     * en memoria) y abre su familia. Firmado antes de revocar, o con la
     * versión vieja, el JWT nacería revocado y el usuario se echaría a sí
     * mismo.
     */
    @Test
    void cambiaElHashRevocaTodasLasSesionesYAbreUnaNueva() {
        User locked = user(HASH);
        IssuedRefreshToken issued = new IssuedRefreshToken("r".repeat(43), java.time.Duration.ofDays(7));
        when(entityManager.find(User.class, USER_ID, LockModeType.PESSIMISTIC_WRITE)).thenReturn(locked);
        when(userRepository.findTokenVersionById(USER_ID)).thenReturn(Optional.of(4));
        when(jwtService.generateToken(locked, 4)).thenReturn("jwt");
        when(refreshTokenService.startFamily(USER_ID)).thenReturn(issued);
        IssuedDeviceToken device = new IssuedDeviceToken("v1.payload.firma", java.time.Duration.ofDays(30));
        when(deviceCookieService.issueNew(USER_ID, 4)).thenReturn(device);

        SessionTokens tokens = service.changePassword(USER_ID, CURRENT, NEW, IP);

        assertEquals("$2a$10$hash-nuevo", locked.getPassword());
        assertEquals(new SessionTokens("jwt", issued, device), tokens);
        InOrder order = inOrder(refreshTokenService, userRepository, jwtService, deviceCookieService);
        order.verify(refreshTokenService).revokeAllSessions(USER_ID);
        order.verify(userRepository).findTokenVersionById(USER_ID);
        order.verify(jwtService).generateToken(locked, 4);
        order.verify(refreshTokenService).startFamily(USER_ID);
        // La cookie de dispositivo, con la versión NUEVA (la releída): con la
        // vieja nacería ya anulada.
        order.verify(deviceCookieService).issueNew(USER_ID, 4);
        verify(jwtService, never()).generateToken(locked);
        verify(attempts).recordSuccess(attempt);
        // Las IPs conocidas se olvidan (salvo la de esta petición) después del commit.
        InOrder afterCommit = inOrder(transactionManager, loginAttempts);
        afterCommit.verify(transactionManager).commit(any());
        afterCommit.verify(loginAttempts).forgetKnownIpsExcept("ana@streambox.test", IP);
    }

    /**
     * Dos cambios cruzados: entre la comprobación con BCrypt (fuera de la
     * transacción) y la escritura, otro cambio ya confirmó otra contraseña. El
     * segundo no debe sobrescribirla ni cerrar sesiones: su «actual» ya no lo
     * es.
     */
    @Test
    void siOtroCambioSeConfirmoEnMedioNoSobrescribeNiRevoca() {
        User locked = user("$2a$10$hash-de-otro-cambio");
        when(entityManager.find(User.class, USER_ID, LockModeType.PESSIMISTIC_WRITE)).thenReturn(locked);

        assertThrows(CurrentPasswordIncorrectException.class,
                () -> service.changePassword(USER_ID, CURRENT, NEW, IP));

        assertEquals("$2a$10$hash-de-otro-cambio", locked.getPassword());
        verifyNoInteractions(refreshTokenService, loginAttempts, deviceCookieService);
    }

    /** Con la actual incorrecta se anota el fallo y no se toca nada más. */
    @Test
    void conLaActualIncorrectaAnotaElFalloYNoEscribe() {
        when(passwordEncoder.matches(CURRENT, HASH)).thenReturn(false);

        assertThrows(CurrentPasswordIncorrectException.class,
                () -> service.changePassword(USER_ID, CURRENT, NEW, IP));

        verify(attempts).recordFailure(attempt);
        verify(attempts, never()).recordSuccess(any());
        verifyNoInteractions(transactionManager, refreshTokenService, entityManager, loginAttempts,
                deviceCookieService);
    }

    /**
     * Un error de la política se da antes de reservar un fallo: no gasta
     * ninguno de los 5 fallos ni ejecuta BCrypt. Sí cuenta en el tope de
     * intentos totales (cualquier resultado cuenta).
     */
    @Test
    void unErrorDePoliticaNoGastaFalloPeroSiCuentaComoIntento() {
        assertThrows(InvalidParameterException.class,
                () -> service.changePassword(USER_ID, CURRENT, "netflixpassword", IP));

        verify(attempts).acquireAttempt(USER_ID);
        verify(attempts, never()).reserve(any());
        verifyNoInteractions(passwordEncoder, transactionManager, loginAttempts);
    }

    /**
     * Con el tope de intentos totales agotado, el 429 sale antes de todo lo
     * demás: ni se lee la cuenta, ni se reserva un fallo, ni se calcula ningún
     * BCrypt. Sin ese orden, quien repite el cambio seguiría quemando CPU
     * aunque reciba 429.
     */
    @Test
    void conElTopeDeIntentosAgotadoNoCalculaBcryptNiLeeLaCuenta() {
        doThrow(new TooManyRequestsException("Demasiados intentos de cambiar la contraseña.",
                Duration.ofMinutes(15))).when(attempts).acquireAttempt(USER_ID);

        assertThrows(TooManyRequestsException.class,
                () -> service.changePassword(USER_ID, CURRENT, CURRENT, IP));

        verify(attempts, never()).reserve(any());
        verifyNoInteractions(passwordEncoder, userRepository, transactionManager, refreshTokenService,
                loginAttempts, deviceCookieService);
    }

    /**
     * «Nueva igual a la actual»: no es un fallo (los fallos se borran), pero
     * el intento ya se había apuntado antes del primer BCrypt.
     */
    @Test
    void nuevaIgualALaActualCuentaComoIntentoAntesDelBcrypt() {
        when(passwordEncoder.matches(CURRENT, HASH)).thenReturn(true);

        assertThrows(InvalidParameterException.class,
                () -> service.changePassword(USER_ID, CURRENT, CURRENT, IP));

        InOrder order = inOrder(attempts, passwordEncoder);
        order.verify(attempts).acquireAttempt(USER_ID);
        order.verify(attempts).reserve(USER_ID);
        order.verify(passwordEncoder).matches(CURRENT, HASH);
        verify(attempts).recordSuccess(attempt);
        verifyNoInteractions(transactionManager, refreshTokenService, loginAttempts, deviceCookieService);
    }

    /**
     * Si el commit falla, la contraseña antigua sigue valiendo: sus IPs
     * conocidas no deben olvidarse (por eso se olvidan después del commit y no
     * dentro de la transacción).
     */
    @Test
    void siElCommitFallaNoOlvidaLasIpsConocidas() {
        User locked = user(HASH);
        when(entityManager.find(User.class, USER_ID, LockModeType.PESSIMISTIC_WRITE)).thenReturn(locked);
        when(userRepository.findTokenVersionById(USER_ID)).thenReturn(Optional.of(1));
        when(refreshTokenService.startFamily(USER_ID))
                .thenReturn(new IssuedRefreshToken("r".repeat(43), java.time.Duration.ofDays(7)));
        doThrow(new TransactionSystemException("commit fallido")).when(transactionManager).commit(any());

        assertThrows(TransactionSystemException.class, () -> service.changePassword(USER_ID, CURRENT, NEW, IP));

        verifyNoInteractions(loginAttempts);
    }

    private static User user(String hash) {
        User user = new User();
        user.setId(USER_ID);
        user.setUsername("ana-perfil");
        user.setEmail("ana@streambox.test");
        user.setPassword(hash);
        user.setRole(Role.USER);
        return user;
    }
}
