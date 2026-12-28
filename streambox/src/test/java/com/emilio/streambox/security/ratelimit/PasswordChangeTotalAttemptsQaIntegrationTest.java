package com.emilio.streambox.security.ratelimit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.JwtService;
import com.emilio.streambox.support.AdjustableClock;

import tools.jackson.databind.ObjectMapper;

/**
 * Revisión independiente (QA) del tope de intentos <b>totales</b> del cambio
 * de contraseña ({@code streambox.security.rate-limit.password-change-attempts}),
 * en lo que no cubre {@link PasswordChangeTotalAttemptsIntegrationTest}:
 * <ul>
 * <li><b>Carrera por HTTP:</b> muchas peticiones simultáneas de la misma
 * sesión no consiguen más de {@value #MAX_ATTEMPTS} intentos ni más BCrypt de
 * los que esos intentos permiten (el tope se comprueba y apunta de forma
 * atómica, antes de leer la cuenta).</li>
 * <li><b>No se salta cambiando de sesión:</b> la clave es el id del usuario,
 * no el token; ni «cerrar sesión en todos los dispositivos» ni un JWT nuevo
 * (con otra {@code token_version}) devuelven intentos.</li>
 * <li><b>Convivencia con el tope de 5 fallos:</b> si salta antes el de fallos,
 * el mensaje es el suyo (el texto siempre dice la verdad) y el 429 total no
 * aparece hasta gastar los {@value #MAX_ATTEMPTS}.</li>
 * </ul>
 *
 * <p>
 * Contadores en memoria y compartidos por el contexto: cada test usa sus
 * propios usuarios. El reloj va parado y solo avanza a mano.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "streambox.security.rate-limit.password-change-attempts.max-requests="
                + PasswordChangeTotalAttemptsQaIntegrationTest.MAX_ATTEMPTS,
        "streambox.security.rate-limit.password-change-attempts.window=15m",
        "streambox.security.rate-limit.lockout.max-failures=" + PasswordChangeTotalAttemptsQaIntegrationTest.MAX_FAILURES,
        "streambox.security.rate-limit.lockout.window=15m"
})
class PasswordChangeTotalAttemptsQaIntegrationTest {

    static final int MAX_ATTEMPTS = 10;
    static final int MAX_FAILURES = 5;

    private static final String DOMAIN = "@pwd-total-qa.test";
    private static final String PASSWORD = "Contraseña-De-Qa-Tope-2026";
    private static final String NEW_PASSWORD = "Otra-Clave-De-Qa-2026!";
    private static final String WRONG = "No-Es-La-Mia-De-Qa-1";

    private static final String TOTAL_PREFIX = PasswordChangeAttemptService.TOO_MANY_ATTEMPTS_MESSAGE;
    private static final String FAILURES_PREFIX = PasswordChangeAttemptService.TOO_MANY_FAILURES_MESSAGE;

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
     * 30 peticiones simultáneas «nueva = actual» con la misma sesión: solo
     * {@value #MAX_ATTEMPTS} pasan el tope total (400, o el 429 de fallos si
     * coinciden más de 5 a la vez) y las otras 20 dan 429 con el mensaje del
     * tope total. Cada intento admitido calcula como mucho dos
     * BCrypt ({@code matches} de la actual y de la nueva), así que en total no
     * puede haber más de {@code 2 × MAX_ATTEMPTS}: sin la comprobación atómica
     * (contar y apuntar por separado) pasarían más.
     */
    @Test
    void enParaleloPorHttpNoPasanMasDelTopeNiSeCalculanMasBcrypt() throws Exception {
        User user = createUser();
        String token = bearer(user);
        clearInvocations(passwordEncoder);

        int threads = 30;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MockHttpServletResponse>> results = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    return change(token, PASSWORD, PASSWORD).andReturn().getResponse();
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();

            // Pasan el tope total exactamente MAX_ATTEMPTS. De esos, los que coinciden en el tiempo compiten
            // además por las 5 reservas del contador de fallos (que se apartan antes del BCrypt, ver
            // PasswordChangeAttemptService): algunos pueden recibir el 429 de fallos aunque la contraseña sea
            // correcta. Lo que se comprueba aquí es el tope total: los rechazados con SU mensaje son
            // exactamente threads - MAX_ATTEMPTS.
            int rejectedByTotal = 0;
            int reachedService = 0;
            for (Future<MockHttpServletResponse> result : results) {
                MockHttpServletResponse response = result.get(60, TimeUnit.SECONDS);
                String body = response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
                if (response.getStatus() == 429 && body.contains(TOTAL_PREFIX)) {
                    rejectedByTotal++;
                } else if (response.getStatus() == 400
                        || (response.getStatus() == 429 && body.contains(FAILURES_PREFIX))) {
                    reachedService++;
                } else {
                    throw new AssertionError("Respuesta inesperada: " + response.getStatus() + " " + body);
                }
            }
            assertEquals(threads - MAX_ATTEMPTS, rejectedByTotal);
            assertEquals(MAX_ATTEMPTS, reachedService);
        } finally {
            pool.shutdownNow();
        }
        verify(passwordEncoder, atMost(2 * MAX_ATTEMPTS)).matches(any(), any());

        change(token, PASSWORD, NEW_PASSWORD)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith(TOTAL_PREFIX)));
    }

    /**
     * Agotado el tope, «cerrar sesión en todos los dispositivos» y volver con
     * un JWT nuevo (otra {@code token_version}) no devuelve intentos: la clave
     * es el usuario, no la sesión. Si dependiera del token, una sesión robada
     * podría reiniciar el tope a voluntad.
     */
    @Test
    void cerrarSesionEnTodosLosDispositivosNoReiniciaElTope() throws Exception {
        User user = createUser();
        String token = bearer(user);
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            change(token, PASSWORD, PASSWORD).andExpect(status().isBadRequest());
        }

        mockMvc.perform(post("/api/auth/logout-all")
                        .header("Authorization", token)
                        .header("X-Requested-With", "StreamBox"))
                .andExpect(status().isNoContent());
        // El JWT anterior ya no vale (token_version subió): el filtro lo rechaza
        // antes del servicio, así que no gasta ni comprueba nada.
        change(token, PASSWORD, NEW_PASSWORD).andExpect(status().isUnauthorized());

        String fresh = bearer(user);
        String hashBefore = storedHash(user);
        change(fresh, PASSWORD, NEW_PASSWORD)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith(TOTAL_PREFIX)));
        assertEquals(hashBefore, storedHash(user));
    }

    /**
     * Si salta antes el tope de fallos (5 actuales incorrectas), el 429 lleva
     * SU mensaje, no el del total, aunque se acierte la contraseña: el texto
     * no puede afirmar algo falso. Esos 429 sí gastan intentos totales (se
     * apuntan antes de mirar los fallos), y al llegar a {@value #MAX_ATTEMPTS}
     * el mensaje pasa a ser el del total. El reloj avanza lo justo para que
     * caduquen los fallos y no los intentos posteriores.
     */
    @Test
    void elTopeDeFallosConservaSuMensajeYSusRechazosGastanIntentos() throws Exception {
        User user = createUser();
        for (int i = 0; i < MAX_FAILURES; i++) {
            change(bearer(user), WRONG, NEW_PASSWORD).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("CURRENT_PASSWORD_INCORRECT"));
        }
        // 6.º intento (total 6), con la contraseña correcta: bloqueado por los fallos.
        CLOCK.advance(Duration.ofMinutes(10));
        change(bearer(user), PASSWORD, NEW_PASSWORD)
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith(FAILURES_PREFIX)));
        // 7.º a 10.º: siguen siendo del tope de fallos.
        for (int i = 0; i < MAX_ATTEMPTS - MAX_FAILURES - 1; i++) {
            change(bearer(user), PASSWORD, NEW_PASSWORD)
                    .andExpect(status().isTooManyRequests())
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith(FAILURES_PREFIX)));
        }
        // 11.º: ya es el tope total (los 10 están dentro de la ventana).
        change(bearer(user), PASSWORD, NEW_PASSWORD)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith(TOTAL_PREFIX)));

        // Caducan los 5 primeros (fallos e intentos): vuelven 5 intentos y ya no hay fallos.
        CLOCK.advance(Duration.ofMinutes(5).plusSeconds(1));
        change(bearer(user), PASSWORD, NEW_PASSWORD).andExpect(status().isNoContent());
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    private ResultActions change(String token, String currentPassword, String newPassword) throws Exception {
        return mockMvc.perform(put("/api/users/me/password")
                .header("Authorization", token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(
                        Map.of("currentPassword", currentPassword, "newPassword", newPassword))));
    }

    /** JWT de acceso con la versión de tokens actual de la cuenta (el reloj puede ir adelantado). */
    private String bearer(User user) {
        return "Bearer " + jwtService.generateToken(userRepository.findById(user.getId()).orElseThrow());
    }

    private String storedHash(User user) {
        return userRepository.findById(user.getId()).orElseThrow().getPassword();
    }

    private User createUser() {
        String name = "pwdtotalqa" + SEQUENCE.incrementAndGet();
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
