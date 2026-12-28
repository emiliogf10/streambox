package com.emilio.streambox.controller;

import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.lessThanOrEqualTo;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Documentación OpenAPI ({@code /v3/api-docs}) de los cambios de login y
 * registro (revisión independiente de QA).
 *
 * <p>
 * La documentación es parte del contrato: el frontend (u otro cliente) la usa
 * para saber que el 401 del login trae {@code remainingAttempts}, que el 429
 * puede ser {@code ACCOUNT_LOCKED} o {@code RATE_LIMIT_EXCEEDED}, qué reglas
 * tiene la contraseña del registro y que el login no las aplica. Si alguien
 * borra una de estas descripciones o cambia las restricciones del DTO sin
 * querer, estos tests lo detectan.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class AuthOpenApiDocumentationIntegrationTest {

    private static final String LOGIN = "$.paths['/api/auth/login'].post.responses";
    private static final String REGISTER = "$.paths['/api/users'].post.responses";
    private static final String SCHEMAS = "$.components.schemas";

    @Autowired private MockMvc mockMvc;

    @Test
    void elLoginDocumentaRemainingAttemptsYLosDosCodigosDel429() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(LOGIN + "['401'].description").value(allOf(
                        containsString("INVALID_CREDENTIALS"),
                        containsString("remainingAttempts"))))
                .andExpect(jsonPath(LOGIN + "['429'].description").value(allOf(
                        containsString("ACCOUNT_LOCKED"),
                        containsString("RATE_LIMIT_EXCEEDED"),
                        containsString("Retry-After"))))
                .andExpect(jsonPath(LOGIN + "['400'].description").exists());
    }

    /**
     * El refresh documenta sus códigos reales (tarea 29): el frontend decide
     * por ellos si reintenta, si vuelve al login o si espera.
     */
    @Test
    void elRefreshDocumentaSusCodigosReales() throws Exception {
        String refresh = "$.paths['/api/auth/refresh'].post";
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(refresh + ".responses['204'].description").exists())
                .andExpect(jsonPath(refresh + ".responses['401'].description")
                        .value(containsString("SESSION_EXPIRED")))
                .andExpect(jsonPath(refresh + ".responses['403'].description")
                        .value(allOf(containsString("CSRF_REJECTED"), containsString("X-Requested-With"))))
                .andExpect(jsonPath(refresh + ".responses['429'].description").value(allOf(
                        containsString("RATE_LIMIT_EXCEEDED"), containsString("Retry-After"))))
                .andExpect(jsonPath(refresh + ".description").value(allOf(
                        containsString("streambox_refresh"), containsString("10 segundos"))));
    }

    /**
     * El logout documenta que revoca la sesión y que exige la cabecera CSRF
     * (403 {@code CSRF_REJECTED}): un cliente que no la mande debe saber por
     * qué no se le cierra la sesión.
     */
    @Test
    void elLogoutDocumentaQueRevocaLaSesionYExigeLaCabeceraCsrf() throws Exception {
        String logout = "$.paths['/api/auth/logout'].post";
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(logout + ".description").value(allOf(
                        containsString("Revoca"), containsString("streambox_refresh"),
                        containsString("15 minutos"), containsString("X-Requested-With: StreamBox"))))
                .andExpect(jsonPath(logout + ".responses['403'].description")
                        .value(allOf(containsString("CSRF_REJECTED"), containsString("X-Requested-With"))));
    }

    /**
     * El logout documenta su 500: si la base de datos falla no se borran las
     * cookies, y el cliente necesita saberlo para reintentar en lugar de dar
     * la sesión por cerrada. El cuerpo es el {@code ErrorResponse} de siempre.
     */
    @Test
    void elLogoutDocumentaSu500SinBorrarLasCookies() throws Exception {
        String logout500 = "$.paths['/api/auth/logout'].post.responses['500']";
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(logout500 + ".description").value(allOf(
                        containsString("INTERNAL_ERROR"), containsString("No se borran las cookies"),
                        containsString("reintentar"))))
                .andExpect(jsonPath(logout500 + ".content['application/json'].schema['$ref']")
                        .value("#/components/schemas/ErrorResponse"));
    }

    /**
     * {@code RATE_LIMIT_EXCEEDED} no es solo de login y registro: el refresh
     * también lo devuelve (30 renovaciones por minuto e IP).
     */
    @Test
    void elCodigoRateLimitExceededIncluyeElRefresh() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(SCHEMAS + ".ErrorResponse.properties.code.description").value(
                        containsString("RATE_LIMIT_EXCEEDED (429): demasiadas peticiones de login, registro, "
                                + "renovación de sesión (POST /api/auth/refresh)")));
    }

    /**
     * El esquema común también debe mencionar el límite general de escrituras
     * personales ({@code UserWriteRateLimitingFilter}): sin esa frase, quien
     * lea solo la descripción de {@code code} creería que un 429 en
     * {@code /api/users/me/**} solo puede venir del cambio de contraseña.
     */
    @Test
    void elCodigoRateLimitExceededIncluyeLasEscriturasPersonales() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(SCHEMAS + ".ErrorResponse.properties.code.description").value(
                        containsString("o demasiadas escrituras personales de la misma cuenta (60 por "
                                + "minuto en las peticiones no seguras de /api/users/me y lo que cuelga de "
                                + "ella, salvo PUT /api/users/me/password)")));
    }

    /**
     * Las cookies que leen login, refresh y logout siguen documentadas como
     * parámetros {@code in: cookie} opcionales. Ya no se declaran con
     * {@code @CookieValue} (decodificaba el valor y un {@code %} mal formado
     * daba 500, incidencia QA-DC-1), sino con {@code @Parameter} en el método:
     * si alguien lo quita, la documentación perdería las cookies sin que nada
     * más fallara.
     */
    @Test
    void lasCookiesDeLoginRefreshYLogoutSiguenDocumentadas() throws Exception {
        // springdoc omite «required: false» (es el valor por defecto de OpenAPI):
        // se comprueba que ninguno de esos parámetros sea obligatorio.
        String params = ".post.parameters[?(@.in == 'cookie' && @.name == '%s')].name";
        String required = ".post.parameters[?(@.required == true)]";
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/auth/login']" + params.formatted("streambox_device"))
                        .value(hasItem("streambox_device")))
                .andExpect(jsonPath("$.paths['/api/auth/refresh']" + params.formatted("streambox_refresh"))
                        .value(hasItem("streambox_refresh")))
                .andExpect(jsonPath("$.paths['/api/auth/logout']" + params.formatted("streambox_refresh"))
                        .value(hasItem("streambox_refresh")))
                .andExpect(jsonPath("$.paths['/api/auth/login']" + required).isEmpty())
                .andExpect(jsonPath("$.paths['/api/auth/refresh']" + required).isEmpty())
                .andExpect(jsonPath("$.paths['/api/auth/logout']" + required).isEmpty());
    }

    @Test
    void elRegistroDocumentaLaPoliticaDeContrasenas() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(REGISTER + "['400'].description").value(allOf(
                        containsString("12 y 64"),
                        containsString("72 bytes"),
                        containsString("común"))))
                .andExpect(jsonPath(SCHEMAS + ".CreateUserRequest.required").value(hasItem("password")))
                .andExpect(jsonPath(SCHEMAS + ".CreateUserRequest.properties.password.minLength").value(12))
                .andExpect(jsonPath(SCHEMAS + ".CreateUserRequest.properties.password.maxLength").value(64))
                .andExpect(jsonPath(SCHEMAS + ".CreateUserRequest.properties.password.description").value(allOf(
                        containsString("72 bytes"),
                        containsString("nombre de usuario"))));
    }

    /**
     * El login no aplica la política del registro: su contraseña no debe
     * documentar mínimo de 12 ni máximo de 64 (las cuentas antiguas tienen
     * contraseñas de 8 caracteres). Su único máximo es el tope de 1024 contra
     * cuerpos enormes, que no es una regla de la política.
     */
    @Test
    void elLoginNoDocumentaLaLongitudDelRegistro() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(SCHEMAS + ".LoginRequest.properties.password.minLength")
                        .value(lessThanOrEqualTo(1)))
                .andExpect(jsonPath(SCHEMAS + ".LoginRequest.properties.password.maxLength").value(1024));
    }

    @Test
    void lasUrlsDePeliculaDocumentanSuLongitudMaxima() throws Exception {
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(SCHEMAS + ".MovieRequest.properties.imageUrl.maxLength").value(500))
                .andExpect(jsonPath(SCHEMAS + ".MovieRequest.properties.videoUrl.maxLength").value(500))
                .andExpect(jsonPath(SCHEMAS + ".MovieRequest.properties.trailerUrl.maxLength").value(500))
                // La portada es obligatoria; el vídeo y el tráiler, opcionales desde la V6
                .andExpect(jsonPath(SCHEMAS + ".MovieRequest.required").value(allOf(
                        hasItem("imageUrl"), not(hasItem("videoUrl")), not(hasItem("trailerUrl")))));
    }

    /**
     * «He olvidado mi contraseña» documenta sus códigos reales: el 202 fijo,
     * los dos 400 distintos de la confirmación ({@code INVALID_RESET_TOKEN},
     * que obliga a pedir otro enlace, y {@code VALIDATION_ERROR} en
     * {@code newPassword}, con el que el token sigue valiendo) y el 429 por IP.
     *
     * <p>
     * Comprueba además los {@code operationId}. Al regenerar
     * {@code docs/api/openapi.yaml} con el método llamado {@code confirm}, el
     * de la confirmación del correo pasó de {@code confirm} a
     * {@code confirm_1} (springdoc desambigua así los nombres repetidos), un
     * cambio de contrato para cualquier cliente generado. Este test falla si
     * vuelve a pasar.
     * </p>
     */
    @Test
    void elRestablecimientoDocumentaSusCodigosYNoCambiaElOperationIdDeLaVerificacion() throws Exception {
        String request = "$.paths['/api/auth/password-reset'].post";
        String confirm = "$.paths['/api/auth/password-reset/confirm'].post";
        mockMvc.perform(get("/v3/api-docs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath(request + ".operationId").value("requestPasswordReset"))
                .andExpect(jsonPath(confirm + ".operationId").value("confirmPasswordReset"))
                .andExpect(jsonPath("$.paths['/api/auth/email-verification'].post.operationId").value("confirm"))
                .andExpect(jsonPath(request + ".responses['202'].description").value(
                        containsString("Si hay una cuenta con ese correo")))
                .andExpect(jsonPath(request + ".responses['400'].description").value(
                        containsString("validationErrors.email")))
                .andExpect(jsonPath(request + ".responses['429'].description").value(allOf(
                        containsString("RATE_LIMIT_EXCEEDED"), containsString("Retry-After"))))
                .andExpect(jsonPath(confirm + ".responses['204'].description").exists())
                .andExpect(jsonPath(confirm + ".responses['400'].description").value(allOf(
                        containsString("INVALID_RESET_TOKEN"),
                        containsString("validationErrors.newPassword"),
                        containsString("el token sigue valiendo"))))
                .andExpect(jsonPath(confirm + ".responses['429'].description").value(allOf(
                        containsString("RATE_LIMIT_EXCEEDED"), containsString("Retry-After"))))
                .andExpect(jsonPath(SCHEMAS + ".PasswordResetConfirmRequest.properties.newPassword.minLength")
                        .value(12))
                .andExpect(jsonPath(SCHEMAS + ".PasswordResetConfirmRequest.properties.newPassword.maxLength")
                        .value(64))
                .andExpect(jsonPath(SCHEMAS + ".ErrorResponse.properties.code.enum")
                        .value(hasItem("INVALID_RESET_TOKEN")));
    }
}
