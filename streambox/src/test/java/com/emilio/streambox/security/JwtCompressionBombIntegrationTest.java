package com.emilio.streambox.security;

import static com.emilio.streambox.security.JwtCompressionBombs.MAX_REJECTION_BYTES;
import static com.emilio.streambox.security.JwtCompressionBombs.allocatedBytes;
import static com.emilio.streambox.security.JwtCompressionBombs.bomb;
import static com.emilio.streambox.security.JwtCompressionBombs.hmacKey;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.stream.Stream;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import io.jsonwebtoken.Jwts;
import jakarta.servlet.http.Cookie;

/**
 * Las bombas de {@link JwtCompressionBombTest} enviadas por HTTP, a través del
 * {@link JwtAuthenticationFilter} y con el {@link JwtService} que configura
 * Spring.
 *
 * <p>
 * El filtro lee el token en cualquier ruta, también en las públicas, así que
 * un anónimo puede hacer que se analice. Debe tratarse como cualquier token no
 * válido: 401 en una ruta protegida, respuesta normal en una pública y nunca
 * un 500 ni memoria gastada en descomprimir.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class JwtCompressionBombIntegrationTest {

    private static final String PROTECTED = "/api/users/me";
    private static final String PUBLIC = "/api/auth/captcha";

    @Autowired private MockMvc mockMvc;

    /** Una bomba firmada, una sin firmar y la cifrada con RSA que describe el aviso. */
    static Stream<Named<String>> bombs() {
        var rsa = Jwts.SIG.RS256.keyPair().build();
        return Stream.of(
                Named.of("JWS con firma no válida", bomb(Jwts.ZIP.GZIP)
                        .signWith(hmacKey("secreto-del-atacante-de-mas-de-32-caracteres"), Jwts.SIG.HS256)
                        .compact()),
                Named.of("JWT sin firma", bomb(Jwts.ZIP.DEF).compact()),
                Named.of("JWE RSA-OAEP-256", bomb(Jwts.ZIP.DEF)
                        .encryptWith(rsa.getPublic(), Jwts.KEY.RSA_OAEP_256, Jwts.ENC.A256GCM)
                        .compact()));
    }

    /** Por la cabecera y por la cookie, en rutas protegidas y públicas. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("bombs")
    void laBombaEsUnTokenNoValidoMas(String token) throws Exception {

        var cookie = new Cookie(AuthCookieService.COOKIE_NAME, token);

        // La primera petición del contexto carga clases y reserva memoria que
        // no tiene que ver con el token: se hace antes de medir.
        mockMvc.perform(get(PROTECTED)).andExpect(status().isUnauthorized());
        mockMvc.perform(get(PUBLIC)).andExpect(status().isOk());

        long allocated = allocatedBytes(() -> {
            mockMvc.perform(get(PROTECTED).header("Authorization", "Bearer " + token))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.status").value(401));
            mockMvc.perform(get(PROTECTED).cookie(cookie))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.status").value(401));
            mockMvc.perform(get(PUBLIC).cookie(cookie)).andExpect(status().isOk());
        });

        assertTrue(allocated < MAX_REJECTION_BYTES,
                "Las peticiones reservaron " + allocated + " bytes: parece que se descomprimió el token");
    }
}
