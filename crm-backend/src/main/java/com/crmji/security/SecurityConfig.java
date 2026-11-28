package com.crmji.security;

import com.crmji.audit.AuditService;
import com.crmji.shared.GlobalExceptionHandler;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtDecoders;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {
    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);
    private final AuthProperties props;
    private final ObjectMapper om;

    public SecurityConfig(AuthProperties props, ObjectMapper om) { this.props = props; this.om = om; }

    @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(11); }

    private SecretKey key() {
        byte[] b = props.jwtSecret().getBytes(StandardCharsets.UTF_8);
        if (b.length < 32) throw new IllegalStateException("crm.auth.jwt-secret must be at least 32 bytes");
        if (props.jwtSecret().startsWith("dev-only")) log.warn("Using the development JWT secret - set CRM_JWT_SECRET for any shared environment");
        return new SecretKeySpec(b, "HmacSHA256");
    }

    @Bean JwtEncoder jwtEncoder() { return new NimbusJwtEncoder(new ImmutableSecret<>(key())); }

    @Bean JwtDecoder jwtDecoder() {
        if (!props.local()) return JwtDecoders.fromIssuerLocation(props.oidcIssuerUri());
        NimbusJwtDecoder d = NimbusJwtDecoder.withSecretKey(key()).macAlgorithm(MacAlgorithm.HS256).build();
        OAuth2TokenValidator<Jwt> v = new DelegatingOAuth2TokenValidator<>(JwtValidators.createDefaultWithIssuer(props.issuer()));
        d.setJwtValidator(v);
        return d;
    }

    @Bean
    SecurityFilterChain chain(HttpSecurity http, JdbcClient jdbc, AuditService audit) throws Exception {
        CrmContextFilter ctx = new CrmContextFilter(jdbc, om);
        AuthenticationEntryPoint entry = (req, res, ex) -> {
            audit.write(null, null, null, "AUTH_REJECTED", "request", null, "DENIED", null, null, Map.of("path", req.getRequestURI(), "method", req.getMethod()));
            write(res, 401, "UNAUTHENTICATED", "Authentication required");
        };
        AccessDeniedHandler denied = (req, res, ex) -> {
            CrmPrincipal p = CrmPrincipal.current();
            audit.write(p == null ? null : p.tenantId(), p == null ? null : p.userId(), p == null ? null : p.email(),
                "ACCESS_DENIED", "request", null, "DENIED", null, null, Map.of("path", req.getRequestURI(), "method", req.getMethod()));
            write(res, 403, "FORBIDDEN", "You do not have permission for this action");
        };
        http.csrf(AbstractHttpConfigurer::disable)   // stateless bearer-token API, no cookies: CSRF does not apply
            .cors(c -> c.configurationSource(corsSource()))
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(a -> a
                .requestMatchers("/api/v1/auth/register-tenant", "/api/v1/auth/login", "/api/v1/auth/refresh", "/api/v1/auth/accept-invite", "/api/v1/auth/mfa/verify").permitAll()
                .requestMatchers("/api/v1/public/**").permitAll()
                .requestMatchers("/actuator/health/**", "/actuator/info", "/api/v1/openapi/**", "/api/v1/docs/**", "/swagger-ui/**", "/v3/api-docs/**").permitAll()
                .anyRequest().authenticated())
            .oauth2ResourceServer(o -> o.jwt(j -> {}).authenticationEntryPoint(entry).accessDeniedHandler(denied))
            .exceptionHandling(e -> e.authenticationEntryPoint(entry).accessDeniedHandler(denied))
            .addFilterBefore(new com.crmji.integration.ApiKeyFilter(jdbc, om), BearerTokenAuthenticationFilter.class)
            .addFilterAfter(ctx, BearerTokenAuthenticationFilter.class);
        return http.build();
    }

    private void write(HttpServletResponse res, int status, String code, String msg) throws java.io.IOException {
        res.setStatus(status);
        res.setContentType(MediaType.APPLICATION_JSON_VALUE);
        om.writeValue(res.getOutputStream(), GlobalExceptionHandler.body(status, code, msg, null).getBody());
    }

    @Value("${crm.cors-origins:}") private String corsOrigins;

    private CorsConfigurationSource corsSource() {
        CorsConfiguration c = new CorsConfiguration();
        List<String> origins = Arrays.stream(corsOrigins.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
        c.setAllowedOrigins(origins);
        c.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        c.setAllowedHeaders(List.of("Authorization", "Content-Type", "X-Correlation-Id", "Idempotency-Key"));
        c.setExposedHeaders(List.of("X-Correlation-Id", "Content-Disposition"));
        c.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource s = new UrlBasedCorsConfigurationSource();
        s.registerCorsConfiguration("/api/**", c);
        return s;
    }
}
