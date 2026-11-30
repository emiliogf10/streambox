package com.emilio.streambox.security.captcha;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * Señal global del CAPTCHA del login («modo ataque»): el <i>credential
 * stuffing</i> con IPs rotadas no repite cuenta ni IP, así que solo lo frena el
 * total de fallos. Tras 3 fallos en toda la aplicación (cada uno con otro email
 * y otra IP), un login nuevo desde una IP nueva necesita CAPTCHA.
 *
 * <p>
 * Un solo test: el contador global es del contexto y lo compartirían.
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
        "streambox.captcha.login.ip-failures=100000",
        "streambox.captcha.login.global-failures=3",
        "streambox.security.rate-limit.lockout.max-failures=5"
})
class CaptchaLoginGlobalSignalIntegrationTest {

    private static final String DOMAIN = "@captcha-global.test";

    @MockitoBean
    private CaptchaVerifier captchaVerifier;

    @Autowired private MockMvc mockMvc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void muchosFallosRepartidosEntreCuentasEIpsActivanElModoAtaque() throws Exception {
        when(captchaVerifier.verify(eq("bueno"), any(), eq(CaptchaAction.LOGIN))).thenReturn(CaptchaVerdict.VALID);
        for (int i = 1; i <= 3; i++) {
            login("robado" + i + DOMAIN, "10.254.0." + i, null)
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.remainingAttempts").value(4));
        }

        login("robado4" + DOMAIN, "10.254.0.4", null)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("CAPTCHA_REQUIRED"));
        login("robado4" + DOMAIN, "10.254.0.4", "bueno")
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.remainingAttempts").value(4));
    }

    private ResultActions login(String email, String ip, String captchaToken) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("email", email);
        body.put("password", "contraseña-robada-de-otra-web");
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
}
