package com.hamonsoft.netismaker.workrecord;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * 수신 주소의 문지기: 스위치 꺼짐 404 → 토큰 401 → 한도 429. 토큰은 Authorization 머리글에서만 읽는다.
 * 거절은 여기서 바로 쓴다 — sendError는 /error로 다시 들어가 다른 체인을 지난다.
 */
class WorkRecordTokenFilter extends OncePerRequestFilter {

    static final String AUTHORITY = "WORK_RECORD_INGEST";
    private static final String BEARER = "Bearer ";

    private final WorkRecordProperties properties;
    private final WorkRecordDeviceService devices;
    private final IngestRateLimiter limiter;

    WorkRecordTokenFilter(WorkRecordProperties properties, WorkRecordDeviceService devices,
                          IngestRateLimiter limiter) {
        this.properties = properties;
        this.devices = devices;
        this.limiter = limiter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        if (!properties.enabled()) {
            reject(response, HttpStatus.NOT_FOUND);
            return;
        }
        Optional<DevicePrincipal> device = bearer(request).flatMap(devices::authenticate);
        if (device.isEmpty()) {
            reject(response, HttpStatus.UNAUTHORIZED);
            return;
        }
        if (!limiter.tryAcquire(device.get().deviceId())) {
            reject(response, HttpStatus.TOO_MANY_REQUESTS);
            return;
        }
        SecurityContext context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(
                device.get(), null, List.of(new SimpleGrantedAuthority(AUTHORITY))));
        SecurityContextHolder.setContext(context);
        chain.doFilter(request, response);
    }

    private static Optional<String> bearer(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, BEARER, 0, BEARER.length())) return Optional.empty();
        return Optional.of(header.substring(BEARER.length()).trim());
    }

    private static void reject(HttpServletResponse response, HttpStatus status) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write("{\"message\":\"" + status.getReasonPhrase() + "\"}");
    }
}
