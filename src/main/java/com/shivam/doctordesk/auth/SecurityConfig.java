package com.shivam.doctordesk.auth;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.List;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.convert.converter.Converter;
import org.springframework.http.HttpMethod;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

/**
 * Spring Security wiring for clinic auth (issue #33).
 *
 * <ul>
 *   <li>CSRF protection stays enabled except for the stateless Bearer
 *       API ({@code /api/**}, no cookies to forge) and the
 *       signature-verified Meta webhook.</li>
 *   <li>Stateless JWT resource server: {@code /api/**} requires a clinic
 *       access token, except the public auth endpoints (login, refresh,
 *       logout, password reset), the WhatsApp webhook and health.</li>
 *   <li>{@code /api/admin/**} is permitted at the filter level because
 *       two credentials are accepted there and both are enforced by
 *       {@code AdminApiKeyInterceptor}: the pilot shared admin API key,
 *       or a clinic JWT whose clinic/role are checked against the path.
 *       A presented-but-invalid Bearer token is still rejected with 401
 *       by the resource-server filter before the interceptor runs.</li>
 *   <li>Method security is on, so portal endpoints can use
 *       {@code @PreAuthorize("hasRole('ADMIN')")} etc.; the service
 *       layer re-checks roles and tenant scope regardless.</li>
 *   <li>CORS allows only the configured DoctorDesk frontend origins
 *       ({@code auth.cors-allowed-origins}).</li>
 * </ul>
 */
@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@EnableConfigurationProperties(AuthProperties.class)
public class SecurityConfig {

    private static final Logger LOG = LoggerFactory.getLogger(SecurityConfig.class);

    private final AuthProperties properties;

    public SecurityConfig(AuthProperties properties) {
        this.properties = properties;
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecretKey jwtSecretKey() {
        String secret = properties.jwtSecret();
        if (secret == null || secret.isBlank()) {
            LOG.warn("AUTH_JWT_SECRET is not set: clinic access tokens are signed with an "
                    + "ephemeral per-boot key and every restart logs the portal out. "
                    + "Set AUTH_JWT_SECRET (>= 32 chars) in production.");
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            return new SecretKeySpec(random, "HmacSHA256");
        }
        return new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256");
    }

    @Bean
    public JwtEncoder jwtEncoder(SecretKey jwtSecretKey) {
        return NimbusJwtEncoder.withSecretKey(jwtSecretKey)
                .algorithm(MacAlgorithm.HS256)
                .build();
    }

    @Bean
    public JwtDecoder jwtDecoder(SecretKey jwtSecretKey) {
        return NimbusJwtDecoder.withSecretKey(jwtSecretKey)
                .macAlgorithm(MacAlgorithm.HS256)
                .build();
    }

    /** JWT claims -&gt; {@link ClinicPrincipal} + {@code ROLE_*} authority. */
    @Bean
    public Converter<Jwt, AbstractAuthenticationToken> clinicJwtAuthenticationConverter() {
        return jwt -> {
            ClinicPrincipal principal = principalFrom(jwt);
            return new JwtAuthenticationToken(jwt, principal,
                    List.of(new SimpleGrantedAuthority(principal.role().authority())));
        };
    }

    static ClinicPrincipal principalFrom(Jwt jwt) {
        return new ClinicPrincipal(
                java.util.UUID.fromString(jwt.getSubject()),
                java.util.UUID.fromString(jwt.getClaimAsString("clinic_id")),
                ClinicRole.valueOf(jwt.getClaimAsString("role")),
                jwt.getClaimAsString("doctor_id") == null
                        ? null
                        : java.util.UUID.fromString(jwt.getClaimAsString("doctor_id")),
                jwt.getClaimAsString("name"),
                jwt.getClaimAsString("email"));
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration cors = new CorsConfiguration();
        cors.setAllowedOrigins(properties.corsAllowedOrigins());
        cors.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        cors.setAllowedHeaders(List.of("Authorization", "Content-Type",
                "X-Admin-Api-Key", "X-Admin-Actor", "Idempotency-Key",
                // Conditional polling of the handoff inbox (issue #37).
                "If-None-Match"));
        cors.setExposedHeaders(List.of("ETag"));
        cors.setAllowCredentials(false);
        cors.setMaxAge(3600L);
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/api/**", cors);
        return source;
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http,
                                                   Converter<Jwt, AbstractAuthenticationToken> converter)
            throws Exception {
        http
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/**", "/webhook", "/webhook/**"))
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(authorize -> authorize
                        .requestMatchers(HttpMethod.POST,
                                "/api/auth/login", "/api/auth/refresh", "/api/auth/logout",
                                "/api/auth/password-reset/request",
                                "/api/auth/password-reset/confirm")
                        .permitAll()
                        .requestMatchers("/webhook", "/webhook/**",
                                "/actuator/health", "/actuator/health/**", "/health")
                        .permitAll()
                        // Enforced by AdminApiKeyInterceptor (admin key or clinic JWT).
                        .requestMatchers("/api/admin/**").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2.jwt(jwt ->
                        jwt.jwtAuthenticationConverter(converter)))
                .httpBasic(httpBasic -> httpBasic.disable())
                .formLogin(form -> form.disable());
        return http.build();
    }
}
