package com.emilio.streambox.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.emilio.streambox.security.ratelimit.RateLimitProperties;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * El 429 del límite de escrituras personales ({@code UserWriteRateLimitingFilter})
 * aparece en el OpenAPI real ({@code /v3/api-docs}) exactamente en las
 * operaciones que el filtro cuenta, con {@code Retry-After} y el cuerpo
 * {@code ErrorResponse}.
 *
 * <p>
 * Desajuste que protege: el filtro corta con 429 las escrituras bajo
 * {@code /api/users/me}, pero ningún controlador lo documentaba. La lista de
 * operaciones esperadas está escrita a mano a propósito: si alguien añade un
 * endpoint personal nuevo, este test le obliga a mirar si debe contar (y a
 * añadirlo aquí), y si el personalizador dejase de cubrir alguno, falla.
 * </p>
 */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
class OpenApiUserWriteRateLimitDocumentationIntegrationTest {

    private static final String ERROR_REF = "#/components/schemas/ErrorResponse";

    private static final String MARKER = UserWriteRateLimitOpenApiCustomizer.MARKER;

    /** Las operaciones que cuenta el filtro (todas las escrituras de /api/users/me salvo PUT /password). */
    private static final Set<String> EXPECTED = new TreeSet<>(List.of(
            "PATCH /api/users/me",
            "PUT /api/users/me/ratings/movies/{movieId}",
            "DELETE /api/users/me/ratings/movies/{movieId}",
            "PUT /api/users/me/ratings/series/{seriesId}",
            "DELETE /api/users/me/ratings/series/{seriesId}",
            "PUT /api/users/me/likes/movies/{movieId}",
            "DELETE /api/users/me/likes/movies/{movieId}",
            "PUT /api/users/me/likes/series/{seriesId}",
            "DELETE /api/users/me/likes/series/{seriesId}",
            "PUT /api/users/me/progress/movies/{movieId}",
            "PUT /api/users/me/progress/episodes/{episodeId}",
            "DELETE /api/users/me/continue-watching/movies/{movieId}",
            "DELETE /api/users/me/continue-watching/series/{seriesId}",
            "POST /api/users/me/favorites/{movieId}",
            "DELETE /api/users/me/favorites/{movieId}",
            "POST /api/users/me/favorites/by-title",
            "DELETE /api/users/me/favorites/by-title",
            "DELETE /api/users/me/favorites",
            "POST /api/users/me/favorites/series/{seriesId}",
            "DELETE /api/users/me/favorites/series/{seriesId}",
            "DELETE /api/users/me/favorites/series",
            "PUT /api/users/me/genres"));

    @Autowired private MockMvc mockMvc;

    @Autowired private RateLimitProperties rateLimits;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /** El 429 del límite está en esas operaciones y en ninguna otra. */
    @Test
    void el429DelLimiteApareceExactamenteEnLasEscriturasPersonales() throws Exception {
        Set<String> documented = new TreeSet<>();

        for (Operation operation : operations(apiDocs())) {
            if (operation.node().at("/responses/429/description").asString().contains(MARKER)) {
                documented.add(operation.toString());
            }
        }

        assertEquals(EXPECTED, documented);
    }

    /** Cada uno lleva el código, la cifra configurada, Retry-After y ErrorResponse. */
    @Test
    void cada429LlevaRetryAfterYErrorResponse() throws Exception {
        String limit = UserWriteRateLimitOpenApiCustomizer.describeLimit(rateLimits.userWrites());
        List<String> problems = new ArrayList<>();

        for (Operation operation : operations(apiDocs())) {
            if (!EXPECTED.contains(operation.toString())) {
                continue;
            }
            JsonNode tooMany = operation.node().at("/responses/429");
            String description = tooMany.path("description").asString();
            JsonNode retryAfter = tooMany.at("/headers/Retry-After");

            if (!description.startsWith("Código RATE_LIMIT_EXCEEDED") || !description.contains(limit)) {
                problems.add(operation + ": descripción inesperada (" + description + ")");
            }
            if (!retryAfter.path("required").asBoolean() || !"integer".equals(retryAfter.at("/schema/type")
                    .asString()) || retryAfter.at("/schema/minimum").asInt() != 1) {
                problems.add(operation + ": falta la cabecera Retry-After (" + tooMany + ")");
            }
            if (!ERROR_REF.equals(tooMany.at("/content/application~1json/schema/$ref").asString())) {
                problems.add(operation + ": el 429 debe documentar ErrorResponse");
            }
        }

        assertTrue(problems.isEmpty(), () -> String.join("\n", problems));
    }

    /**
     * El cambio de contraseña conserva su propio 429, que documenta solo sus
     * dos límites ({@code PasswordChangeAttemptService}: tope de intentos
     * totales y fallos de la contraseña actual). El filtro general no lo
     * cuenta, así que su frase no debe aparecer.
     */
    @Test
    void elCambioDeContrasenaConservaSuPropio429() throws Exception {
        JsonNode tooMany = apiDocs().at("/paths/~1api~1users~1me~1password/put/responses/429");
        String description = tooMany.path("description").asString();

        assertTrue(description.startsWith("Código RATE_LIMIT_EXCEEDED: demasiados intentos de cambiar la "
                + "contraseña (10 cada 15 minutos por cuenta, sea cual sea el resultado)"), description);
        assertTrue(description.contains("con la contraseña actual incorrecta (5 cada 15 minutos)"), description);
        assertFalse(description.contains(MARKER), description);
        assertTrue(tooMany.at("/headers/Retry-After").isObject(), tooMany::toString);
    }

    /** Las lecturas de /api/users/me no tienen ningún 429: el filtro no las cuenta. */
    @Test
    void lasLecturasPersonalesNoTienen429() throws Exception {
        List<String> reads = new ArrayList<>();

        for (Operation operation : operations(apiDocs())) {
            if (operation.path().equals("/api/users/me") || operation.path().startsWith("/api/users/me/")) {
                if (Set.of("get", "head").contains(operation.method())) {
                    reads.add(operation.toString());
                    assertTrue(operation.node().at("/responses/429").isMissingNode(), operation::toString);
                }
            }
        }

        assertTrue(reads.size() > 5, "Se esperaban más de 5 lecturas personales y hay " + reads);
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    /** Una operación del documento: ruta, método HTTP (en minúsculas) y su nodo JSON. */
    private record Operation(String path, String method, JsonNode node) {

        @Override
        public String toString() {
            return method.toUpperCase() + " " + path;
        }
    }

    private static List<Operation> operations(JsonNode apiDocs) {
        List<Operation> operations = new ArrayList<>();
        for (Map.Entry<String, JsonNode> path : apiDocs.path("paths").properties()) {
            for (Map.Entry<String, JsonNode> operation : path.getValue().properties()) {
                operations.add(new Operation(path.getKey(), operation.getKey(), operation.getValue()));
            }
        }
        return operations;
    }

    private JsonNode apiDocs() throws Exception {
        return objectMapper.readTree(mockMvc.perform(get("/v3/api-docs")).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8));
    }
}
