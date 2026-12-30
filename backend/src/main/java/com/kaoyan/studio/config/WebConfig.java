package com.kaoyan.studio.config;

import com.kaoyan.studio.security.MustChangePasswordInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.File;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Value("${kaoyan.upload-dir}")
    private String uploadDir;

    private final MustChangePasswordInterceptor mustChangeInterceptor;

    public WebConfig(MustChangePasswordInterceptor mustChangeInterceptor) {
        this.mustChangeInterceptor = mustChangeInterceptor;
    }

    @Value("${kaoyan.report-dir:报告}")
    private String reportDir;

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(mustChangeInterceptor).addPathPatterns("/api/**");
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns("http://127.0.0.1:*", "http://localhost:*")
                .allowedMethods("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String abs = new File(uploadDir).getAbsolutePath().replace('\\', '/');
        if (!abs.endsWith("/")) abs += "/";
        registry.addResourceHandler("/uploads/**").addResourceLocations("file:" + abs);

        String repAbs = new File(reportDir).getAbsolutePath().replace('\\', '/');
        if (!repAbs.endsWith("/")) repAbs += "/";
        registry.addResourceHandler("/reports/**").addResourceLocations("file:" + repAbs);
        // 前端页面由独立静态服务（frontend/ 与 tools/start-frontend.ps1）提供，后端只负责 API 与文件资源。
    }
}
