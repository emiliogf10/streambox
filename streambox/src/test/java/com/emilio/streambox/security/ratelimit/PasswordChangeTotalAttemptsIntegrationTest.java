package com.emilio.streambox.security.ratelimit;

import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;

import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.JwtService;
import com.emilio.streambox.service.PasswordChangeService;
import com.emilio.streambox.support.AdjustableClock;

import tools.jackson.databind.ObjectMapper;

/**
 * Tope de intentos <b>totales</b> por usuario en
 * {@code PUT /api/users/me/password}
 * ({@code streambox.security.rate-limit.password-change-attempts}).
 *
 * <p>
 * <b>Bug que cubre</b> (incidencia MEDIA de QA): el límite de fallos se vacía
 * con cada acierto, así que con la contraseña actual correcta nada frenaba el
 * endpoint. {@code {"currentPassword": P, "newPassword": P}} hacía dos BCrypt,
 * respondía 400 y se podía repetir sin fin, también en paralelo. Sin el tope,
 * el intento nº {@value #MAX_ATTEMPTS}+1 de estos tests responde 400 (o 204),
 * nunca 429.
 * </p>
 *
 * <p>
 * Configuración: {@value #MAX_ATTEMPTS} intentos cada 15 minutos (el valor de
 * producción), {@value #MAX_FAILURES} fallos (el de producción) y el límite
 * general de escrituras bajado a {@value #USER_WRITES} por minuto para
 * comprobar que los dos contadores no se mezclan. {@link PasswordEncoder} es un
 * espía, para comprobar que el 429 no calcula ningún BCrypt, y el reloj de la
 * aplicación va parado y solo avanza a mano. Los contadores viven en el
 * contexto: cada test usa sus propios usuarios.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "streambox.security.rate-limit.password-change-attempts.max-requests="
                + PasswordChangeTotalAttemptsIntegrationTest.MAX_ATTEMPTS,
        "streambox.security.rate-limit.password-change-attempts.window=15m",
        "streambox.security.rate-limit.lockout.max-failures=" + PasswordChangeTotalAttemptsIntegrationTest.MAX_FAILURES,
        "streambox.security.rate-limit.lockout.window=15m",
        "streambox.security.rate-limit.user-writes.max-requests=" + PasswordChangeTotalAttemptsIntegrationTest.USER_WRITES,
        "streambox.security.rate-limit.user-writes.window=1m"
})
class PasswordChangeTotalAttemptsIntegrationTest {

    static final int MAX_ATTEMPTS = 10;
    static final int MAX_FAILURES = 5;
    static final int USER_WRITES = 3;

    private static final String DOMAIN = "@pwd-total.test";
    private static final String PASSWORD = "Contraseña-Del-Tope-2026";
    private static final String NEW_PASSWORD = "Otra-Clave-Distinta-2026!";
    private static final String THIRD_PASSWORD = "Tercera-Clave-Del-Tope-2026";
    private static final String WRONG = "No-Es-Mi-Contraseña-1";
    /** Contraseña común: la rechaza la política (en el servicio), no la validación del DTO. */
    private static final String COMMON = "netflixpassword";

    private static final String TOTAL_MESSAGE =
            "Demasiados intentos de cambiar la contraseña. Inténtalo de nuevo en 15 minutos.";

    private static final AdjustableClock CLOCK = new AdjustableClock();
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @TestBean
    private Clock clock;

    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private JwtService jwtService;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Fábrica del bean {@code clock} que usa {@link TestBean} (mismo nombre que el campo). */
    static Clock clock() {
        return CLOCK;
    }

    @BeforeEach
    @AfterEach
    void cleanUp() {
        CLOCK.reset();
        userRepository.deleteAll(userRepository.findAll().stream()
                .filter(user -> user.getEmail().endsWith(DOMAIN))
                .toList());
    }

    /**
     * El caso de la incidencia: {@value #MAX_ATTEMPTS} veces «nueva = actual»
     * (400, sin escribir ni contar como fallo) y el siguiente intento da 429
     * {@code RATE_LIMIT_EXCEEDED} con {@code Retry-After} <b>sin calcular
     * ningún BCrypt</b>. Aunque ese intento traiga una contraseña nueva
     * válida, no se cambia nada.
     */
    @Test
    void trasDiezIntentosConLaNuevaIgualALaActualDa429SinBcrypt() throws Exception {
        User user = createUser();
        String token = bearer(user);
        String hashBefore = storedHash(user);

        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            change(token, PASSWORD, PASSWORD)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.validationErrors.newPassword")
                            .value(PasswordChangeService.SAME_PASSWORD_MESSAGE));
        }

        clearInvocations(passwordEncoder);
        change(token, PASSWORD, NEW_PASSWORD)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "900"))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.message").value(TOTAL_MESSAGE));

        verify(passwordEncoder, never()).matches(any(), any());
        verify(passwordEncoder, never()).encode(any());
        assertEquals(hashBefore, storedHash(user));
    }

    /**
     * Cualquier resultado cuenta en el mismo tope: fallos de la contraseña
     * actual, un cambio correcto, errores de la política y «nueva = actual».
     * El acierto vacía los fallos (solo queda 1 de {@value #MAX_FAILURES}), así
     * que el 429 final solo puede venir del tope de intentos totales: lo
     * confirma su mensaje.
     */
    @Test
    void exitosFallosYErroresCompartenElTope() throws Exception {
        User user = createUser();
        String token = bearer(user);

        for (int i = 0; i < MAX_FAILURES - 1; i++) {
            change(token, WRONG, NEW_PASSWORD).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INCORRECT"));
        }
        MvcResult changed = change(token, PASSWORD, NEW_PASSWORD).andExpect(status().isNoContent()).andReturn();
        token = "Bearer " + changed.getResponse().getCookie("streambox_token").getValue();
        for (int i = 0; i < 2; i++) {
            change(token, NEW_PASSWORD, COMMON).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        for (int i = 0; i < 2; i++) {
            change(token, NEW_PASSWORD, NEW_PASSWORD).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.validationErrors.newPassword")
                            .value(PasswordChangeService.SAME_PASSWORD_MESSAGE));
        }
        change(token, WRONG, THIRD_PASSWORD).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INCORRECT"));

        String hashBefore = storedHash(user);
        change(token, NEW_PASSWORD, THIRD_PASSWORD)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.message").value(TOTAL_MESSAGE));
        assertEquals(hashBefore, storedHash(user));
    }

    /** La clave es el id del token: agotar el tope de una cuenta no afecta a otra. */
    @Test
    void otroUsuarioNoSeVeAfectado() throws Exception {
        String token = bearer(createUser());
        exhaust(token);
        change(token, PASSWORD, PASSWORD).andExpect(status().isTooManyRequests());

        User other = createUser();
        change(bearer(other), PASSWORD, NEW_PASSWORD).andExpect(status().isNoContent());
    }

    /**
     * Pasada la ventana (la que anuncia {@code Retry-After}) vuelve a haber
     * hueco: el titular puede cambiar la contraseña. Los 429 de la espera no
     * cuentan.
     */
    @Test
    void trasLaVentanaSeRecupera() throws Exception {
        User user = createUser();
        String token = bearer(user);
        exhaust(token);
        change(token, PASSWORD, PASSWORD).andExpect(status().isTooManyRequests());

        CLOCK.advance(Duration.ofMinutes(15).minusSeconds(1));
        change(token, PASSWORD, PASSWORD).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"));

        CLOCK.advance(Duration.ofSeconds(1));
        // Token nuevo: con el reloj adelantado, el JWT de acceso (15 min) ya caducó.
        change(bearer(user), PASSWORD, NEW_PASSWORD).andExpect(status().isNoContent());
    }

    /**
     * El tope del cambio de contraseña no gasta el límite general de
     * escrituras: tras agotarlo, el usuario conserva sus {@value #USER_WRITES}
     * escrituras personales, y la siguiente da el 429 general (otro mensaje).
     */
    @Test
    void agotarElTopeNoGastaElLimiteGeneralDeEscrituras() throws Exception {
        String token = bearer(createUser());
        exhaust(token);
        change(token, PASSWORD, PASSWORD).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(TOTAL_MESSAGE));

        for (int i = 0; i < USER_WRITES; i++) {
            patchProfile(token).andExpect(status().isOk());
        }
        patchProfile(token).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(containsString("Demasiadas peticiones")));
    }

    /**
     * Y al revés: con el límite general agotado, el cambio de contraseña sigue
     * teniendo sus {@value #MAX_ATTEMPTS} intentos (el filtro general no cuenta
     * esa ruta), y el 429 que acaba llegando es el suyo.
     */
    @Test
    void conElLimiteGeneralAgotadoElCambioConservaSusIntentos() throws Exception {
        String token = bearer(createUser());
        for (int i = 0; i < USER_WRITES; i++) {
            patchProfile(token).andExpect(status().isOk());
        }
        patchProfile(token).andExpect(status().isTooManyRequests());

        exhaust(token);
        change(token, PASSWORD, PASSWORD).andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(TOTAL_MESSAGE));
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    /** Gasta los {@value #MAX_ATTEMPTS} intentos con «nueva = actual» (cada uno, 400). */
    private void exhaust(String token) throws Exception {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            change(token, PASSWORD, PASSWORD).andExpect(status().isBadRequest());
        }
    }

    private ResultActions change(String token, String currentPassword, String newPassword) throws Exception {
        return mockMvc.perform(put("/api/users/me/password")
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        Map.of("currentPassword", currentPassword, "newPassword", newPassword))));
    }

    private ResultActions patchProfile(String token) throws Exception {
        return mockMvc.perform(patch("/api/users/me")
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"avatar\":null}"));
    }

    /** JWT de acceso con la versión de tokens actual de la cuenta. */
    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(userRepository.findById(user.getId()).orElseThrow());
    }

    private String storedHash(User user) {
        return userRepository.findById(user.getId()).orElseThrow().getPassword();
    }

    private User createUser() {
        String name = "pwdtotal" + SEQUENCE.incrementAndGet();
        User user = new User();
        user.setEmailVerifiedAt(Instant.now());
        user.setUsername(name);
        user.setEmail(name + DOMAIN);
        user.setPassword(passwordEncoder.encode(PASSWORD));
        user.setRole(Role.USER);
        user.setCreatedAt(Instant.now());
        return userRepository.save(user);
    }
}
