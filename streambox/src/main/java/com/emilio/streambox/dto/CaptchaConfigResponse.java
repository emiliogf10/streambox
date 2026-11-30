package com.emilio.streambox.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Configuración pública del CAPTCHA para el frontend ({@code GET /api/auth/captcha}).
 *
 * <p>
 * Se pide en tiempo de ejecución, y no se compila en el frontend, para que la
 * misma imagen Docker sirva en cualquier entorno: con o sin CAPTCHA, y con la
 * clave de sitio de cada dominio. Solo lleva datos públicos: la clave de
 * sitio está pensada para ir en el HTML de la web; la secreta nunca sale del
 * backend.
 * </p>
 *
 * @param enabled si el registro (siempre) y el login (tras varios fallos)
 *                piden CAPTCHA
 * @param siteKey clave de sitio de Cloudflare Turnstile para pintar el
 *                widget, o {@code null} si está desactivado
 */
@Schema(description = "Configuración pública del CAPTCHA (Cloudflare Turnstile). Nunca incluye la clave "
        + "secreta.")
public record CaptchaConfigResponse(
        @Schema(description = "Si el registro (siempre) y el login (cuando responde CAPTCHA_REQUIRED) "
                + "piden captchaToken.", example = "true", requiredMode = Schema.RequiredMode.REQUIRED)
        boolean enabled,

        @Schema(description = "Clave de sitio (pública) para pintar el widget de Turnstile; null si "
                + "enabled es false.", example = "1x00000000000000000000AA")
        String siteKey) {
}
