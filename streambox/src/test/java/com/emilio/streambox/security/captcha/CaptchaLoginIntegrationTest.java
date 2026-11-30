package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.exception.CaptchaRequiredException;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.AuthCookieService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * Login ({@code POST /api/auth/login}) con el CAPTCHA activado y la señal de
 * la cuenta: a partir de 2 fallos en el contador de la cuenta, con el bloqueo a
 * los 5 (las señales por IP y global están tan altas que no saltan aquí; las
 * prueban {@link CaptchaLoginSignalsIntegrationTest} y
 * {@link CaptchaLoginGlobalSignalIntegrationTest}).
 *
 * <p>
 * El verificador es un doble: nunca se llama a Cloudflare. Cada prueba usa
 * emails e IPs propios (los contadores viven en el contexto, que se reutiliza).
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "streambox.captcha.enabled=true",
        "streambox.captcha.site-key=1x00000000000000000000AA",
        "streambox.captcha.secret-key=1x0000000000000000000000000000000AA",
        "streambox.captcha.login.account-failures=2",
        "streambox.captcha.login.ip-failures=100000",
        "streambox.captcha.login.global-failures=100000",
        "streambox.security.rate-limit.lockout.max-failures=5",
        "streambox.security.rate-limit.lockout.window=15m"
})
class CaptchaLoginIntegrationTest {

    private static final String DOMAIN = "@captcha-login.test";
    private static final String PASSWORD = "Contraseña-Del-Titular-2026";
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final AtomicInteger IP_SEQUENCE = new AtomicInteger(1);

    @MockitoBean
    private CaptchaVerifier captchaVerifier;

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        cleanUp();
        reset(captchaVerifier);
        when(captchaVerifier.verify(eq("bueno"), any(), eq(CaptchaAction.LOGIN))).thenReturn(CaptchaVerdict.VALID);
        when(captchaVerifier.verify(eq("malo"), any(), any())).thenReturn(CaptchaVerdict.INVALID);
        when(captchaVerifier.verify(eq("caido"), any(), any())).thenReturn(CaptchaVerdict.UNAVAILABLE);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM users WHERE email LIKE ?", "%" + DOMAIN);
    }

    // ------------------------------------------------------------------
    // Umbral
    // ------------------------------------------------------------------

    @Test
    void porDebajoDelUmbralNoSePideYUnTokenEnviadoSeIgnora() throws Exception {
        String email = createUser(true).getEmail();

        login(email, "mal", nextIp(), null)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.remainingAttempts").value(4));
        // Con token aunque no haga falta: se ignora, sin llamar a Cloudflare.
        login(email, "mal", nextIp(), "malo")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"))
                .andExpect(jsonPath("$.remainingAttempts").value(3));

        verify(captchaVerifier, never()).verify(any(), any(), any());
    }

    @Test
    void alLlegarAlUmbralSinTokenResponde400YNoGastaIntento() throws Exception {
        String email = createUser(true).getEmail();
        failTwice(email);

        for (int i = 0; i < 3; i++) {
            login(email, "mal", nextIp(), null)
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("CAPTCHA_REQUIRED"))
                    .andExpect(jsonPath("$.message").value(CaptchaRequiredException.MESSAGE))
                    .andExpect(jsonPath("$.remainingAttempts").doesNotExist());
        }
        // Los 400 no han gastado intento: con token, el siguiente fallo deja 2.
        login(email, "mal", nextIp(), "bueno")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.remainingAttempts").value(2));
        verify(captchaVerifier, never()).verify(eq((String) null), any(), any());
    }

    @Test
    void conUnTokenValidoElLoginSigueNormalYEntra() throws Exception {
        String email = createUser(true).getEmail();
        failTwice(email);
        String ip = nextIp();

        MockHttpServletResponse response = login(email, PASSWORD, ip, "bueno")
                .andExpect(status().isNoContent())
                .andReturn().getResponse();

        assertThat(response.getCookie(AuthCookieService.COOKIE_NAME)).isNotNull();
        assertThat(response.getCookie(AuthCookieService.DEVICE_COOKIE_NAME)).isNotNull();
        verify(captchaVerifier).verify("bueno", ip, CaptchaAction.LOGIN);
    }

    @Test
    void conUnTokenInvalidoNoSeCompruebaLaContrasenaNiSeGastaIntento() throws Exception {
        String email = createUser(true).getEmail();
        failTwice(email);

        MockHttpServletResponse response = login(email, PASSWORD, nextIp(), "malo")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_INVALID"))
                .andReturn().getResponse();
        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();

        login(email, "mal", nextIp(), "bueno")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.remainingAttempts").value(2));
    }

    /** Falla cerrado: ni con la contraseña correcta se entra si no se pudo comprobar. */
    @Test
    void conCloudflareCaidoResponde503SinMirarLaContrasena() throws Exception {
        String email = createUser(true).getEmail();
        failTwice(email);

        MockHttpServletResponse response = login(email, PASSWORD, nextIp(), "caido")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CAPTCHA_UNAVAILABLE"))
                .andReturn().getResponse();
        assertThat(response.getHeaders(HttpHeaders.SET_COOKIE)).isEmpty();

        login(email, "mal", nextIp(), "bueno")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.remainingAttempts").value(2));
    }

    /** Bloqueada: el 429 de siempre, sin pedir un reto que no le serviría de nada. */
    @Test
    void conLaCuentaBloqueadaSinTokenResponde429NoElCaptcha() throws Exception {
        String email = createUser(true).getEmail();
        failTwice(email);
        login(email, "mal", nextIp(), "bueno").andExpect(jsonPath("$.remainingAttempts").value(2));
        login(email, "mal", nextIp(), "bueno").andExpect(jsonPath("$.remainingAttempts").value(1));
        login(email, "mal", nextIp(), "bueno")
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("ACCOUNT_LOCKED"));

        login(email, PASSWORD, nextIp(), null)
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("ACCOUNT_LOCKED"))
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));
    }

    // ------------------------------------------------------------------
    // Sin enumeración
    // ------------------------------------------------------------------

    /**
     * Misma secuencia (dos fallos, un intento sin token, un fallo con token)
     * con un email registrado, uno inexistente y una cuenta pendiente de
     * confirmar con la contraseña correcta: las respuestas son idénticas paso a
     * paso (estado, código, mensaje y remainingAttempts).
     */
    @Test
    void laRespuestaEsLaMismaExistaONoElEmailYEsteONoConfirmado() throws Exception {
        String registered = createUser(true).getEmail();
        String missing = "nadie" + SEQUENCE.incrementAndGet() + DOMAIN;
        String pending = createUser(false).getEmail();

        List<String> expected = sequence(registered, "mal");
        assertThat(sequence(missing, "mal")).isEqualTo(expected);
        // La cuenta pendiente, con SU contraseña correcta (QA-1).
        assertThat(sequence(pending, PASSWORD)).isEqualTo(expected);
        assertThat(expected.get(2)).contains("CAPTCHA_REQUIRED");
    }

    private List<String> sequence(String email, String password) throws Exception {
        String ip = nextIp();
        List<String> responses = new ArrayList<>();
        responses.add(summary(login(email, password, ip, null)));
        responses.add(summary(login(email, password, ip, null)));
        responses.add(summary(login(email, password, ip, null)));
        responses.add(summary(login(email, password, ip, "bueno")));
        return responses;
    }

    /** Estado y cuerpo de la respuesta, sin el instante (lo único que cambia entre dos respuestas iguales). */
    private String summary(ResultActions result) throws Exception {
        MockHttpServletResponse response = result.andReturn().getResponse();
        ObjectNode body = (ObjectNode) objectMapper.readTree(response.getContentAsByteArray());
        body.remove("timestamp");
        return response.getStatus() + " " + body;
    }

    // ------------------------------------------------------------------
    // La lógica de antes sigue igual
    // ------------------------------------------------------------------

    /**
     * Una IP conocida (el titular ya entró desde ella) usa su propio contador:
     * los fallos de un atacante desde otras IPs le ponen reto a las IPs
     * desconocidas, pero no al titular.
     */
    @Test
    void losFallosDeOtrosNoLePonenElRetoAUnaIpConocida() throws Exception {
        String email = createUser(true).getEmail();
        String home = nextIp();
        login(email, PASSWORD, home, null).andExpect(status().isNoContent());
        failTwice(email);

        login(email, PASSWORD, nextIp(), null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_REQUIRED"));
        login(email, PASSWORD, home, null).andExpect(status().isNoContent());
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    private void failTwice(String email) throws Exception {
        login(email, "mal", nextIp(), null).andExpect(jsonPath("$.remainingAttempts").value(4));
        login(email, "mal", nextIp(), null).andExpect(jsonPath("$.remainingAttempts").value(3));
    }

    private ResultActions login(String email, String password, String ip, String captchaToken) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("email", email);
        body.put("password", password);
        if (captchaToken != null) {
            body.put("captchaToken", captchaToken);
        }
        return mockMvc.perform(post("/api/auth/login")
                .with(request -> {
                    request.setRemoteAddr(ip);
                    return request;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private User createUser(boolean verified) {
        String name = "captchalogin" + SEQUENCE.incrementAndGet();
        User user = new User();
        user.setEmailVerifiedAt(verified ? Instant.now() : null);
        user.setUsername(name);
        user.setEmail(name + DOMAIN);
        user.setPassword(passwordEncoder.encode(PASSWORD));
        user.setRole(Role.USER);
        user.setCreatedAt(Instant.now());
        return userRepository.save(user);
    }

    private static String nextIp() {
        int n = IP_SEQUENCE.getAndIncrement();
        return "10.252." + (n / 250) + "." + (n % 250 + 1);
    }
}
