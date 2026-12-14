package com.zxh.interfaces.common;

import com.zxh.application.auth.AuthService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Set;

public class JwtAuthFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(JwtAuthFilter.class);
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String PROTECTED_API_PREFIX = "/api/v1/";
    private static final Set<String> PUBLIC_API_PATHS = Set.of(
            "/api/v1/health",
            "/api/v1/auth/register",
            "/api/v1/auth/login"
    );

    private final AuthService authService;
    private final ObjectMapper objectMapper;

    public JwtAuthFilter(AuthService authService, ObjectMapper objectMapper) {
        this.authService = authService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        if (path == null || !path.startsWith(PROTECTED_API_PREFIX)) {
            return true;
        }
        return PUBLIC_API_PATHS.contains(path);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        try {
            String rawToken = extractBearerToken(request.getHeader(HttpHeaders.AUTHORIZATION));
            AuthenticatedUser authenticatedUser = authService.authenticate(rawToken);
            AuthContextHolder.set(authenticatedUser);
            try {
                filterChain.doFilter(request, response);
            } finally {
                AuthContextHolder.clear();
            }
        } catch (BizException ex) {
            ErrorCode errorCode = ex.errorCode();
            log.warn(
                    "Authentication filter rejected request [path={}, code={}, status={}, detail={}]",
                    request.getRequestURI(),
                    errorCode.code(),
                    errorCode.httpStatus(),
                    ex.detailMessage()
            );
            writeJsonError(response, errorCode, ex.userMessage());
        } catch (Exception ex) {
            log.error("Unexpected error in JwtAuthFilter [path={}]", request.getRequestURI(), ex);
            writeJsonError(response, ErrorCode.SYS_INTERNAL_ERROR, ErrorCode.SYS_INTERNAL_ERROR.userMessage());
        }
    }

    private static String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = authorizationHeader.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    private void writeJsonError(
            HttpServletResponse response,
            ErrorCode errorCode,
            String userMessage
    ) throws IOException {
        response.setStatus(errorCode.httpStatus());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        String payload = objectMapper.writeValueAsString(ApiResponse.error(errorCode, userMessage));
        response.getWriter().write(payload);
    }
}
