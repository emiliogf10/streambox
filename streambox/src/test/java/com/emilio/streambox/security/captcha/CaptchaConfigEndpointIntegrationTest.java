package com.emilio.streambox.security.captcha;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.head;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import jakarta.servlet.http.Cookie;

/**
 * {@code GET /api/auth/captcha} con el CAPTCHA activado: público (sin sesión),
 * también con {@code HEAD}, solo lectura y nunca con la clave secreta. Sin su
 * regla en {@code SecurityConfig} caería en {@code anyRequest().authenticated()}
 * y respondería 401. El caso desactivado está en
 * {@link CaptchaConfigEndpointDisabledIntegrationTest}.
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@TestPropertySource(properties = {
        "streambox.captcha.enabled=true",
        "streambox.captcha.site-key=" + CaptchaConfigEndpointIntegrationTest.SITE_KEY,
        "streambox.captcha.secret-key=" + CaptchaConfigEndpointIntegrationTest.SECRET_KEY
})
class CaptchaConfigEndpointIntegrationTest {

    static final String SITE_KEY = "1x00000000000000000000AA";
    static final String SECRET_KEY = "1x0000000000000000000000000000000AA";

    @Autowired private MockMvc mockMvc;

    @Test
    void esPublicoYDaLaClaveDeSitioPeroNuncaLaSecreta() throws Exception {
        String body = mockMvc.perform(get("/api/auth/captcha"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true))
                .andExpect(jsonPath("$.siteKey").value(SITE_KEY))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain(SECRET_KEY).doesNotContainIgnoringCase("secret");
        assertThat(body).isEqualTo("{\"enabled\":true,\"siteKey\":\"" + SITE_KEY + "\"}");
    }

    /** Una cookie de sesión caducada o falsa no lo cierra: sigue siendo público. */
    @Test
    void conUnaCookieDeSesionNoValidaSigueSiendoPublico() throws Exception {
        mockMvc.perform(get("/api/auth/captcha").cookie(new Cookie("streambox_token", "no-es-un-jwt")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(true));
    }

    /**
     * HEAD lo atiende el {@code @GetMapping} y necesita su propia regla. (El
     * cuerpo lo descarta Tomcat; MockMvc lo conserva, así que no se mira aquí.)
     */
    @Test
    void headTambienEsPublico() throws Exception {
        mockMvc.perform(head("/api/auth/captcha")).andExpect(status().isOk());
    }

    /** Solo lectura: cualquier otro método sin sesión pide autenticarse. */
    @Test
    void otroMetodoSinSesionEsUn401() throws Exception {
        mockMvc.perform(post("/api/auth/captcha").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }
}
