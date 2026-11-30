package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.emilio.streambox.dto.AcceptedResponse;
import com.emilio.streambox.email.MemoryEmailSender;
import com.emilio.streambox.exception.CaptchaInvalidException;
import com.emilio.streambox.exception.CaptchaRequiredException;
import com.emilio.streambox.exception.CaptchaUnavailableException;
import com.emilio.streambox.repository.UserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Registro ({@code POST /api/users}) con el CAPTCHA activado.
 *
 * <p>
 * El verificador es un doble ({@link MockitoBean}): nunca se llama a
 * Cloudflare. Se comprueba que sin token, con uno malo o con Cloudflare caído
 * no se crea nada ni se envía ningún correo, que con uno bueno el registro
 * sigue igual (202) y que el CAPTCHA se mira <b>antes</b> que el correo y el
 * nombre: un nombre ya ocupado sin token da el error del CAPTCHA, no el 409.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "streambox.captcha.enabled=true",
        "streambox.captcha.site-key=1x00000000000000000000AA",
        "streambox.captcha.secret-key=1x0000000000000000000000000000000AA"
})
class CaptchaRegistrationIntegrationTest {

    private static final String DOMAIN = "@captcha-registro.test";
    private static final String PASSWORD = "una frase larga para el registro";
    private static final String IP = "198.51.100.23";
    private static final AtomicInteger SEQUENCE = new AtomicInteger();

    @MockitoBean
    private CaptchaVerifier captchaVerifier;

    @Autowired private MockMvc mockMvc;
    @Autowired private UserRepository userRepository;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MemoryEmailSender inbox;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        cleanUp();
        inbox.clear();
        reset(captchaVerifier);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM users WHERE email LIKE ?", "%" + DOMAIN);
        jdbc.update("DELETE FROM username_reservations");
    }

    private ResultActions register(String email, String username, String captchaToken) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("username", username);
        body.put("email", email);
        body.put("password", PASSWORD);
        if (captchaToken != null) {
            body.put("captchaToken", captchaToken);
        }
        return mockMvc.perform(post("/api/users")
                .with(request -> {
                    request.setRemoteAddr(IP);
                    return request;
                })
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body)));
    }

    private static String nextName() {
        return "captcha" + SEQUENCE.incrementAndGet();
    }

    private void assertNothingCreated(String email) {
        assertThat(userRepository.findByEmail(email)).isEmpty();
        assertThat(inbox.sentTo(email)).isEmpty();
    }

    @Test
    void sinTokenResponde400CaptchaRequiredYNoCreaNada() throws Exception {
        String name = nextName();
        String email = name + DOMAIN;

        register(email, name, null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_REQUIRED"))
                .andExpect(jsonPath("$.message").value(CaptchaRequiredException.MESSAGE));
        register(email, name, "")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_REQUIRED"));

        assertNothingCreated(email);
        verify(captchaVerifier, never()).verify(any(), any(), any());
    }

    @Test
    void conUnTokenMaloResponde400CaptchaInvalidYNoCreaNada() throws Exception {
        String name = nextName();
        String email = name + DOMAIN;
        when(captchaVerifier.verify("malo", IP, CaptchaAction.REGISTER)).thenReturn(CaptchaVerdict.INVALID);

        register(email, name, "malo")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_INVALID"))
                .andExpect(jsonPath("$.message").value(CaptchaInvalidException.MESSAGE));

        assertNothingCreated(email);
    }

    @Test
    void conCloudflareCaidoResponde503YNoCreaNada() throws Exception {
        String name = nextName();
        String email = name + DOMAIN;
        when(captchaVerifier.verify(any(), any(), any())).thenReturn(CaptchaVerdict.UNAVAILABLE);

        register(email, name, "bueno")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("CAPTCHA_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value(CaptchaUnavailableException.MESSAGE));

        assertNothingCreated(email);
    }

    @Test
    void conUnTokenBuenoElRegistroSigueIgualYEnviaLaIpYLaAccion() throws Exception {
        String name = nextName();
        String email = name + DOMAIN;
        when(captchaVerifier.verify("bueno", IP, CaptchaAction.REGISTER)).thenReturn(CaptchaVerdict.VALID);

        register(email, name, "bueno")
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.message").value(AcceptedResponse.REGISTRATION_MESSAGE));

        assertThat(userRepository.findByEmail(email)).isPresent();
        assertThat(inbox.sentTo(email)).hasSize(1);
        verify(captchaVerifier).verify(eq("bueno"), eq(IP), eq(CaptchaAction.REGISTER));
    }

    /**
     * El CAPTCHA va antes que cualquier consulta: con un nombre ya ocupado, sin
     * token, la respuesta es la del CAPTCHA y no el 409 (que revelaría el
     * nombre sin haber pasado el reto).
     */
    @Test
    void elCaptchaSeCompruebaAntesQueElNombreOcupado() throws Exception {
        String name = nextName();
        when(captchaVerifier.verify(any(), any(), any())).thenReturn(CaptchaVerdict.VALID);
        register(name + DOMAIN, name, "bueno").andExpect(status().isAccepted());

        register("otro-" + name + DOMAIN, name, null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_REQUIRED"));
        when(captchaVerifier.verify(any(), any(), any())).thenReturn(CaptchaVerdict.INVALID);
        register("otro-" + name + DOMAIN, name, "malo")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_INVALID"));
    }

    /** Los errores de validación del formulario no gastan el token (no se llama a Cloudflare). */
    @Test
    void unFormularioInvalidoNoLlegaAComprobarElCaptcha() throws Exception {
        register("no-es-un-email", nextName(), "bueno")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        verify(captchaVerifier, never()).verify(any(), any(), any());
    }
}
