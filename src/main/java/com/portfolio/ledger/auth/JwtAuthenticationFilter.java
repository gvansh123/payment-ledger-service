package com.portfolio.ledger.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.portfolio.ledger.exception.ProblemResponseWriter;
import com.portfolio.ledger.user.User;
import com.portfolio.ledger.user.UserRepository;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.NonTransientDataAccessResourceException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Optional;
import java.util.UUID;

@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(JwtAuthenticationFilter.class);
    private final JwtService jwtService;
    private final UserRepository userRepository;
    private final ObjectMapper objectMapper;

    public JwtAuthenticationFilter(JwtService jwtService, UserRepository userRepository, ObjectMapper objectMapper) {
        this.jwtService = jwtService;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header != null && header.startsWith("Bearer ")
                && SecurityContextHolder.getContext().getAuthentication() == null) {
            UUID userId;
            try {
                userId = jwtService.parseSubject(header.substring(7));
            } catch (JwtException | IllegalArgumentException ignored) {
                SecurityContextHolder.clearContext();
                userId = null;
            }
            if (userId != null) {
                Optional<User> user;
                try {
                    user = userRepository.findById(userId);
                } catch (DataAccessException | TransactionException exception) {
                    log.error("Failed to load the authenticated user ({})", exception.getClass().getSimpleName());
                    SecurityContextHolder.clearContext();
                    boolean unavailable = exception instanceof NonTransientDataAccessResourceException
                            || exception instanceof TransientDataAccessResourceException
                            || exception instanceof CannotCreateTransactionException;
                    ProblemResponseWriter.write(objectMapper, request, response,
                            unavailable ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.INTERNAL_SERVER_ERROR,
                            unavailable ? "Authentication service unavailable" : "Internal server error",
                            unavailable ? "AUTHENTICATION_SERVICE_UNAVAILABLE" : "INTERNAL_ERROR");
                    return;
                }
                user.map(UserPrincipal::from).ifPresent(principal -> {
                    var authentication = new UsernamePasswordAuthenticationToken(
                            principal, null, principal.getAuthorities());
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                });
            }
        }
        filterChain.doFilter(request, response);
    }
}
