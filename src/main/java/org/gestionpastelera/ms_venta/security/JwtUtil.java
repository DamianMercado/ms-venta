package org.gestionpastelera.ms_venta.security;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class JwtUtil {

    private static final Pattern JSON_OBJECT_PATTERN = Pattern.compile("\\{([^{}]+)\\}");

    @Value("${jwt.secret}")
    private String secretKey;

    @Value("${aws.cognito.region:us-east-1}")
    private String cognitoRegion;

    @Value("${aws.cognito.user-pool-id:}")
    private String cognitoUserPoolId;

    @Value("${aws.cognito.issuer-uri:}")
    private String cognitoIssuerUri;

    private volatile SecretKey cachedSigningKey;
    private final Map<String, PublicKey> jwksCache = new ConcurrentHashMap<>();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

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
        String[] parts = token.split("\\.");
        if (parts.length < 2) {
            throw new JwtException("Formato de token JWT inválido");
        }

        String headerJson;
        try {
            headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new JwtException("Encabezado JWT inválido", e);
        }

        String alg = extractJsonField(headerJson, "alg");
        String kid = extractJsonField(headerJson, "kid");

        if ("RS256".equalsIgnoreCase(alg) && kid != null && !kid.isBlank()) {
            String issuer = resolveCognitoIssuer();
            if (issuer == null || issuer.isBlank()) {
                throw new JwtException("Token RS256 recibido pero AWS Cognito no está configurado");
            }
            PublicKey publicKey = getCognitoPublicKey(kid, issuer);
            return Jwts.parser()
                    .verifyWith(publicKey)
                    .requireIssuer(issuer)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();
        }

        return Jwts.parser()
                .verifyWith(getSigningKey())
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    private String resolveCognitoIssuer() {
        if (cognitoIssuerUri != null && !cognitoIssuerUri.isBlank()) {
            return cognitoIssuerUri.trim().replaceAll("/+$", "");
        }
        if (cognitoUserPoolId != null && !cognitoUserPoolId.isBlank()) {
            String region = (cognitoRegion != null && !cognitoRegion.isBlank()) ? cognitoRegion.trim() : "us-east-1";
            return "https://cognito-idp." + region + ".amazonaws.com/" + cognitoUserPoolId.trim();
        }
        return null;
    }

    private PublicKey getCognitoPublicKey(String kid, String issuer) {
        PublicKey cachedKey = jwksCache.get(kid);
        if (cachedKey != null) {
            return cachedKey;
        }
        fetchAndCacheJwks(issuer);
        PublicKey key = jwksCache.get(kid);
        if (key == null) {
            throw new JwtException("No se encontró clave pública JWKS para el kid: " + kid);
        }
        return key;
    }

    private void fetchAndCacheJwks(String issuer) {
        String jwksUrl = issuer + "/.well-known/jwks.json";
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(jwksUrl))
                    .timeout(Duration.ofSeconds(5))
                    .GET()
                    .build();
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new JwtException("Error al obtener JWKS desde Cognito (HTTP " + response.statusCode() + ")");
            }
            parseAndCacheJwks(response.body());
        } catch (JwtException e) {
            throw e;
        } catch (Exception e) {
            throw new JwtException("Error al descargar o procesar JWKS de Cognito: " + e.getMessage(), e);
        }
    }

    private void parseAndCacheJwks(String jwksJson) throws Exception {
        Matcher objectMatcher = JSON_OBJECT_PATTERN.matcher(jwksJson);
        KeyFactory keyFactory = KeyFactory.getInstance("RSA");
        while (objectMatcher.find()) {
            String obj = objectMatcher.group(1);
            String kty = extractJsonField(obj, "kty");
            String keyKid = extractJsonField(obj, "kid");
            String n = extractJsonField(obj, "n");
            String e = extractJsonField(obj, "e");
            if ((kty == null || "RSA".equalsIgnoreCase(kty)) && keyKid != null && n != null && e != null) {
                byte[] nBytes = Base64.getUrlDecoder().decode(n);
                byte[] eBytes = Base64.getUrlDecoder().decode(e);
                RSAPublicKeySpec spec = new RSAPublicKeySpec(
                        new BigInteger(1, nBytes),
                        new BigInteger(1, eBytes)
                );
                PublicKey publicKey = keyFactory.generatePublic(spec);
                jwksCache.put(keyKid, publicKey);
            }
        }
    }

    private String extractJsonField(String json, String fieldName) {
        Pattern pattern = Pattern.compile("\"" + Pattern.quote(fieldName) + "\"\\s*:\\s*\"([^\"]+)\"");
        Matcher matcher = pattern.matcher(json);
        return matcher.find() ? matcher.group(1) : null;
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
        String customRol = claims.get("custom:rol", String.class);
        if (customRol != null && !customRol.isBlank()) {
            return stripRolePrefix(customRol.trim());
        }
        String rol = claims.get("rol", String.class);
        if (rol != null && !rol.isBlank()) {
            return stripRolePrefix(rol.trim());
        }
        Object groupsObj = claims.get("cognito:groups");
        if (groupsObj instanceof Collection<?> groups && !groups.isEmpty()) {
            for (Object group : groups) {
                if (group != null && !group.toString().isBlank()) {
                    return stripRolePrefix(group.toString().trim());
                }
            }
        }
        return null;
    }

    private String stripRolePrefix(String rol) {
        return rol.startsWith("ROLE_") ? rol.substring(5) : rol;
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

    public boolean isTokenValid(String token) {
        try {
            Claims claims = extractAllClaims(token);
            String rut = extractRutFromClaims(claims);
            return rut != null && !rut.isBlank()
                    && claims.getExpiration() != null
                    && claims.getExpiration().after(new Date());
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }
}
