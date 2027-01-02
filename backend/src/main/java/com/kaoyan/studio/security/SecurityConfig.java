package com.kaoyan.studio.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.session.SessionRegistry;
import org.springframework.security.core.session.SessionRegistryImpl;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.session.HttpSessionEventPublisher;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authenticationManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }

    @Bean
    public SessionRegistry sessionRegistry() {
        return new SessionRegistryImpl();
    }

    @Bean
    public HttpSessionEventPublisher httpSessionEventPublisher() {
        return new HttpSessionEventPublisher();
    }

    /** 会话纪元校验（切片 18）：只挂在 Spring Security 过滤链里，关闭 Boot 对 Filter Bean 的自动注册避免重复执行。 */
    @Bean
    public SessionEpochFilter sessionEpochFilter(org.springframework.jdbc.core.JdbcTemplate jdbc) {
        return new SessionEpochFilter(jdbc);
    }

    @Bean
    public org.springframework.boot.web.servlet.FilterRegistrationBean<SessionEpochFilter> sessionEpochFilterRegistration(
            SessionEpochFilter filter) {
        var reg = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(filter);
        reg.setEnabled(false);
        return reg;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, SessionRegistry sessionRegistry,
                                           SessionEpochFilter sessionEpochFilter) throws Exception {
        http
            .csrf(csrf -> csrf
                .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                .csrfTokenRequestHandler(new CsrfTokenRequestAttributeHandler())
            )
            .sessionManagement(sm -> sm
                .sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED)
                .maximumSessions(-1)
                .sessionRegistry(sessionRegistry)
            )
            .authorizeHttpRequests(auth -> auth
                .requestMatchers(
                    "/api/auth/login", "/api/auth/register", "/api/auth/username-availability",
                    "/api/auth/csrf", "/api/auth/me",
                    "/api/health", "/actuator/health", "/actuator/health/**",
                    "/uploads/**"
                ).permitAll()
                .requestMatchers("/api/**", "/reports/**").authenticated()
                .anyRequest().permitAll()
            )
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
            )
            .headers(h -> h
                .contentTypeOptions(org.springframework.security.config.Customizer.withDefaults())
                // 用户上传目录统一禁脚本执行（SVG 矢量题图仍可在 <img> 中正常显示，直接打开 URL 不会执行脚本/发起外链）
                .addHeaderWriter((req, res) -> {
                    String uri = req.getRequestURI();
                    if (uri != null && uri.startsWith("/uploads/")) {
                        res.setHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; img-src 'self' data:;");
                    }
                })
            )
            .formLogin(AbstractHttpConfigurer::disable)
            .httpBasic(AbstractHttpConfigurer::disable)
            .logout(AbstractHttpConfigurer::disable);

        // 在 SecurityContextHolderFilter 之后执行：此时 SecurityContext 已从会话恢复，可拿到登录用户
        http.addFilterAfter(sessionEpochFilter,
                org.springframework.security.web.context.SecurityContextHolderFilter.class);

        return http.build();
    }
}
