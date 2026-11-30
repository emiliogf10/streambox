package com.emilio.streambox.security;

import java.io.IOException;
import java.time.Instant;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;

import com.emilio.streambox.dto.ErrorCode;
import com.emilio.streambox.dto.ErrorResponse;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import tools.jackson.databind.json.JsonMapper;

/**
 * Escribe respuestas de error JSON con el formato {@link ErrorResponse} desde
 * los componentes de seguridad (filtros y handlers), que actúan antes de que
 * Spring MVC y {@code GlobalExceptionHandler} entren en juego.
 *
 * <p>
 * <b>Por qué recibe el {@link JsonMapper} de Spring Boot.</b> Antes creaba su
 * propio {@code ObjectMapper} de Jackson 2 (paquetes {@code com.fasterxml}) con
 * el módulo de {@code java.time}. Ninguna de esas librerías la declaraba el
 * proyecto: compilaba porque llegaban como dependencias transitivas de
 * springdoc y de jjwt, y en cuanto springdoc 3.2.1 dejó de traer el módulo de
 * fechas, el código dejó de compilar. Además, los errores de seguridad se
 * serializaban con un Jackson distinto del que usa Spring MVC para el resto de
 * la API. Spring Boot 4 trabaja con Jackson 3 ({@code tools.jackson}) y
 * autoconfigura un {@code JsonMapper}: usando ese, los 401/403/413/429 de los
 * filtros salen exactamente igual que los errores de
 * {@code GlobalExceptionHandler} y no se depende de ninguna transitiva.
 * </p>
 *
 * <p>
 * Jackson 3 ya incluye {@code java.time} y escribe las fechas como texto
 * ISO-8601 por defecto, así que {@code timestamp} sigue saliendo como
 * {@code "2026-11-30T10:15:30.123Z"} sin configurar nada.
 * </p>
 */
@Component
public class SecurityErrorResponseWriter {

    private final JsonMapper jsonMapper;

    /**
     * @param jsonMapper el {@code JsonMapper} de Jackson 3 que autoconfigura
     *                   Spring Boot (el mismo que usa Spring MVC)
     */
    public SecurityErrorResponseWriter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    /**
     * Escribe el error en la respuesta HTTP.
     *
     * @param request  petición rechazada
     * @param response respuesta en la que se escribe el error
     * @param status   estado HTTP
     * @param code     código funcional del error
     * @param message  mensaje para el cliente
     * @throws IOException si falla la escritura
     */
    public void write(
            HttpServletRequest request,
            HttpServletResponse response,
            HttpStatus status,
            ErrorCode code,
            String message) throws IOException {

        ErrorResponse error = new ErrorResponse(
                Instant.now(),
                status.value(),
                status.getReasonPhrase(),
                code,
                message,
                request.getRequestURI());

        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding("UTF-8");
        jsonMapper.writeValue(response.getWriter(), error);
    }
}
