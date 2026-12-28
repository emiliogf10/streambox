package com.emilio.streambox.security;

import static com.emilio.streambox.security.JwtCompressionBombs.BOMB_SIZE;
import static com.emilio.streambox.security.JwtCompressionBombs.MAX_REJECTION_BYTES;
import static com.emilio.streambox.security.JwtCompressionBombs.allocatedBytes;
import static com.emilio.streambox.security.JwtCompressionBombs.bomb;
import static com.emilio.streambox.security.JwtCompressionBombs.hmacKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Duration;
import java.util.stream.Stream;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.JwtParser;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.UnsupportedJwtException;
import io.jsonwebtoken.io.CompressionAlgorithm;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.SignatureException;

/**
 * Demuestra que {@link JwtService} rechaza las «bombas de compresión» en JWT
 * sin llegar a descomprimirlas (GHSA-j78m-9g88-c867 / CVE-2026-142242).
 *
 * <p>
 * <b>El problema.</b> jjwt (todas las versiones hasta la 0.13.0) descomprime
 * sin límite el contenido de un token con {@code zip} en la cabecera: unos KB
 * pueden convertirse en gigas y tumbar el servidor sin haber iniciado sesión.
 * </p>
 *
 * <p>
 * <b>Por qué no nos afecta.</b> jjwt solo descomprime después de verificar la
 * firma o de descifrar, y nuestro parser solo tiene la clave de firma HS256: un
 * token cifrado (JWE) se rechaza por no haber clave de descifrado, y uno
 * firmado (JWS) por alguien sin el secreto, por la firma. Esa protección
 * depende de cómo se construye el parser: añadir {@code decryptWith},
 * {@code keyLocator}, {@code unsecured()} o un {@code SigningKeyResolver} la
 * rompería. Este test vigila que no pase, y es la justificación de la excepción
 * de {@code osv-scanner.toml}: si falla, la excepción deja de ser válida.
 * </p>
 *
 * <p>
 * <b>Cómo se distingue «antes» de «después» de descomprimir.</b> Cada bomba se
 * lee también con un parser de control que sí tiene la clave del atacante: ese
 * la descomprime (y se mide que reserva al menos {@link JwtCompressionBombs#BOMB_SIZE}),
 * lo que prueba que la bomba funciona y que la medición la detectaría.
 * </p>
 */
class JwtCompressionBombTest {

    /** Justo 32 caracteres: así sirve también como clave de 256 bits para cifrar. */
    private static final String SECRET = "secreto-de-prueba-de-32-letras-x";

    private static final String ATTACKER_SECRET = "secreto-del-atacante-de-mas-de-32-caracteres";

    private final JwtService jwtService = new JwtService(new JwtProperties(SECRET, Duration.ofMinutes(15)));

    /**
     * Cada bomba con el parser de control que sí la abre, la excepción exacta
     * con la que debe rechazarla {@link JwtService} y un trozo de su mensaje,
     * que identifica el punto del código de jjwt en el que se detuvo.
     */
    static Stream<Arguments> bombs() {
        return Stream.of(Jwts.ZIP.DEF, Jwts.ZIP.GZIP).flatMap(JwtCompressionBombTest::bombsWith);
    }

    private static Stream<Arguments> bombsWith(CompressionAlgorithm zip) {

        String zipId = zip.getId();
        String badSignature = "JWT signature does not match";
        String badAlgorithm = "Unsupported signature algorithm";
        String noDecryptionKey = "unable to locate key for JWE";

        SecretKey attackerKey = hmacKey(ATTACKER_SECRET);
        KeyPair rsa = Jwts.SIG.RS256.keyPair().build();
        KeyPair ec = Jwts.SIG.ES256.keyPair().build();
        // Caso más favorable al atacante: conoce hasta el secreto del servidor.
        SecretKey serverKey = new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "AES");
        var password = Keys.password("contraseña-del-atacante".toCharArray());

        return Stream.of(
                Arguments.of(Named.of("JWS HS256 con otra clave, " + zipId,
                        bomb(zip).signWith(attackerKey, Jwts.SIG.HS256).compact()),
                        Jwts.parser().verifyWith(attackerKey).build(),
                        SignatureException.class, badSignature),
                Arguments.of(Named.of("JWS RS256 del atacante, " + zipId,
                        bomb(zip).signWith(rsa.getPrivate(), Jwts.SIG.RS256).compact()),
                        Jwts.parser().verifyWith(rsa.getPublic()).build(),
                        SignatureException.class, badAlgorithm),
                Arguments.of(Named.of("JWT sin firma (alg none), " + zipId,
                        bomb(zip).compact()),
                        Jwts.parser().unsecured().unsecuredDecompression().build(),
                        UnsupportedJwtException.class, "Unsecured JWSs"),
                Arguments.of(Named.of("JWE dir con el secreto del servidor, " + zipId,
                        bomb(zip).encryptWith(serverKey, Jwts.KEY.DIRECT, Jwts.ENC.A256GCM).compact()),
                        Jwts.parser().decryptWith(serverKey).build(),
                        UnsupportedJwtException.class, noDecryptionKey),
                Arguments.of(Named.of("JWE RSA-OAEP-256, " + zipId,
                        bomb(zip).encryptWith(rsa.getPublic(), Jwts.KEY.RSA_OAEP_256, Jwts.ENC.A256GCM).compact()),
                        Jwts.parser().decryptWith(rsa.getPrivate()).build(),
                        UnsupportedJwtException.class, noDecryptionKey),
                Arguments.of(Named.of("JWE ECDH-ES, " + zipId,
                        bomb(zip).encryptWith(ec.getPublic(), Jwts.KEY.ECDH_ES, Jwts.ENC.A256GCM).compact()),
                        Jwts.parser().decryptWith(ec.getPrivate()).build(),
                        UnsupportedJwtException.class, noDecryptionKey),
                // 775 000 iteraciones es el máximo que admite jjwt para este
                // algoritmo. Fallar por falta de clave prueba, además, que no se
                // llega a derivar ninguna: tampoco se puede gastar CPU con p2c.
                Arguments.of(Named.of("JWE PBES2 con p2c máximo, " + zipId,
                        bomb(zip).header().add("p2c", 775_000).and()
                                .encryptWith(password, Jwts.KEY.PBES2_HS256_A128KW, Jwts.ENC.A256GCM).compact()),
                        Jwts.parser().decryptWith(password).build(),
                        UnsupportedJwtException.class, noDecryptionKey));
    }

    /** La bomba explota con el parser de control y {@link JwtService} la rechaza sin abrirla. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("bombs")
    void rechazaLaBombaSinDescomprimirla(String token, JwtParser controlParser,
            Class<? extends JwtException> expectedType, String expectedMessage) throws Exception {

        assertTrue(token.length() < BOMB_SIZE / 100,
                "La bomba debe ser pequeña comprimida: " + token.length() + " caracteres");

        long control = allocatedBytes(() -> {
            byte[] content = (byte[]) controlParser.parse(token).getPayload();
            assertEquals(BOMB_SIZE, content.length);
        });
        assertTrue(control >= BOMB_SIZE,
                "El control debía descomprimir la bomba, pero solo reservó " + control + " bytes");

        long rejected = allocatedBytes(() -> {
            JwtException e = assertThrows(JwtException.class, () -> jwtService.parseAccessToken(token));
            assertInstanceOf(expectedType, e);
            assertTrue(e.getMessage().contains(expectedMessage), e.getMessage());
        });
        assertTrue(rejected < MAX_REJECTION_BYTES,
                "Rechazar el token reservó " + rejected + " bytes: parece que se descomprimió");
    }
}
