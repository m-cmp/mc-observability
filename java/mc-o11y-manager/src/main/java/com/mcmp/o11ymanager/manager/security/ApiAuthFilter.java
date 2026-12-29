package com.mcmp.o11ymanager.manager.security;

import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Enforces API authentication (HTTP Basic Auth and optional mc-iam-manager RS256 Bearer JWT) across
 * all mc-o11y-manager endpoints except health/readiness probes and OpenAPI documentation.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class ApiAuthFilter extends OncePerRequestFilter {

    private static final String UNAUTHORIZED_BODY =
            "{\"status\":\"ERROR\",\"code\":\"UNAUTHORIZED\",\"message\":\"Authentication is required.\"}";

    private final O11yAuthProperties authProperties;
    private final JwksJwtVerifier jwksJwtVerifier;

    @PostConstruct
    void logAuthConfiguration() {
        if (!authProperties.isEnabled()) {
            log.warn("mc-o11y-manager API authentication is DISABLED (o11y.auth.enabled=false).");
            return;
        }
        boolean hasIam =
                authProperties.getIamCertsUrl() != null
                        && !authProperties.getIamCertsUrl().isBlank();
        log.info(
                "mc-o11y-manager API authentication is ENABLED (basicAuth=true, iamJwks={}).",
                hasIam);
        if ("default".equals(authProperties.getUsername())
                && "default".equals(authProperties.getPassword())) {
            log.warn(
                    "mc-o11y-manager is using default Basic Auth credentials. "
                            + "Set O11Y_AUTH_USERNAME and O11Y_AUTH_PASSWORD in production.");
        }
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        if (!authProperties.isEnabled() || isExempt(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        String authHeader = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (isAuthenticated(authHeader)) {
            filterChain.doFilter(request, response);
            return;
        }

        log.warn(
                "Rejected unauthenticated request: {} {} from {}",
                request.getMethod(),
                request.getRequestURI(),
                request.getRemoteAddr());
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"mc-o11y-manager\", Bearer");
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(UNAUTHORIZED_BODY);
    }

    private boolean isExempt(HttpServletRequest request) {
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        String path = request.getRequestURI();
        if (path == null || path.contains("..")) {
            return false;
        }

        return path.equals("/api/o11y/readyz")
                || path.equals("/actuator/health")
                || path.startsWith("/actuator/health/")
                || path.equals("/api/docs")
                || path.equals("/swagger-ui.html")
                || path.startsWith("/swagger-ui/")
                || path.equals("/v3/api-docs")
                || path.startsWith("/v3/api-docs/");
    }

    private boolean isAuthenticated(String authHeader) {
        if (authHeader == null || authHeader.isBlank()) {
            return false;
        }

        if (authHeader.regionMatches(true, 0, "Basic ", 0, 6)) {
            return verifyBasicAuth(authHeader.substring(6).trim());
        }

        if (authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String token = authHeader.substring(7).trim();
            return jwksJwtVerifier.verify(token);
        }

        return false;
    }

    private boolean verifyBasicAuth(String encodedCredentials) {
        String expectedUser = authProperties.getUsername();
        String expectedPass = authProperties.getPassword();
        if (expectedUser == null
                || expectedUser.isEmpty()
                || expectedPass == null
                || expectedPass.isEmpty()
                || encodedCredentials.isEmpty()) {
            return false;
        }

        try {
            byte[] decodedBytes = Base64.getDecoder().decode(encodedCredentials);
            String decoded = new String(decodedBytes, StandardCharsets.UTF_8);
            int sep = decoded.indexOf(':');
            if (sep <= 0) {
                return false;
            }
            String providedUser = decoded.substring(0, sep);
            String providedPass = decoded.substring(sep + 1);
            boolean userMatch =
                    MessageDigest.isEqual(
                            providedUser.getBytes(StandardCharsets.UTF_8),
                            expectedUser.getBytes(StandardCharsets.UTF_8));
            boolean passMatch =
                    MessageDigest.isEqual(
                            providedPass.getBytes(StandardCharsets.UTF_8),
                            expectedPass.getBytes(StandardCharsets.UTF_8));
            return userMatch && passMatch;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
