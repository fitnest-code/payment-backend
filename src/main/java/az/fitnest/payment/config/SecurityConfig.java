package az.fitnest.payment.config;

import az.fitnest.payment.security.FitnestSecurityFilter;
import lombok.RequiredArgsConstructor;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;

import java.util.List;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final FitnestSecurityFilter securityFilter;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        return http
                .csrf(AbstractHttpConfigurer::disable)
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .sessionManagement(session ->
                        session.sessionCreationPolicy(SessionCreationPolicy.STATELESS)
                )
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/api/v1/internal/**").authenticated()
                        .requestMatchers("/.well-known/jwks.json", "/payment/.well-known/jwks.json").permitAll()
                        .requestMatchers("/epoint/result").permitAll()
                        .requestMatchers("/payment/result").permitAll()
                        .requestMatchers("/payment/callback").permitAll()
                        .requestMatchers("/payment/epoint/callback").permitAll()
                        .requestMatchers("/payment/payment/status/**").permitAll()
                        .requestMatchers("/payment/redirect/**").permitAll()
                        // ABB (Azericard) endpoints — secured via RSA P_SIGN, not JWT
                        .requestMatchers("/payment/abb/callback").permitAll()
                        .requestMatchers("/payment/abb/redirect/**").permitAll()
                        .requestMatchers("/payment/abb/installment").permitAll()
                        // ABB BNPL callback — secured via HMAC (X-Signature) or Basic Auth, not FitNest JWT
                        .requestMatchers("/payment/abb/bnpl/callback").permitAll()
                        .requestMatchers("/api/v2/payment/abb/bnpl/callback").permitAll()
                        // Refunds are admin-only (PO decision): they move money and cancel the subscription.
                        .requestMatchers("/payment/abb/bnpl/*/reverse", "/api/v2/payment/abb/bnpl/*/reverse",
                                "/payment/abb/bnpl/*/partial-reverse", "/api/v2/payment/abb/bnpl/*/partial-reverse")
                        .hasRole("ADMIN")
                        // Card-provider refunds/reversals move money: admin-only as well.
                        // ABB complete/reversals are operator calls; action/status stays open to the owner (controller).
                        .requestMatchers("/payment/bob/refund", "/payment/kapital/refund", "/payment/abb/action/complete",
                                "/payment/abb/action/reverse-online", "/payment/abb/action/reverse-offline")
                        .hasRole("ADMIN")
                        .requestMatchers("/payment/abb/bnpl/terms").permitAll()
                        .requestMatchers("/payment/abb/bnpl/terms/detail").permitAll()
                        .requestMatchers("/api/v2/payment/abb/bnpl/terms").permitAll()
                        .requestMatchers("/api/v2/payment/abb/bnpl/terms/detail").permitAll()
                        // Bank of Baku (SmartVista) endpoints
                        .requestMatchers("/payment/bob/callback").permitAll()
                        .requestMatchers("/payment/bob/redirect/**").permitAll()
                        .requestMatchers("/payment/bob/installment").permitAll()
                        // Kapital Bank HPP return URL — payer arrives from the bank without a JWT;
                        // status is re-verified server-side via GET /order, never trusted from the query.
                        .requestMatchers("/payment/kapital/result").permitAll()
                        .requestMatchers("/api/v1/payments/kapital/result").permitAll()
                        // Taksit chip list for checkout (same stance as ABB/BOB installment GET)
                        .requestMatchers("/payment/kapital/installment").permitAll()
                        .requestMatchers("/api/v2/payment/kapital/installment").permitAll()
                        .requestMatchers("/swagger-ui/**").permitAll()
                        .requestMatchers("/v3/api-docs/**").permitAll()
                        .requestMatchers("/swagger-ui.html").permitAll()
                        .requestMatchers("/actuator/**").permitAll()
                        .anyRequest().authenticated()
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) -> {
                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json");
                            String path = request.getRequestURI();
                            String timestamp = java.time.OffsetDateTime.now().toString();
                            String json = String.format("{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"Unauthorized\",\"status\":401,\"path\":\"%s\",\"timestamp\":\"%s\"}}", path, timestamp);
                            response.getWriter().write(json);
                        })
                        .accessDeniedHandler((request, response, accessDeniedException) -> {
                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json");
                            String path = request.getRequestURI();
                            String timestamp = java.time.OffsetDateTime.now().toString();
                            String json = String.format("{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"Unauthorized\",\"status\":401,\"path\":\"%s\",\"timestamp\":\"%s\"}}", path, timestamp);
                            response.getWriter().write(json);
                        })
                )
                .addFilterBefore(this.securityFilter, UsernamePasswordAuthenticationFilter.class)
                .build();
    }

    @Bean
    public UserDetailsService userDetailsService() {
        return username -> {
            throw new UsernameNotFoundException("User not found: " + username);
        };
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();
        configuration.setAllowedOrigins(List.of("*"));
        configuration.setAllowedMethods(List.of("GET", "POST", "PUT", "DELETE", "OPTIONS", "PATCH"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setExposedHeaders(List.of("*"));

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }
}
