package com.emilio.streambox.security;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.io.CompressionAlgorithm;

/**
 * Utilidades de los tests de «bombas de compresión» en JWT (aviso
 * GHSA-j78m-9g88-c867 / CVE-2026-142242 de jjwt).
 *
 * <p>
 * Una bomba es un token de unas decenas de KB cuyo contenido, comprimido
 * ({@code zip} en la cabecera), ocupa {@link #BOMB_SIZE} bytes al
 * descomprimirlo. El tamaño basta para distinguir sin dudas «se descomprimió»
 * de «no se descomprimió» y no agota la memoria del CI.
 * </p>
 */
final class JwtCompressionBombs {

    /** Tamaño del contenido ya descomprimido: 32 MiB de ceros. */
    static final int BOMB_SIZE = 32 * 1024 * 1024;

    /**
     * Memoria máxima que puede reservar un rechazo «sin descomprimir». Muy por
     * encima de lo que cuesta leer el token y cargar clases, y muy por debajo
     * de {@link #BOMB_SIZE}, que es lo mínimo que cuesta descomprimirlo.
     */
    static final long MAX_REJECTION_BYTES = BOMB_SIZE / 2;

    private JwtCompressionBombs() {
    }

    /** Token a medio construir con la bomba comprimida; falta firmarlo o cifrarlo. */
    static JwtBuilder bomb(CompressionAlgorithm zip) {
        return Jwts.builder().content(new byte[BOMB_SIZE]).compressWith(zip);
    }

    /** Clave HMAC-SHA256 a partir de un secreto, igual que la crea {@link JwtService}. */
    static SecretKey hmacKey(String secret) {
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    /**
     * Bytes que reserva el hilo actual al ejecutar la acción.
     *
     * <p>
     * Cuenta todo lo reservado, aunque el recolector lo libere enseguida, y solo
     * lo de este hilo: por eso sirve para saber si algo se descomprimió, cosa
     * que el tipo de excepción no dice por sí solo.
     * </p>
     */
    static long allocatedBytes(ThrowingAction action) throws Exception {
        var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long threadId = Thread.currentThread().threadId();
        long before = threads.getThreadAllocatedBytes(threadId);
        action.run();
        return threads.getThreadAllocatedBytes(threadId) - before;
    }

    /** Acción que puede lanzar excepciones comprobadas (MockMvc las declara). */
    @FunctionalInterface
    interface ThrowingAction {

        /** Ejecuta la acción medida. */
        void run() throws Exception;
    }
}
