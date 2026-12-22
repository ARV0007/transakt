package com.transakt.transakt.common;

import com.transakt.transakt.auth.JwtAuthFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
public class SecurityConfig {

    private final ApiKeyFilter apiKeyFilter;
    private final JwtAuthFilter jwtAuthFilter;
    private final RateLimitFilter rateLimitFilter;

    public SecurityConfig(ApiKeyFilter apiKeyFilter,
                          JwtAuthFilter jwtAuthFilter,
                          RateLimitFilter rateLimitFilter) {
        this.apiKeyFilter = apiKeyFilter;
        this.jwtAuthFilter = jwtAuthFilter;
        this.rateLimitFilter = rateLimitFilter;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
                // Safe to switch off: credentials travel in headers, never in cookies, so there is
                // nothing for a hostile page to ride on. STATELESS keeps it that way - no
                // JSESSIONID is ever issued, and anonymous requests cannot fill memory with sessions.
                .csrf(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                // Uses the CorsConfigurationSource bean (CorsConfig). Spring Security's CORS
                // filter runs before ours, so a browser's preflight OPTIONS is answered there
                // and never reaches the API key check or the login rate limiter.
                .cors(Customizer.withDefaults())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/error").permitAll()
                        .requestMatchers("/api/v1/health").permitAll()
                        .requestMatchers("/api/v1/auth/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/v1/merchants").permitAll()
                        // ABOVE the ADMIN rule, and it has to be. authorizeHttpRequests
                        // is first-match-wins, so putting this line after the next one
                        // would route every merchant reading or editing its own record
                        // into the ADMIN check and return a silent 403.
                        //
                        // Deliberately NOT scoped to one HTTP method. "/me" can only ever
                        // mean the caller - there is no id in the path to forge - so no
                        // method reachable here can elevate anything, and a route added to
                        // /me later cannot be forgotten from this list. That omission is
                        // exactly the bug this comment exists to prevent.
                        .requestMatchers("/api/v1/merchants/me").authenticated()
                        .requestMatchers("/api/v1/merchants/**").hasRole("ADMIN")
                        .anyRequest().authenticated()
                )
                .addFilterBefore(apiKeyFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(jwtAuthFilter, ApiKeyFilter.class)
                .addFilterAfter(rateLimitFilter, ApiKeyFilter.class);

        return http.build();
    }
}