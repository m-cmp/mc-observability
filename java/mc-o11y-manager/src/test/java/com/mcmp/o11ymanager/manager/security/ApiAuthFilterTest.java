package com.mcmp.o11ymanager.manager.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ApiAuthFilterTest {

    private static KeyPair rsaKeyPair;
    private static HttpServer jwksServer;
    private static String jwksUrl;

    private ApiAuthFilter filter;

    @BeforeAll
    static void startJwksServer() throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        rsaKeyPair = gen.generateKeyPair();

        RSAPublicKey pub = (RSAPublicKey) rsaKeyPair.getPublic();
        String n = base64UrlUnsigned(pub.getModulus());
        String e = base64UrlUnsigned(pub.getPublicExponent());
        String jwksJson =
                "{\"keys\":[{\"kty\":\"RSA\",\"use\":\"sig\",\"kid\":\"test-key-1\",\"alg\":\"RS256\",\"n\":\""
                        + n
                        + "\",\"e\":\""
                        + e
                        + "\"}]}";

        jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwksServer.createContext(
                "/api/auth/certs",
                exchange -> {
                    byte[] body = jwksJson.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    try (OutputStream os = exchange.getResponseBody()) {
                        os.write(body);
                    }
                });
        jwksServer.start();
        jwksUrl = "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/api/auth/certs";
    }

    @AfterAll
    static void stopJwksServer() {
        if (jwksServer != null) {
            jwksServer.stop(0);
        }
    }

    @BeforeEach
    void setUp() {
        O11yAuthProperties props = new O11yAuthProperties();
        props.setEnabled(true);
        props.setUsername("o11y-admin");
        props.setPassword("s3cr3t-pass");
        props.setIamCertsUrl(jwksUrl);
        JwksJwtVerifier verifier = new JwksJwtVerifier(props, new ObjectMapper());
        filter = new ApiAuthFilter(props, verifier);
    }

    @Test
    @DisplayName("Unauthenticated request to monitoring item API returns 401")
    void unauthenticatedMonitoringItemRejected() throws Exception {
        MockHttpServletRequest req =
                new MockHttpServletRequest("POST", "/api/o11y/monitoring/ns1/infra1/node/vm1/item");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest());
        assertNotNull(res.getHeader(HttpHeaders.WWW_AUTHENTICATE));
    }

    @Test
    @DisplayName("Unauthenticated request to sensitive actuator endpoint returns 401")
    void unauthenticatedActuatorEnvRejected() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/actuator/env");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest());
    }

    @Test
    @DisplayName("Health/readiness, Swagger docs, and CORS preflight OPTIONS are exempt")
    void exemptPathsAllowed() throws Exception {
        for (String path :
                new String[] {
                    "/api/o11y/readyz",
                    "/actuator/health",
                    "/api/docs",
                    "/v3/api-docs",
                    "/swagger-ui/index.html"
                }) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", path);
            MockHttpServletResponse res = new MockHttpServletResponse();
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(req, res, chain);
            assertEquals(200, res.getStatus(), "Expected 200 for " + path);
            assertNotNull(chain.getRequest(), "Filter chain should proceed for " + path);
        }

        MockHttpServletRequest optReq =
                new MockHttpServletRequest(
                        "OPTIONS", "/api/o11y/monitoring/ns1/infra1/node/vm1/item");
        MockHttpServletResponse optRes = new MockHttpServletResponse();
        MockFilterChain optChain = new MockFilterChain();
        filter.doFilter(optReq, optRes, optChain);
        assertEquals(200, optRes.getStatus());
        assertNotNull(optChain.getRequest());
    }

    @Test
    @DisplayName("Path traversal from exempt prefix does not bypass authentication")
    void pathTraversalRejected() throws Exception {
        MockHttpServletRequest req =
                new MockHttpServletRequest(
                        "GET", "/api/o11y/readyz/../monitoring/ns1/infra1/node/vm1/item");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(401, res.getStatus());
        assertNull(chain.getRequest());
    }

    @Test
    @DisplayName("Valid Basic Auth credentials are accepted and wrong credentials rejected")
    void basicAuthVerification() throws Exception {
        String valid =
                "Basic "
                        + Base64.getEncoder()
                                .encodeToString(
                                        "o11y-admin:s3cr3t-pass".getBytes(StandardCharsets.UTF_8));
        MockHttpServletRequest okReq =
                new MockHttpServletRequest("GET", "/api/o11y/monitoring/plugins");
        okReq.addHeader(HttpHeaders.AUTHORIZATION, valid);
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(okReq, okRes, okChain);
        assertEquals(200, okRes.getStatus());
        assertNotNull(okChain.getRequest());

        String invalid =
                "Basic "
                        + Base64.getEncoder()
                                .encodeToString(
                                        "o11y-admin:wrong".getBytes(StandardCharsets.UTF_8));
        MockHttpServletRequest badReq =
                new MockHttpServletRequest("GET", "/api/o11y/monitoring/plugins");
        badReq.addHeader(HttpHeaders.AUTHORIZATION, invalid);
        MockHttpServletResponse badRes = new MockHttpServletResponse();
        MockFilterChain badChain = new MockFilterChain();
        filter.doFilter(badReq, badRes, badChain);
        assertEquals(401, badRes.getStatus());
        assertNull(badChain.getRequest());
    }

    @Test
    @DisplayName(
            "Valid RS256 JWT verified via JWKS is accepted; expired, tampered, and alg=none rejected")
    void bearerJwtVerification() throws Exception {
        long futureExp = Instant.now().getEpochSecond() + 300;
        String validJwt =
                signRs256Jwt("test-key-1", "{\"sub\":\"user1\",\"exp\":" + futureExp + "}");

        MockHttpServletRequest okReq =
                new MockHttpServletRequest("GET", "/api/o11y/monitoring/plugins");
        okReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + validJwt);
        MockHttpServletResponse okRes = new MockHttpServletResponse();
        MockFilterChain okChain = new MockFilterChain();
        filter.doFilter(okReq, okRes, okChain);
        assertEquals(200, okRes.getStatus());
        assertNotNull(okChain.getRequest());

        // Expired token
        long pastExp = Instant.now().getEpochSecond() - 120;
        String expiredJwt =
                signRs256Jwt("test-key-1", "{\"sub\":\"user1\",\"exp\":" + pastExp + "}");
        MockHttpServletRequest expReq =
                new MockHttpServletRequest("GET", "/api/o11y/monitoring/plugins");
        expReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + expiredJwt);
        MockHttpServletResponse expRes = new MockHttpServletResponse();
        MockFilterChain expChain = new MockFilterChain();
        filter.doFilter(expReq, expRes, expChain);
        assertEquals(401, expRes.getStatus());
        assertNull(expChain.getRequest());

        // Tampered payload
        String[] parts = validJwt.split("\\.");
        String forgedPayload =
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(
                                ("{\"sub\":\"admin\",\"exp\":" + futureExp + "}")
                                        .getBytes(StandardCharsets.UTF_8));
        String tamperedJwt = parts[0] + "." + forgedPayload + "." + parts[2];
        MockHttpServletRequest tampReq =
                new MockHttpServletRequest("GET", "/api/o11y/monitoring/plugins");
        tampReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + tamperedJwt);
        MockHttpServletResponse tampRes = new MockHttpServletResponse();
        MockFilterChain tampChain = new MockFilterChain();
        filter.doFilter(tampReq, tampRes, tampChain);
        assertEquals(401, tampRes.getStatus());
        assertNull(tampChain.getRequest());

        // alg=none attack
        String noneHeader =
                Base64.getUrlEncoder()
                        .withoutPadding()
                        .encodeToString(
                                "{\"alg\":\"none\",\"typ\":\"JWT\"}"
                                        .getBytes(StandardCharsets.UTF_8));
        String noneJwt = noneHeader + "." + parts[1] + ".";
        MockHttpServletRequest noneReq =
                new MockHttpServletRequest("GET", "/api/o11y/monitoring/plugins");
        noneReq.addHeader(HttpHeaders.AUTHORIZATION, "Bearer " + noneJwt);
        MockHttpServletResponse noneRes = new MockHttpServletResponse();
        MockFilterChain noneChain = new MockFilterChain();
        filter.doFilter(noneReq, noneRes, noneChain);
        assertEquals(401, noneRes.getStatus());
        assertNull(noneChain.getRequest());
    }

    private static String signRs256Jwt(String kid, String payloadJson) throws Exception {
        String headerJson = "{\"alg\":\"RS256\",\"typ\":\"JWT\",\"kid\":\"" + kid + "\"}";
        Base64.Encoder enc = Base64.getUrlEncoder().withoutPadding();
        String h = enc.encodeToString(headerJson.getBytes(StandardCharsets.UTF_8));
        String p = enc.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = h + "." + p;
        Signature sig = Signature.getInstance("SHA256withRSA");
        sig.initSign(rsaKeyPair.getPrivate());
        sig.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        String s = enc.encodeToString(sig.sign());
        return signingInput + "." + s;
    }

    private static String base64UrlUnsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            byte[] trimmed = new byte[bytes.length - 1];
            System.arraycopy(bytes, 1, trimmed, 0, trimmed.length);
            bytes = trimmed;
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
