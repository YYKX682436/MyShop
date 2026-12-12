package com.myshop.config;

import jakarta.servlet.DispatcherType;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import com.myshop.repository.UserRepository;

@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final SessionAuthenticationFilter sessionAuthenticationFilter;
    private final CsrfCookieFilter csrfCookieFilter;
    private final CustomAuthenticationEntryPoint authenticationEntryPoint;
    private final CustomAccessDeniedHandler accessDeniedHandler;
    private final UserRepository users;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .headers(headers -> headers
                        .frameOptions(frame -> frame.deny())
                        .contentTypeOptions(contentType -> {})  // X-Content-Type-Options: nosniff
                        .httpStrictTransportSecurity(hsts -> hsts
                                .maxAgeInSeconds(31536000)
                                .includeSubDomains(true))
                )
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint(authenticationEntryPoint)
                        .accessDeniedHandler(accessDeniedHandler))
                .authorizeHttpRequests(auth -> auth
                        // Servlet error dispatches must retain their original status
                        // (notably 416 for an unsatisfiable public video range).
                        // A direct request to /error still follows normal rules.
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        // CORS preflight must reach Spring MVC before authentication is evaluated.
                        .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                        // Public endpoints
                        .requestMatchers("/auth/captcha", "/auth/register", "/auth/login").permitAll()
                        .requestMatchers(HttpMethod.GET, "/app-shell/resolve").permitAll()
                        .requestMatchers(HttpMethod.GET, "/products/**", "/categories", "/site/config", "/payment-channels", "/payment-providers").permitAll()
                        .requestMatchers(HttpMethod.GET, "/announcements", "/announcements/*").permitAll()
                        .requestMatchers(HttpMethod.POST, "/announcements/*/read", "/announcements/read-all", "/announcements/refresh", "/announcements/*/popup-close").permitAll()
                        .requestMatchers(HttpMethod.GET, "/support/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/support/conversations/send", "/support/conversations/*/read", "/support/conversations/*/after-sale-reply").permitAll()
                        .requestMatchers(HttpMethod.GET, "/orders/*", "/orders/*/export").permitAll()
                        .requestMatchers(HttpMethod.POST, "/orders").permitAll()
                        .requestMatchers(HttpMethod.POST, "/orders/*/refresh").permitAll()
                        .requestMatchers(HttpMethod.POST, "/orders/*/repay").permitAll()
                        .requestMatchers("/payments/webhook/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/supplier-callback/**", "/v3/**").permitAll()
                        .requestMatchers(request -> com.myshop.openapi.legacy.LegacyKayixinWire
                                .isReadRequest(request.getMethod(), request.getRequestURI())).permitAll()
                        .requestMatchers(HttpMethod.GET, "/uploads/**").permitAll()
                        .requestMatchers(HttpMethod.HEAD, "/uploads/**").permitAll()
                        // Private after-sale evidence is authorized again by
                        // the database ownership service before it is streamed.
                        .requestMatchers(HttpMethod.GET, "/after-sale-attachments/**").authenticated()
                        .requestMatchers(HttpMethod.GET, "/supplier-complaint-attachments/**").authenticated()
                        .requestMatchers(HttpMethod.POST, "/visit/track").permitAll()
                        // Authenticated user endpoints
                        .requestMatchers("/auth/logout").authenticated()
                        .requestMatchers("/user/**").authenticated()
                        // Admin endpoints
                        .requestMatchers("/admin/app-shell/config", "/admin/app-shell/config/**").hasRole("SUPER_ADMIN")
                        .requestMatchers("/admin/backup", "/admin/backup/**").hasRole("SUPER_ADMIN")
                        .requestMatchers("/admin/administrators/**").hasRole("SUPER_ADMIN")
                        .requestMatchers("/admin/**", "/upload/**").hasAnyRole("ADMIN", "SUPER_ADMIN")
                        // Default
                        .anyRequest().authenticated())
                .addFilterBefore(csrfCookieFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterBefore(sessionAuthenticationFilter, UsernamePasswordAuthenticationFilter.class)
                .addFilterAfter(new MessageIdentityFilter(users), SessionAuthenticationFilter.class);

        return http.build();
    }
}
