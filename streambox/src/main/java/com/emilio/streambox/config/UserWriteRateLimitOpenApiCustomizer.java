package com.emilio.streambox.config;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import org.springdoc.core.customizers.GlobalOpenApiCustomizer;

import com.emilio.streambox.security.SecurityConfig;
import com.emilio.streambox.security.ratelimit.RateLimitProperties;
import com.emilio.streambox.security.ratelimit.UserWriteRateLimitingFilter;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;

/**
 * Documenta el 429 {@code RATE_LIMIT_EXCEEDED} del límite de escrituras
 * personales ({@link UserWriteRateLimitingFilter}) en todas las operaciones
 * que ese filtro cuenta.
 *
 * <p>
 * <b>Problema que resuelve.</b> El filtro corta con 429 y {@code Retry-After}
 * cualquier escritura bajo {@value UserWriteRateLimitingFilter#ME_PATH} cuando
 * una cuenta supera su presupuesto, pero ningún controlador lo anota: quien
 * generase un cliente desde el OpenAPI no sabría que un «me gusta» o un
 * guardado de progreso pueden responder así ni que deben esperar lo que diga
 * {@code Retry-After}.
 * </p>
 *
 * <p>
 * <b>Por qué una regla global y no {@code @ApiResponse(429)} en cada
 * método.</b> Son más de veinte operaciones repartidas en seis controladores,
 * y la regla no la decide cada endpoint sino el filtro, por ruta y método. Con
 * anotaciones bastaría olvidarla en un endpoint nuevo bajo
 * {@code /api/users/me} para que la documentación mintiera. Aquí la regla se
 * escribe una sola vez y con <b>las mismas constantes que usa el filtro</b>
 * ({@link UserWriteRateLimitingFilter#ME_PATH} y
 * {@link SecurityConfig#PASSWORD_PATH}), así que el filtro y la documentación
 * no se pueden separar sin que cambie una constante compartida.
 * </p>
 *
 * <p>
 * <b>Qué operaciones reciben el 429</b> (el mismo criterio que el filtro):
 * </p>
 * <ul>
 *   <li>Ruta {@value UserWriteRateLimitingFilter#ME_PATH} o cualquiera que
 *       cuelgue de ella (no {@code /api/users} ni {@code /api/users/meh}).
 *       Las claves del documento son las plantillas de los controladores
 *       ({@code /api/users/me/likes/movies/{movieId}}), así que basta comparar
 *       el prefijo; las variantes codificadas que el filtro también reconoce
 *       no existen en el documento.</li>
 *   <li>Método no seguro: todo salvo {@code GET}, {@code HEAD},
 *       {@code OPTIONS} y {@code TRACE}.</li>
 *   <li>Excepto {@code PUT} {@value SecurityConfig#PASSWORD_PATH}: el filtro
 *       no lo cuenta, y su 429 documenta los límites propios del cambio de
 *       contraseña ({@code PasswordChangeAttemptService}: tope de intentos
 *       totales y fallos de la contraseña actual), que deben seguir siendo los
 *       únicos que explica.</li>
 * </ul>
 *
 * <p>
 * <b>Si la operación ya documenta un 429</b> (hoy ninguna de las afectadas),
 * no se sustituye: una respuesta solo puede tener una entrada por código, así
 * que se añade una frase a su descripción, igual que hace
 * {@link CookieAuthOperationCustomizer} con el 403. Así no se pierde lo que
 * el controlador explicaba y el caso del límite tampoco queda oculto.
 * </p>
 *
 * <p>
 * <b>Cuerpo y cabecera.</b> El 429 se completa aquí mismo con el cuerpo
 * {@code ErrorResponse} y la cabecera {@code Retry-After}, reutilizando
 * {@link ErrorResponseOpenApiCustomizer#documentIfError}: springdoc no
 * garantiza en qué orden ejecuta dos {@link GlobalOpenApiCustomizer}, y así
 * el resultado es el mismo se ejecute este antes o después de aquel (los dos
 * son idempotentes).
 * </p>
 *
 * <p>
 * <b>La cifra sale de la configuración</b>
 * ({@code streambox.security.rate-limit.user-writes}): el documento que sirve
 * {@code /v3/api-docs} dice el límite real de ese servidor, no una copia a
 * mano que podría quedarse atrás. Por eso {@code docs/api/openapi.yaml} debe
 * generarse con los valores por defecto (sin las variables con las que el E2E
 * sube los límites).
 * </p>
 *
 * <p>
 * Igual que los otros personalizadores, se declara como bean en
 * {@link OpenApiConfig} (sin {@code @Component}) para poder probarlo con
 * {@code new}. Es idempotente.
 * </p>
 */
public class UserWriteRateLimitOpenApiCustomizer implements GlobalOpenApiCustomizer {

    /** Código de respuesta del límite. */
    static final String TOO_MANY_REQUESTS = "429";

    /**
     * Texto que identifica que un 429 ya documenta este límite (para no
     * repetirlo al aplicar el personalizador dos veces).
     */
    static final String MARKER = "escrituras personales";

    /** Métodos que el filtro no cuenta. */
    private static final Set<PathItem.HttpMethod> SAFE_METHODS = Set.of(
            PathItem.HttpMethod.GET, PathItem.HttpMethod.HEAD,
            PathItem.HttpMethod.OPTIONS, PathItem.HttpMethod.TRACE);

    /** Descripción del 429 cuando la operación no tenía ninguno. */
    private final String description;

    /** Frase que se añade a un 429 que ya existía. */
    private final String appendix;

    /**
     * @param rule límite configurado de escrituras personales
     *             ({@link RateLimitProperties#userWrites()}); de él salen la
     *             cifra y la ventana que se publican
     */
    public UserWriteRateLimitOpenApiCustomizer(RateLimitProperties.Rule rule) {

        String scope = "(" + describeLimit(rule) + ", con un único contador por cuenta para todas las "
                + "peticiones no seguras de " + UserWriteRateLimitingFilter.ME_PATH + " y lo que cuelga de "
                + "ella, salvo PUT " + SecurityConfig.PASSWORD_PATH + ")";
        this.description = "Código RATE_LIMIT_EXCEEDED: demasiadas " + MARKER + " de esta cuenta " + scope
                + ". La cabecera Retry-After indica los segundos que hay que esperar; la petición no se "
                + "ejecuta";
        this.appendix = "También 429 con código RATE_LIMIT_EXCEEDED si la cuenta supera el límite de "
                + MARKER + " " + scope + "; la cabecera Retry-After indica los segundos que hay que esperar";
    }

    /**
     * Añade el 429 del límite a cada operación que cuenta el filtro.
     *
     * @param openApi documento OpenAPI ya calculado por springdoc
     */
    @Override
    public void customise(OpenAPI openApi) {

        if (openApi.getPaths() == null) {
            return;
        }
        // Se registra ErrorResponse solo si hay algo que documentar: un
        // documento sin rutas personales queda intacto.
        String errorSchemaRef = null;

        for (Map.Entry<String, PathItem> path : openApi.getPaths().entrySet()) {
            if (!isPersonalPath(path.getKey())) {
                continue;
            }
            for (Map.Entry<PathItem.HttpMethod, Operation> operation : path.getValue().readOperationsMap()
                    .entrySet()) {
                if (!isCounted(path.getKey(), operation.getKey())) {
                    continue;
                }
                if (errorSchemaRef == null) {
                    errorSchemaRef = ErrorResponseOpenApiCustomizer.registerErrorResponseSchema(openApi);
                }
                document(operation.getValue(), errorSchemaRef);
            }
        }
    }

    /**
     * Indica si la ruta es {@value UserWriteRateLimitingFilter#ME_PATH} o
     * cuelga de ella (equivale al patrón {@code /api/users/me/**} del filtro).
     */
    static boolean isPersonalPath(String path) {
        String me = UserWriteRateLimitingFilter.ME_PATH;
        return path.equals(me) || path.startsWith(me + "/");
    }

    /**
     * Indica si el filtro cuenta ese método en esa ruta (ya sabiendo que es
     * personal): no seguro y no el {@code PUT} del cambio de contraseña.
     */
    private static boolean isCounted(String path, PathItem.HttpMethod method) {
        if (SAFE_METHODS.contains(method)) {
            return false;
        }
        return !(method == PathItem.HttpMethod.PUT && SecurityConfig.PASSWORD_PATH.equals(path));
    }

    /**
     * Crea el 429 en su sitio (ordenado por código) o, si ya había uno, le
     * añade la frase del límite salvo que ya la tenga; después le pone el
     * cuerpo {@code ErrorResponse} y la cabecera {@code Retry-After}.
     */
    private void document(Operation operation, String errorSchemaRef) {

        ApiResponses responses = operation.getResponses();
        if (responses == null) {
            responses = new ApiResponses();
            operation.setResponses(responses);
        }

        ApiResponse tooMany = responses.get(TOO_MANY_REQUESTS);
        if (tooMany == null) {
            tooMany = new ApiResponse().description(description);
            operation.setResponses(
                    CookieAuthOperationCustomizer.withResponseInOrder(responses, TOO_MANY_REQUESTS, tooMany));
        } else {
            String previous = tooMany.getDescription();
            if (previous == null || previous.isBlank()) {
                tooMany.setDescription(description);
            } else if (!previous.contains(MARKER)) {
                tooMany.setDescription(stripFinalPeriod(previous) + ". " + appendix);
            }
        }

        ErrorResponseOpenApiCustomizer.documentIfError(TOO_MANY_REQUESTS, tooMany, errorSchemaRef);
    }

    /**
     * Describe el límite en español a partir de la configuración: «60 por
     * minuto», «5 cada 15 minutos», «100 por hora», «30 cada 90 segundos».
     * Usa la unidad más grande que divide la ventana exactamente, para no
     * publicar «cada 60 segundos» cuando la configuración dice {@code 1m}. Una
     * ventana con fracción de segundo se redondea hacia arriba (nunca se
     * promete una espera menor que la real).
     *
     * @param rule límite configurado
     * @return descripción legible del límite
     */
    static String describeLimit(RateLimitProperties.Rule rule) {

        Duration window = rule.window();
        long seconds = Math.max(1, window.toSeconds() + (window.toNanosPart() > 0 ? 1 : 0));

        long amount;
        String singular;
        String plural;
        if (seconds % 3600 == 0) {
            amount = seconds / 3600;
            singular = "hora";
            plural = "horas";
        } else if (seconds % 60 == 0) {
            amount = seconds / 60;
            singular = "minuto";
            plural = "minutos";
        } else {
            amount = seconds;
            singular = "segundo";
            plural = "segundos";
        }
        return amount == 1
                ? rule.maxRequests() + " por " + singular
                : rule.maxRequests() + " cada " + amount + " " + plural;
    }

    /** Quita el punto final, si lo hay, para encadenar otra frase sin dejar «..». */
    private static String stripFinalPeriod(String text) {
        String trimmed = text.strip();
        return trimmed.endsWith(".") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }
}
