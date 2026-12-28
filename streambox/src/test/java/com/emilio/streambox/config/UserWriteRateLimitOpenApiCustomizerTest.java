package com.emilio.streambox.config;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.emilio.streambox.security.ratelimit.RateLimitProperties;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.Paths;
import io.swagger.v3.oas.models.SpecVersion;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;

/**
 * Tests unitarios de {@link UserWriteRateLimitOpenApiCustomizer} sobre un
 * documento construido a mano: casos que la API real no tiene hoy (un 429
 * previo en una ruta afectada, rutas parecidas como {@code /api/users/meh},
 * operaciones sin respuestas), la idempotencia, el orden respecto a
 * {@link ErrorResponseOpenApiCustomizer} y la redacción de la cifra.
 */
class UserWriteRateLimitOpenApiCustomizerTest {

    private static final String ERROR_REF = "#/components/schemas/ErrorResponse";

    private static final RateLimitProperties.Rule SIXTY_PER_MINUTE =
            new RateLimitProperties.Rule(60, Duration.ofMinutes(1));

    private final UserWriteRateLimitOpenApiCustomizer customizer =
            new UserWriteRateLimitOpenApiCustomizer(SIXTY_PER_MINUTE);

    @Test
    void anadeEl429ConCuerpoYRetryAfterEnLasEscriturasPersonales() {
        Operation like = operation("204", "401", "403", "404");
        OpenAPI openApi = document(new Paths()
                .addPathItem("/api/users/me/likes/movies/{movieId}", new PathItem().put(like)));

        customizer.customise(openApi);

        ApiResponse tooMany = like.getResponses().get("429");
        assertTrue(tooMany.getDescription().startsWith("Código RATE_LIMIT_EXCEEDED: demasiadas escrituras "
                + "personales de esta cuenta (60 por minuto"), tooMany.getDescription());
        assertTrue(tooMany.getDescription().contains("salvo PUT /api/users/me/password"));
        assertEquals(ERROR_REF, tooMany.getContent().get("application/json").getSchema().get$ref());
        assertTrue(tooMany.getHeaders().containsKey("Retry-After"));
        // Queda al final, ordenado por código.
        assertEquals(List.of("204", "401", "403", "404", "429"), codes(like));
    }

    @Test
    void cubreLaPropiaRaizYTodosLosMetodosNoSeguros() {
        Operation patch = operation("200");
        Operation post = operation("204");
        Operation delete = operation("204");
        OpenAPI openApi = document(new Paths()
                .addPathItem("/api/users/me", new PathItem().patch(patch).get(operation("200")))
                .addPathItem("/api/users/me/favorites/{movieId}", new PathItem().post(post).delete(delete)));

        customizer.customise(openApi);

        for (Operation operation : List.of(patch, post, delete)) {
            assertTrue(operation.getResponses().containsKey("429"));
        }
    }

    @Test
    void noTocaLecturasNiRutasAjenasNiElCambioDeContrasena() {
        Operation readMe = operation("200");
        Operation headMe = operation("200");
        Operation register = operation("202");
        Operation lookalike = operation("204");
        Operation users = operation("204");
        Operation password = operation("204", "400");
        password.getResponses().addApiResponse("429", new ApiResponse().description("Fallos de la actual"));
        OpenAPI openApi = document(new Paths()
                .addPathItem("/api/users/me/ratings/movies/{movieId}", new PathItem().get(readMe).head(headMe))
                .addPathItem("/api/users", new PathItem().post(register))
                .addPathItem("/api/users/meh", new PathItem().delete(lookalike))
                .addPathItem("/api/users/{id}", new PathItem().delete(users))
                .addPathItem("/api/users/me/password", new PathItem().put(password)));

        customizer.customise(openApi);

        for (Operation operation : List.of(readMe, headMe, register, lookalike, users)) {
            assertFalse(operation.getResponses().containsKey("429"), operation.getResponses()::toString);
        }
        // El 429 de la contraseña conserva su significado: ni texto añadido ni cuerpo.
        ApiResponse passwordLimit = password.getResponses().get("429");
        assertEquals("Fallos de la actual", passwordLimit.getDescription());
        assertNull(passwordLimit.getContent());
        // Y sin rutas personales que documentar no se registra nada.
        assertNull(openApi.getComponents());
    }

    /** Otro método sobre la ruta de la contraseña (ninguno existe hoy) sí cuenta en el filtro. */
    @Test
    void otroMetodoSobreLaRutaDeLaContrasenaSiRecibeEl429() {
        Operation delete = operation("204");
        OpenAPI openApi = document(new Paths()
                .addPathItem("/api/users/me/password", new PathItem().delete(delete)));

        customizer.customise(openApi);

        assertTrue(delete.getResponses().containsKey("429"));
    }

    @Test
    void unA429PrevioNoSeSustituyeSeLeAnadeElCaso() {
        Operation operation = operation("204");
        operation.getResponses().addApiResponse("429", new ApiResponse().description("Otro límite."));
        OpenAPI openApi = document(new Paths().addPathItem("/api/users/me/genres", new PathItem().put(operation)));

        customizer.customise(openApi);
        customizer.customise(openApi); // idempotente: no se repite la frase

        String description = operation.getResponses().get("429").getDescription();
        assertTrue(description.startsWith("Otro límite. También 429 con código RATE_LIMIT_EXCEEDED"), description);
        assertEquals(description.indexOf("escrituras personales"), description.lastIndexOf("escrituras personales"),
                description);
        assertTrue(operation.getResponses().get("429").getHeaders().containsKey("Retry-After"));
    }

    @Test
    void esIdempotenteYDaLoMismoAntesODespuesDeErrorResponse() {
        Operation first = operation("204", "401");
        Operation second = operation("204", "401");
        OpenAPI before = document(new Paths().addPathItem("/api/users/me/favorites", new PathItem().delete(first)));
        OpenAPI after = document(new Paths().addPathItem("/api/users/me/favorites", new PathItem().delete(second)));
        ErrorResponseOpenApiCustomizer errors = new ErrorResponseOpenApiCustomizer();

        customizer.customise(before);
        errors.customise(before);
        customizer.customise(before);

        errors.customise(after);
        customizer.customise(after);

        assertEquals(first.getResponses(), second.getResponses());
        assertEquals(1, first.getResponses().get("429").getHeaders().size());
    }

    @Test
    void unaOperacionSinRespuestasRecibeLaColeccion() {
        Operation operation = new Operation();
        OpenAPI openApi = document(new Paths().addPathItem("/api/users/me", new PathItem().patch(operation)));

        customizer.customise(openApi);

        assertEquals(List.of("429"), codes(operation));
    }

    @Test
    void sinRutasNoFalla() {
        assertDoesNotThrow(() -> customizer.customise(new OpenAPI()));
    }

    @Test
    void describeElLimiteConLaUnidadQueLoDivideExactamente() {
        assertEquals("60 por minuto", describe(60, Duration.ofMinutes(1)));
        assertEquals("5 cada 15 minutos", describe(5, Duration.ofMinutes(15)));
        assertEquals("100 por hora", describe(100, Duration.ofHours(1)));
        assertEquals("100 cada 2 horas", describe(100, Duration.ofHours(2)));
        assertEquals("30 cada 90 segundos", describe(30, Duration.ofSeconds(90)));
        assertEquals("10 por segundo", describe(10, Duration.ofSeconds(1)));
        // Una fracción de segundo se redondea hacia arriba (y nunca a cero).
        assertEquals("10 cada 2 segundos", describe(10, Duration.ofMillis(1500)));
        assertEquals("10 por segundo", describe(10, Duration.ofMillis(200)));
    }

    // ------------------------------------------------------------------
    // Utilidades
    // ------------------------------------------------------------------

    private static String describe(int max, Duration window) {
        return UserWriteRateLimitOpenApiCustomizer.describeLimit(new RateLimitProperties.Rule(max, window));
    }

    private static OpenAPI document(Paths paths) {
        return new OpenAPI().specVersion(SpecVersion.V31).paths(paths);
    }

    private static Operation operation(String... codes) {
        ApiResponses responses = new ApiResponses();
        for (String code : codes) {
            responses.addApiResponse(code, new ApiResponse().description("respuesta " + code));
        }
        return new Operation().responses(responses);
    }

    private static List<String> codes(Operation operation) {
        return new ArrayList<>(operation.getResponses().keySet());
    }
}
