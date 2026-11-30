package org.gestionpastelera.ms_venta.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.SecretKey;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

@Component
public class JwtUtil {

    private static final String LEAKED_DEFAULT_SECRET = "404E635266556A586E3272357538782F413F4428472B4B6250645367566B5970";
    private static final long JWKS_TTL_MILLIS = Duration.ofHours(1).toMillis();
    private static final long JWKS_MIN_REFRESH_MILLIS = Duration.ofSeconds(60).toMillis();

    @Value("${jwt.secret}")
    private String secretKey;

    @Value("${aws.cognito.region:us-east-1}")
    private String cognitoRegion;

    @Value("${aws.cognito.user-pool-id:}")
    private String cognitoUserPoolId;

    @Value("${aws.cognito.issuer-uri:}")
    private String cognitoIssuerUri;

    @Value("${aws.cognito.client-id:}")
    private String cognitoClientId;

    private volatile SecretKey cachedSigningKey;
    private final Map<String, PublicKey> jwksCache = new ConcurrentHashMap<>();
    private volatile long lastJwksFetchAt = 0L;
    private final Object jwksLock = new Object();
    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @PostConstruct
    void validateSecret() {
        if (secretKey == null || secretKey.isBlank()
                || secretKey.getBytes(StandardCharsets.UTF_8).length < 32
                || LEAKED_DEFAULT_SECRET.equals(secretKey.trim())
                || secretKey.contains("CAMBIAR_")) {
            throw new IllegalStateException("JWT_SECRET inválido o inseguro: debe definirse con al menos 32 bytes y sin valores por defecto");
        }
    }

    private SecretKey getSigningKey() {
        SecretKey key = this.cachedSigningKey;
        if (key == null) {
            synchronized (this) {
                key = this.cachedSigningKey;
                if (key == null) {
                    byte[] keyBytes = secretKey.getBytes(StandardCharsets.UTF_8);
                    key = Keys.hmacShaKeyFor(keyBytes);
                    this.cachedSigningKey = key;
                }
            }
        }
        return key;
    }

    public Claims extractAllClaims(String token) {
        if (token == null || token.isBlank()) {
            throw new JwtException("Token JWT vacío");
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            throw new JwtException("Formato de token JWT inválido");
        }

        String alg;
        String kid;
        try {
            byte[] headerBytes = Base64.getUrlDecoder().decode(parts[0]);
            JsonNode headerNode = jsonMapper.readTree(headerBytes);
            alg = headerNode.path("alg").asString("");
            kid = headerNode.path("kid").asString("");
        } catch (Exception e) {
            throw new JwtException("No se pudo procesar el encabezado del token JWT", e);
        }

        if ("RS256".equalsIgnoreCase(alg) && !kid.isBlank()) {
            String issuer = resolveCognitoIssuer();
            if (issuer.isBlank()) {
                throw new JwtException("AWS Cognito no está configurado para validar tokens RS256");
            }
            PublicKey publicKey = getCognitoPublicKey(issuer, kid);
            Claims claims = Jwts.parser()
                    .verifyWith(publicKey)
                    .requireIssuer(issuer)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
            validateCognitoClaims(claims);
            return claims;
        }

        return Jwts.parser()
                .verifyWith(getSigningKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    private void validateCognitoClaims(Claims claims) {
        String tokenUse = claims.get("token_use", String.class);
        if (tokenUse != null && !"id".equals(tokenUse) && !"access".equals(tokenUse)) {
            throw new JwtException("token_use inválido en token de Cognito");
        }
        if (cognitoClientId != null && !cognitoClientId.isBlank()) {
            String expectedClientId = cognitoClientId.trim();
            if ("access".equals(tokenUse)) {
                String clientIdClaim = claims.get("client_id", String.class);
                if (!expectedClientId.equals(clientIdClaim)) {
                    throw new JwtException("client_id inválido en token de acceso Cognito");
                }
            } else {
                Collection<String> audiences = claims.getAudience();
                if (audiences == null || !audiences.contains(expectedClientId)) {
                    throw new JwtException("Audience inválida en token ID de Cognito");
                }
            }
        }
    }

    private String resolveCognitoIssuer() {
        if (cognitoIssuerUri != null && !cognitoIssuerUri.isBlank()) {
            return cognitoIssuerUri.trim().replaceAll("/+$", "");
        }
        if (cognitoUserPoolId != null && !cognitoUserPoolId.isBlank()) {
            String region = (cognitoRegion != null && !cognitoRegion.isBlank()) ? cognitoRegion.trim() : "us-east-1";
            return "https://cognito-idp." + region + ".amazonaws.com/" + cognitoUserPoolId.trim();
        }
        return "";
    }

    private PublicKey getCognitoPublicKey(String issuer, String kid) {
        long now = System.currentTimeMillis();
        PublicKey cached = jwksCache.get(kid);
        if (cached != null && (now - lastJwksFetchAt) < JWKS_TTL_MILLIS) {
            return cached;
        }

        synchronized (jwksLock) {
            long syncNow = System.currentTimeMillis();
            PublicKey rechecked = jwksCache.get(kid);
            if (rechecked != null && (syncNow - lastJwksFetchAt) < JWKS_TTL_MILLIS) {
                return rechecked;
            }
            if (rechecked == null && (syncNow - lastJwksFetchAt) < JWKS_MIN_REFRESH_MILLIS) {
                throw new JwtException("Clave pública con kid=" + kid + " no encontrada en JWKS de Cognito");
            }
            refreshJwksCache(issuer);
            PublicKey resolved = jwksCache.get(kid);
            if (resolved == null) {
                throw new JwtException("Clave pública con kid=" + kid + " no encontrada en JWKS de Cognito");
            }
            return resolved;
        }
    }

    private void refreshJwksCache(String issuer) {
        try {
            String jwksUrl = issuer + "/.well-known/jwks.json";
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(jwksUrl))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new JwtException("No se pudo obtener JWKS de AWS Cognito (HTTP " + response.statusCode() + ")");
            }

            JsonNode root = jsonMapper.readTree(response.body());
            JsonNode keys = root.path("keys");
            if (!keys.isArray()) {
                throw new JwtException("Formato JWKS inválido desde AWS Cognito");
            }

            Map<String, PublicKey> freshKeys = new HashMap<>();
            KeyFactory keyFactory = KeyFactory.getInstance("RSA");
            for (JsonNode keyNode : keys) {
                String kty = keyNode.path("kty").asString("");
                String keyKid = keyNode.path("kid").asString("");
                String nStr = keyNode.path("n").asString("");
                String eStr = keyNode.path("e").asString("");
                if (("".equals(kty) || "RSA".equalsIgnoreCase(kty))
                        && !keyKid.isBlank() && !nStr.isBlank() && !eStr.isBlank()) {
                    byte[] nBytes = Base64.getUrlDecoder().decode(nStr);
                    byte[] eBytes = Base64.getUrlDecoder().decode(eStr);
                    RSAPublicKeySpec spec = new RSAPublicKeySpec(new BigInteger(1, nBytes), new BigInteger(1, eBytes));
                    freshKeys.put(keyKid, keyFactory.generatePublic(spec));
                }
            }

            jwksCache.clear();
            jwksCache.putAll(freshKeys);
            lastJwksFetchAt = System.currentTimeMillis();
        } catch (JwtException e) {
            throw e;
        } catch (Exception e) {
            throw new JwtException("Error al obtener clave pública JWKS de Cognito: " + e.getMessage(), e);
        }
    }

    public String extractRutFromClaims(Claims claims) {
        if (claims == null) {
            return null;
        }
        String[] candidateClaims = {"custom:rut", "rut", "preferred_username", "cognito:username", "username"};
        for (String claimName : candidateClaims) {
            Object value = claims.get(claimName);
            if (value instanceof String str && !str.isBlank()) {
                return str.trim();
            }
        }
        String subject = claims.getSubject();
        return (subject != null && !subject.isBlank()) ? subject.trim() : null;
    }

    public String extractRolFromClaims(Claims claims) {
        if (claims == null) {
            return null;
        }
        String[] roleKeys = {"custom:rol", "rol"};
        for (String key : roleKeys) {
            Object val = claims.get(key);
            if (val instanceof String str && !str.isBlank()) {
                return normalizeRol(str);
            }
        }
        Object groupsObj = claims.get("cognito:groups");
        if (groupsObj instanceof Collection<?> groups && !groups.isEmpty()) {
            for (Object group : groups) {
                if (group != null && !group.toString().isBlank()) {
                    return normalizeRol(group.toString());
                }
            }
        }
        return null;
    }

    private String normalizeRol(String rawRol) {
        String clean = rawRol.trim();
        if (clean.toUpperCase().startsWith("ROLE_")) {
            clean = clean.substring(5);
        }
        return clean.toUpperCase();
    }

    public <T> T extractClaim(String token, Function<Claims, T> claimsResolver) {
        final Claims claims = extractAllClaims(token);
        return claimsResolver.apply(claims);
    }

    public String extractRut(String token) {
        return extractClaim(token, this::extractRutFromClaims);
    }

    public String extractRol(String token) {
        return extractClaim(token, this::extractRolFromClaims);
    }

    public boolean isTokenValid(Claims claims) {
        return claims != null && claims.getExpiration() != null && claims.getExpiration().after(new Date());
    }

    public boolean isTokenValid(String token) {
        try {
            Claims claims = extractAllClaims(token);
            String rut = extractRutFromClaims(claims);
            return rut != null && !rut.isBlank() && isTokenValid(claims);
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }
}
