package com.aiforge.backend.config;

import com.aiforge.backend.security.CustomAccessDeniedHandler;
import com.aiforge.backend.security.CustomAuthenticationEntryPoint;
import com.aiforge.backend.security.JwtAuthenticationFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.http.HttpMethod;
import com.aiforge.backend.security.IdeConnectorAuthenticationFilter;

@Configuration
public class SecurityConfig {

    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final CustomAuthenticationEntryPoint
            customAuthenticationEntryPoint;
    private final CustomAccessDeniedHandler
            customAccessDeniedHandler;
    private final IdeConnectorAuthenticationFilter ideConnectorAuthenticationFilter;

    public SecurityConfig(
            JwtAuthenticationFilter jwtAuthenticationFilter,
            CustomAuthenticationEntryPoint customAuthenticationEntryPoint,
            CustomAccessDeniedHandler customAccessDeniedHandler,
            IdeConnectorAuthenticationFilter ideConnectorAuthenticationFilter
    ) {
        this.jwtAuthenticationFilter = jwtAuthenticationFilter;
        this.customAuthenticationEntryPoint =
                customAuthenticationEntryPoint;

        this.customAccessDeniedHandler =
                customAccessDeniedHandler;
        this.ideConnectorAuthenticationFilter =
                ideConnectorAuthenticationFilter;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(
            HttpSecurity http
    ) throws Exception {

        http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> {})

                .sessionManagement(session ->
                        session.sessionCreationPolicy(
                                SessionCreationPolicy.STATELESS
                        )
                )

                .authorizeHttpRequests(auth -> auth

                        .requestMatchers(
                                "/swagger-ui/**",
                                "/v3/api-docs/**",
                                "/swagger-ui.html"
                        ).permitAll()


                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/ide/pair"
                        ).permitAll()

                        .requestMatchers(
                                "/api/v1/ide/connector/**"
                        ).authenticated()


                        .requestMatchers(
                                "/api/v1/auth/login",
                                "/api/v1/auth/register",
                                "/api/v1/auth/refresh"
                        )
                        .permitAll()
                        .requestMatchers("/api/test/xkiro").hasRole("ADMIN")
                        .requestMatchers("/api/v1/auth/logout")
                        .authenticated()

                        .requestMatchers("/api/v1/admin/**")
                        .hasRole("ADMIN")
                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/v1/users"
                        )
                        .hasRole("ADMIN")

                        .requestMatchers(
                                HttpMethod.GET,
                                "/api/v1/agent-tasks/state",
                                "/api/v1/agent-tasks/*",
                                "/api/v1/agent-tasks/*/approvals",
                                "/api/v1/desktop-companion/status",
                                "/api/v1/missions",
                                "/api/v1/missions/*"
                        ).authenticated()
                        .requestMatchers(
                                HttpMethod.POST,
                                "/api/v1/agent-tasks/worker/claim",
                                "/api/v1/agent-tasks/*/worker/**",
                                "/api/v1/agent-tasks/*/approvals",
                                "/api/v1/agent-tasks/*/approvals/*/worker/**",
                                "/api/v1/agent-tasks/*/approvals/*/approve",
                                "/api/v1/agent-tasks/*/approvals/*/reject",
                                "/api/v1/code-agent/apply-guarded-batch",
                                "/api/v1/code-agent/unified-context",
                                "/api/v1/project-files/search",
                                "/api/v1/project-files/cancel/*",
                                "/api/v1/project-files/list-directory",
                                "/api/v1/project-files/read",
                                "/api/v1/missions/*/advance"
                        ).authenticated()

                        .anyRequest()
                        .access(nonWorkerAuthenticated())
                )

                .exceptionHandling(exception -> exception

                        .authenticationEntryPoint(
                                customAuthenticationEntryPoint
                        )

                        .accessDeniedHandler(
                                customAccessDeniedHandler
                        )
                )

                .addFilterBefore(
                        jwtAuthenticationFilter,
                        UsernamePasswordAuthenticationFilter.class
                )
                .addFilterBefore(
                        ideConnectorAuthenticationFilter,
                        JwtAuthenticationFilter.class
                );
        return http.build();
    }

    private static AuthorizationManager<RequestAuthorizationContext> nonWorkerAuthenticated() {
        return (authentication, context) -> {
            Authentication auth = authentication.get();
            boolean ok = auth != null
                    && auth.isAuthenticated()
                    && !(auth instanceof AnonymousAuthenticationToken)
                    && auth.getAuthorities().stream()
                    .noneMatch(a -> "SCOPE_WORKER".equals(a.getAuthority()));
            return new AuthorizationDecision(ok);
        };
    }
}