package com.emilio.streambox.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.emilio.streambox.dto.CaptchaConfigResponse;
import com.emilio.streambox.security.SecurityConfig;
import com.emilio.streambox.security.captcha.CaptchaProperties;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;

/**
 * Configuración pública del CAPTCHA para el frontend.
 *
 * <p>
 * Público (sin sesión: hace falta en las pantallas de login y registro) y
 * solo para {@code GET}/{@code HEAD}: ver su regla en {@code SecurityConfig}.
 * </p>
 */
@RestController
@RequestMapping(SecurityConfig.CAPTCHA_CONFIG_PATH)
public class CaptchaController {

    private final CaptchaConfigResponse configuration;

    /**
     * La respuesta se calcula una vez: la configuración no cambia sin
     * reiniciar la aplicación.
     *
     * @param properties configuración del CAPTCHA
     */
    public CaptchaController(CaptchaProperties properties) {
        this.configuration = new CaptchaConfigResponse(
                properties.enabled(), properties.enabled() ? properties.siteKey() : null);
    }

    /**
     * @return si hay CAPTCHA y con qué clave de sitio
     */
    @GetMapping
    @Operation(summary = "Configuración del CAPTCHA", description = "Dice al frontend si el registro y el "
            + "login usan Cloudflare Turnstile y con qué clave de sitio (pública) se pinta el widget. "
            + "Público, sin sesión. Nunca incluye la clave secreta. Con enabled=true: el registro "
            + "(POST /api/users) exige captchaToken siempre (widget con action=\"register\") y el login "
            + "(POST /api/auth/login) solo cuando responde 400 CAPTCHA_REQUIRED (widget con "
            + "action=\"login\"). Los tokens son de un solo uso: tras cada envío hay que pedir otro.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Configuración del CAPTCHA")
    })
    public CaptchaConfigResponse getCaptchaConfig() {
        return configuration;
    }
}
