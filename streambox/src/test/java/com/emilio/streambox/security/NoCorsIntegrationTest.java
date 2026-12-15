package com.emilio.streambox.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

/**
 * Blinda la decisión de diseño de que <strong>la API no tiene CORS</strong>
 * (punto S12 del plan).
 *
 * <p>
 * Hoy el navegador solo habla con el mismo origen (el proxy de Vite en
 * desarrollo y nginx en Docker), así que no hace falta abrir nada. Y no es solo
 * comodidad: varias defensas <em>cuentan</em> con que no haya CORS. La defensa
 * CSRF exige la cabecera {@code X-Requested-With}, que otra web solo podría
 * poner si un <em>preflight</em> se lo autorizara; el
 * {@code RateLimitingFilter} no cuenta las peticiones «simples» (las que no
 * necesitan preflight) porque otra web podría enviarlas desde el navegador de
 * la víctima. Si alguien añadiera un {@code @CrossOrigin}, un
 * {@code CorsConfigurationSource} o un {@code CorsFilter} «para que funcione el
 * frontend», estas dos defensas dejarían de proteger sin que ningún otro test
 * fallara. Estos tests hacen que ese cambio sea una decisión consciente: quien
 * lo haga tendrá que leer este Javadoc y el apartado de CORS del manual.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class NoCorsIntegrationTest {

    /** Un origen ajeno cualquiera: el que usaría una web maliciosa. */
    private static final String FOREIGN_ORIGIN = "https://evil.example";

    @Autowired private MockMvc mockMvc;
    @Autowired private ApplicationContext context;

    /**
     * No existe ninguna configuración de CORS en el contexto. Es la comprobación
     * más directa: detecta el cambio aunque ninguna ruta de las de abajo lo
     * refleje todavía (por ejemplo, un {@code CorsConfigurationSource} que Spring
     * Security aún no hubiera enganchado).
     */
    @Test
    void elContextoNoDefineNingunaConfiguracionDeCors() {
        assertEquals(List.of(), List.of(context.getBeanNamesForType(CorsConfigurationSource.class)),
                "No debe haber ningún CorsConfigurationSource: la API no admite orígenes ajenos");
        assertEquals(List.of(), List.of(context.getBeanNamesForType(CorsFilter.class)),
                "No debe haber ningún CorsFilter: la API no admite orígenes ajenos");
    }

    /**
     * Un <em>preflight</em> (el {@code OPTIONS} con el que el navegador pregunta
     * si puede enviar una petición «no simple») nunca recibe permiso: ni
     * {@code Access-Control-Allow-Origin} ni ninguna otra cabecera
     * {@code Access-Control-*}. Sin ellas, el navegador bloquea la petición real,
     * que es lo que protege a la cabecera {@code X-Requested-With}.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "/api/auth/login",
            "/api/auth/register",
            "/api/auth/refresh",
            "/api/auth/logout",
            "/api/auth/password-reset",
            "/api/auth/email-verification",
            "/api/users/me",
            "/api/users/me/password",
            "/api/movies",
            "/api/series",
            "/api/genres",
            "/api/admin/e2e/emails"
    })
    void unPreflightDeUnOrigenAjenoNuncaRecibeCabecerasCors(String path) throws Exception {
        MvcResult result = mockMvc.perform(options(path)
                .header(HttpHeaders.ORIGIN, FOREIGN_ORIGIN)
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "POST")
                .header(HttpHeaders.ACCESS_CONTROL_REQUEST_HEADERS, "content-type,x-requested-with"))
                .andReturn();

        assertNoCorsHeaders(path + " (preflight)", result);
        // Sin sesión, ningún preflight puede acabar en éxito: sería la señal de
        // que alguien lo ha dejado pasar.
        assertTrue(result.getResponse().getStatus() >= 400,
                path + ": el preflight no debe prosperar, pero respondió "
                        + result.getResponse().getStatus());
    }

    /**
     * Una petición real con {@code Origin} ajeno tampoco recibe cabeceras CORS,
     * ni en una ruta pública (login), ni en una protegida, ni en una que no existe.
     * Así, aunque la petición llegara al servidor, el navegador no dejaría a la
     * web ajena leer la respuesta.
     */
    @Test
    void unaPeticionConOrigenAjenoNuncaRecibeCabecerasCors() throws Exception {
        MvcResult login = mockMvc.perform(post("/api/auth/login")
                .header(HttpHeaders.ORIGIN, FOREIGN_ORIGIN)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"email\":\"nadie@example.com\",\"password\":\"incorrecta\"}"))
                .andReturn();
        assertNoCorsHeaders("POST /api/auth/login", login);

        MvcResult protegida = mockMvc.perform(get("/api/users/me")
                .header(HttpHeaders.ORIGIN, FOREIGN_ORIGIN))
                .andReturn();
        assertNoCorsHeaders("GET /api/users/me", protegida);

        MvcResult inexistente = mockMvc.perform(get("/api/no-existe")
                .header(HttpHeaders.ORIGIN, FOREIGN_ORIGIN))
                .andReturn();
        assertNoCorsHeaders("GET /api/no-existe", inexistente);
    }

    /**
     * Ni siquiera el propio origen de la aplicación recibe cabeceras CORS: el
     * mismo origen no las necesita (por eso no hay nada que «abrir» para el
     * frontend), y que no aparezcan evita que una lista de orígenes permitidos
     * «de comodidad» se cuele sin que nadie lo decida.
     */
    @Test
    void ningunOrigenRecibeCabecerasCorsNiSiquieraLocalhost() throws Exception {
        for (String origin : List.of("http://localhost:5173", "http://localhost:8088", "http://127.0.0.1:8088")) {
            MvcResult result = mockMvc.perform(get("/api/users/me").header(HttpHeaders.ORIGIN, origin))
                    .andReturn();
            assertNoCorsHeaders("GET /api/users/me desde " + origin, result);
        }
    }

    private static void assertNoCorsHeaders(String what, MvcResult result) {
        for (String name : result.getResponse().getHeaderNames()) {
            assertTrue(!name.toLowerCase().startsWith("access-control-"),
                    what + ": no debe llevar cabeceras CORS, pero lleva " + name + "="
                            + result.getResponse().getHeader(name));
        }
    }
}
