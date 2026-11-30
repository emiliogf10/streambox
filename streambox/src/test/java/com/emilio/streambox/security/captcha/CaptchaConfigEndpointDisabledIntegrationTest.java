package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Con la configuración del perfil {@code test} (CAPTCHA desactivado, el mismo
 * contexto que la mayoría de suites): el endpoint de configuración lo dice y
 * un registro con un {@code captchaToken} cualquiera se acepta sin mirarlo.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class CaptchaConfigEndpointDisabledIntegrationTest {

    @Autowired private MockMvc mockMvc;

    @Test
    void diceQueEstaDesactivadoYSinClave() throws Exception {
        String body = mockMvc.perform(get("/api/auth/captcha"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).isEqualTo("{\"enabled\":false,\"siteKey\":null}");
    }

    /** Desactivado, el token se ignora: ni se exige ni se valida (el formulario manda). */
    @Test
    void desactivadoUnLoginConTokenSeIgnoraElToken() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .with(request -> {
                            request.setRemoteAddr("10.250.9.1");
                            return request;
                        })
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"email\":\"nadie@captcha-desactivado.test\",\"password\":\"mal\","
                                + "\"captchaToken\":\"cualquier-cosa\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }
}
