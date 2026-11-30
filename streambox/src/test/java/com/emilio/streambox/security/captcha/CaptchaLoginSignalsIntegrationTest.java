package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import com.emilio.streambox.entity.Role;
import com.emilio.streambox.entity.User;
import com.emilio.streambox.repository.UserRepository;
import com.emilio.streambox.security.AuthCookieService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.servlet.http.Cookie;

/**
 * Señal por IP del CAPTCHA del login: tras 3 logins fallidos desde una misma IP
 * (con emails distintos), esa IP necesita CAPTCHA; las demás no, y el titular
 * con una cookie de dispositivo válida tampoco. Una IP conocida para la cuenta
 * no se libra (QA-CAP-8): si lo hiciera, la señal delataría qué cuentas se
 * usan desde una IP compartida.
 *
 * <p>
 * La señal de la cuenta está por encima del bloqueo (no salta) y la global, muy
 * alta. Cada prueba usa su propia IP.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "streambox.captcha.enabled=true",
        "streambox.captcha.site-key=1x00000000000000000000AA",
        "streambox.captcha.secret-key=1x0000000000000000000000000000000AA",
        "streambox.captcha.login.account-failures=100",
        "streambox.captcha.login.ip-failures=3",
        "streambox.captcha.login.global-failures=100000",
        "streambox.security.rate-limit.lockout.max-failures=5"
})
class CaptchaLoginSignalsIntegrationTest {

    private static final String DOMAIN = "@captcha-senales.test";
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
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM users WHERE email LIKE ?", "%" + DOMAIN);
    }

    @Test
    void muchosFallosDesdeUnaIpConEmailsDistintosLePidenCaptchaSoloAEsaIp() throws Exception {
        String attacker = nextIp();
        for (int i = 0; i < 3; i++) {
            login("probado" + SEQUENCE.incrementAndGet() + DOMAIN, "mal", attacker, null, null)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.remainingAttempts").value(4));
        }

        String next = "probado" + SEQUENCE.incrementAndGet() + DOMAIN;
        login(next, "mal", attacker, null, null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_REQUIRED"));
        // Con token, sigue normal y el 400 no gastó intento de esa cuenta.
        login(next, "mal", attacker, "bueno", null)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.remainingAttempts").value(4));
        // Otra IP no se ve afectada.
        login(next, "mal", nextIp(), null, null)
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.remainingAttempts").value(3));
    }

    /**
     * El titular con cookie de dispositivo llega a una IP que no es conocida
     * para su cuenta y que comparte con quien ataca (p. ej. un CGNAT nuevo):
     * entra sin reto. Sin la cookie, desde esa IP, sí se le pide: la señal es
     * de la IP y solo la cookie libra de ella (tampoco libraría que la IP
     * fuera conocida; ver la prueba siguiente).
     */
    @Test
    void elNavegadorConCookieDeDispositivoNoSufreLaSenalPorIp() throws Exception {
        String email = createUser().getEmail();
        Cookie device = login(email, PASSWORD, nextIp(), null, null)
                .andExpect(status().isNoContent())
                .andReturn().getResponse().getCookie(AuthCookieService.DEVICE_COOKIE_NAME);
        assertThat(device).isNotNull();

        String shared = nextIp();
        for (int i = 0; i < 3; i++) {
            login("ajeno" + SEQUENCE.incrementAndGet() + DOMAIN, "mal", shared, null, null)
                    .andExpect(status().isUnauthorized());
        }

        login(email, PASSWORD, shared, null, null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_REQUIRED"));
        login(email, PASSWORD, shared, null, device.getValue()).andExpect(status().isNoContent());
    }

    /**
     * QA-CAP-8: la señal por IP no es un oráculo de «quién usa StreamBox desde
     * esta red».
     *
     * <p>
     * Desde una IP compartida (empresa, campus, CGNAT) en la que el titular ya
     * entró con éxito, alguien activa la señal por IP con sus propios fallos y
     * prueba emails. La cuenta conocida en esa IP (sin cookie de dispositivo),
     * otra cuenta existente y un email inexistente reciben <b>exactamente la
     * misma respuesta</b>: estado, código, cuerpo y todas las cabeceras. Y la
     * sonda se repite sin cambiar nada (un {@code CAPTCHA_REQUIRED} no cuenta
     * como fallo). Ni siquiera la contraseña correcta del titular cambia la
     * respuesta: sin cookie, tiene que resolver el reto como los demás.
     * </p>
     *
     * <p>
     * Fallaba con la opción descartada (la IP conocida libraba de la señal): la
     * cuenta conocida respondía 401 {@code INVALID_CREDENTIALS} y las otras dos,
     * 400 {@code CAPTCHA_REQUIRED}.
     * </p>
     */
    @Test
    void laSenalPorIpNoDistingueLaCuentaConocidaDeOtraNiDeUnEmailInexistente() throws Exception {
        String known = createUser().getEmail();
        String other = createUser().getEmail();
        String missing = "inexistente" + SEQUENCE.incrementAndGet() + DOMAIN;
        String shared = nextIp();
        login(known, PASSWORD, shared, null, null).andExpect(status().isNoContent());

        for (int i = 0; i < 3; i++) {
            login("ajeno" + SEQUENCE.incrementAndGet() + DOMAIN, "mal", shared, null, null)
                    .andExpect(status().isUnauthorized());
        }

        String expected = fullSummary(login(missing, "mal", shared, null, null));
        assertThat(expected).startsWith("400 ").contains("\"code\":\"CAPTCHA_REQUIRED\"");
        assertThat(fullSummary(login(known, "mal", shared, null, null)))
                .as("cuenta conocida en esta IP, sin cookie").isEqualTo(expected);
        assertThat(fullSummary(login(other, "mal", shared, null, null)))
                .as("otra cuenta existente").isEqualTo(expected);
        assertThat(fullSummary(login(known, PASSWORD, shared, null, null)))
                .as("el titular sin cookie, aun con su contraseña").isEqualTo(expected);
        assertThat(fullSummary(login(missing, "mal", shared, null, null)))
                .as("repetir la sonda no cambia nada").isEqualTo(expected);
    }

    /**
     * Estado, cabeceras (todas, ordenadas por nombre) y cuerpo sin el instante,
     * lo único que cambia entre dos respuestas iguales.
     */
    private String fullSummary(ResultActions result) throws Exception {
        MockHttpServletResponse response = result.andReturn().getResponse();
        ObjectNode body = (ObjectNode) objectMapper.readTree(response.getContentAsByteArray());
        body.remove("timestamp");
        Map<String, List<String>> headers = new TreeMap<>();
        for (String name : response.getHeaderNames()) {
            headers.put(name, response.getHeaders(name));
        }
        return response.getStatus() + " " + headers + " " + body;
    }

    private ResultActions login(String email, String password, String ip, String captchaToken, String deviceCookie)
            throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("email", email);
        body.put("password", password);
        if (captchaToken != null) {
            body.put("captchaToken", captchaToken);
        }
        MockHttpServletRequestBuilder request = post("/api/auth/login")
                .with(r -> {
                    r.setRemoteAddr(ip);
                    return r;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body));
        if (deviceCookie != null) {
            request.cookie(new Cookie(AuthCookieService.DEVICE_COOKIE_NAME, deviceCookie));
        }
        return mockMvc.perform(request);
    }

    private User createUser() {
        String name = "captchasenal" + SEQUENCE.incrementAndGet();
        User user = new User();
        user.setEmailVerifiedAt(Instant.now());
        user.setUsername(name);
        user.setEmail(name + DOMAIN);
        user.setPassword(passwordEncoder.encode(PASSWORD));
        user.setRole(Role.USER);
        user.setCreatedAt(Instant.now());
        return userRepository.save(user);
    }

    private static String nextIp() {
        int n = IP_SEQUENCE.getAndIncrement();
        return "10.253." + (n / 250) + "." + (n % 250 + 1);
    }
}
