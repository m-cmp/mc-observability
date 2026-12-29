package com.mcmp.o11ymanager.manager.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Verifies RS256/RS384/RS512 JWT access tokens against an OIDC/Keycloak JWKS endpoint (e.g.
 * mc-iam-manager {@code /api/auth/certs}). Fails closed on any validation or network error.
 */
@Slf4j
@Component
public class JwksJwtVerifier {

    private static final long CLOCK_SKEW_SECONDS = 30;
    private static final long MIN_REFRESH_INTERVAL_MS = 10_000;

    private final O11yAuthProperties authProperties;
    private final ObjectMapper objectMapper;
    private volatile Map<String, PublicKey> cachedKeys = Collections.emptyMap();
    private volatile long cacheExpiresAtMs = 0;
    private volatile long lastRefreshAttemptMs = 0;
    private final Object refreshLock = new Object();

    public JwksJwtVerifier(O11yAuthProperties authProperties, ObjectMapper objectMapper) {
        this.authProperties = authProperties;
        this.objectMapper = objectMapper;
    }

    public boolean verify(String token) {
        String certsUrl = authProperties.getIamCertsUrl();
        if (certsUrl == null || certsUrl.isBlank() || token == null || token.isBlank()) {
            return false;
        }

        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return false;
        }

        try {
            JsonNode header =
                    objectMapper.readTree(
                            new String(base64UrlDecode(parts[0]), StandardCharsets.UTF_8));
            String alg = header.path("alg").asText("");
            String jcaAlg = mapRsaAlgorithm(alg);
            if (jcaAlg == null) {
                log.debug("Rejected JWT with unsupported alg: {}", alg);
                return false;
            }

            String kid = header.path("kid").asText("");
            PublicKey key = resolveKey(kid);
            if (key == null) {
                log.debug("No matching JWKS public key found for kid={}", kid);
                return false;
            }

            byte[] signingInput = (parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII);
            byte[] signatureBytes = base64UrlDecode(parts[2]);

            Signature sig = Signature.getInstance(jcaAlg);
            sig.initVerify(key);
            sig.update(signingInput);
            if (!sig.verify(signatureBytes)) {
                log.debug("JWT signature verification failed");
                return false;
            }

            JsonNode payload =
                    objectMapper.readTree(
                            new String(base64UrlDecode(parts[1]), StandardCharsets.UTF_8));
            return validateTimeClaims(payload);
        } catch (Exception e) {
            log.debug("JWT verification failed: {}", e.getMessage());
            return false;
        }
    }

    private boolean validateTimeClaims(JsonNode payload) {
        if (!payload.has("exp") || !payload.get("exp").isNumber()) {
            return false;
        }
        long nowSec = Instant.now().getEpochSecond();
        long exp = payload.get("exp").asLong();
        if (nowSec >= exp + CLOCK_SKEW_SECONDS) {
            return false;
        }
        if (payload.has("nbf") && payload.get("nbf").isNumber()) {
            long nbf = payload.get("nbf").asLong();
            if (nowSec + CLOCK_SKEW_SECONDS < nbf) {
                return false;
            }
        }
        return true;
    }

    private PublicKey resolveKey(String kid) {
        long now = System.currentTimeMillis();
        Map<String, PublicKey> keys = this.cachedKeys;
        if (now >= cacheExpiresAtMs || keys.isEmpty()) {
            keys = refreshKeys(false);
        }
        PublicKey key = lookupKey(keys, kid);
        if (key == null) {
            // Key rotation: retry fetch once if minimum refresh interval elapsed.
            keys = refreshKeys(true);
            key = lookupKey(keys, kid);
        }
        return key;
    }

    private PublicKey lookupKey(Map<String, PublicKey> keys, String kid) {
        if (keys == null || keys.isEmpty()) {
            return null;
        }
        if (kid != null && !kid.isBlank()) {
            return keys.get(kid);
        }
        if (keys.size() == 1) {
            return keys.values().iterator().next();
        }
        return null;
    }

    private Map<String, PublicKey> refreshKeys(boolean forceOnMiss) {
        synchronized (refreshLock) {
            long now = System.currentTimeMillis();
            if (!forceOnMiss && now < cacheExpiresAtMs && !cachedKeys.isEmpty()) {
                return cachedKeys;
            }
            if (forceOnMiss && (now - lastRefreshAttemptMs) < MIN_REFRESH_INTERVAL_MS) {
                return cachedKeys;
            }
            lastRefreshAttemptMs = now;

            String certsUrl = authProperties.getIamCertsUrl();
            try {
                HttpClient client =
                        HttpClient.newBuilder()
                                .connectTimeout(
                                        Duration.ofMillis(
                                                Math.max(
                                                        500,
                                                        authProperties.getJwksConnectTimeoutMs())))
                                .build();
                HttpRequest req =
                        HttpRequest.newBuilder()
                                .uri(URI.create(certsUrl))
                                .timeout(
                                        Duration.ofMillis(
                                                Math.max(
                                                        500,
                                                        authProperties.getJwksReadTimeoutMs())))
                                .GET()
                                .build();
                HttpResponse<String> resp =
                        client.send(
                                req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (resp.statusCode() != 200) {
                    log.warn("Failed to fetch JWKS from {}: HTTP {}", certsUrl, resp.statusCode());
                    return cachedKeys;
                }

                Map<String, PublicKey> parsed = parseJwks(resp.body());
                if (!parsed.isEmpty()) {
                    this.cachedKeys = Collections.unmodifiableMap(parsed);
                    long ttlMs = Math.max(30, authProperties.getJwksCacheTtlSeconds()) * 1000L;
                    this.cacheExpiresAtMs = now + ttlMs;
                }
            } catch (Exception e) {
                log.warn("Failed to fetch JWKS from {}: {}", certsUrl, e.getMessage());
            }
            return cachedKeys;
        }
    }

    private Map<String, PublicKey> parseJwks(String json) throws Exception {
        JsonNode root = objectMapper.readTree(json);
        JsonNode keysNode = root.path("keys");
        if (!keysNode.isArray()) {
            return Collections.emptyMap();
        }

        Map<String, PublicKey> result = new HashMap<>();
        KeyFactory rsaFactory = KeyFactory.getInstance("RSA");
        for (JsonNode jwk : keysNode) {
            if (!"RSA".equals(jwk.path("kty").asText())) {
                continue;
            }
            String use = jwk.path("use").asText("");
            if (!use.isEmpty() && !"sig".equals(use)) {
                continue;
            }
            String n = jwk.path("n").asText("");
            String e = jwk.path("e").asText("");
            if (n.isEmpty() || e.isEmpty()) {
                continue;
            }
            BigInteger modulus = new BigInteger(1, base64UrlDecode(n));
            BigInteger exponent = new BigInteger(1, base64UrlDecode(e));
            PublicKey pubKey = rsaFactory.generatePublic(new RSAPublicKeySpec(modulus, exponent));
            String kid = jwk.path("kid").asText("");
            result.put(kid.isEmpty() ? "_default_" + result.size() : kid, pubKey);
        }
        return result;
    }

    private static String mapRsaAlgorithm(String alg) {
        return switch (alg) {
            case "RS256" -> "SHA256withRSA";
            case "RS384" -> "SHA384withRSA";
            case "RS512" -> "SHA512withRSA";
            default -> null;
        };
    }

    private static byte[] base64UrlDecode(String encoded) {
        return Base64.getUrlDecoder().decode(encoded);
    }
}
