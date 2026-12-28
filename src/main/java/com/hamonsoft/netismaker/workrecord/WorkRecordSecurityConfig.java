package com.hamonsoft.netismaker.workrecord;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * 직접 작업 수신 주소 전용 체인 — PC 토큰만 받는다. JWT 체인(SecurityConfig)은 모든 Bearer를 JWT로 풀기 때문에
 * 그보다 앞에 둔다. 스위치가 꺼져도 체인은 남는다(없으면 JWT 체인으로 떨어져 404가 아니라 401이 된다).
 */
@Configuration
@Profile("api")
public class WorkRecordSecurityConfig {

    @Bean
    @Order(-1)
    public SecurityFilterChain workRecordIngestFilterChain(HttpSecurity http, WorkRecordProperties properties,
                                                           WorkRecordDeviceService devices,
                                                           IngestRateLimiter limiter) throws Exception {
        http
                .securityMatcher("/api/work-records/ingest/**")
                .csrf(csrf -> csrf.disable())
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .anyRequest().hasAuthority(WorkRecordTokenFilter.AUTHORITY))
                .exceptionHandling(e -> e
                        .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                // new로 만든다 — @Component면 모든 요청의 서블릿 필터로 등록된다
                .addFilterBefore(new WorkRecordTokenFilter(properties, devices, limiter),
                        UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
