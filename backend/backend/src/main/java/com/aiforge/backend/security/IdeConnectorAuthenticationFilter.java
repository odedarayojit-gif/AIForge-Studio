package com.aiforge.backend.security;

import com.aiforge.backend.entity.IdeConnector;
import com.aiforge.backend.service.IdeConnectorTokenService;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;

@Component
public class IdeConnectorAuthenticationFilter
        extends OncePerRequestFilter {

    private static final String CONNECTOR_HEADER =
            "X-AIForge-Connector-Token";

    private static final String CONNECTOR_API_PREFIX =
            "/api/v1/ide/connector/";

    private final IdeConnectorTokenService tokenService;

    public IdeConnectorAuthenticationFilter(
            IdeConnectorTokenService tokenService
    ) {
        this.tokenService = tokenService;
    }

    @Override
    protected boolean shouldNotFilter(
            HttpServletRequest request
    ) {

        return !request.getServletPath()
                .startsWith(CONNECTOR_API_PREFIX);
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {

        String rawToken =
                request.getHeader(CONNECTOR_HEADER);

        if (rawToken == null || rawToken.isBlank()) {
            reject(response);
            return;
        }

        Optional<IdeConnector> result =
                tokenService.authenticateToken(rawToken);

        if (result.isEmpty()) {
            reject(response);
            return;
        }

        IdeConnector connector = result.get();

        if (connector.getUser() == null) {
            reject(response);
            return;
        }

        IdeConnectorPrincipal principal =
                new IdeConnectorPrincipal(
                        connector.getUser(),
                        connector.getId()
                );

        UsernamePasswordAuthenticationToken authentication =
                new UsernamePasswordAuthenticationToken(
                        principal,
                        null,
                        principal.getAuthorities()
                );

        authentication.setDetails(
                new WebAuthenticationDetailsSource()
                        .buildDetails(request)
        );

        SecurityContextHolder.getContext()
                .setAuthentication(authentication);

        filterChain.doFilter(request, response);
    }

    private void reject(HttpServletResponse response)
            throws IOException {

        SecurityContextHolder.clearContext();

        response.setStatus(
                HttpServletResponse.SC_UNAUTHORIZED
        );

        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        response.getWriter().write("""
                {
                  "status": 401,
                  "error": "Unauthorized",
                  "message": "IDE connector token is invalid or expired"
                }
                """);
    }
}