package com.kaoyan.studio.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

import java.io.File;
import java.io.IOException;

@Configuration
public class WebConfig implements WebMvcConfigurer {

    @Value("${kaoyan.upload-dir}")
    private String uploadDir;

    @Value("${kaoyan.web-root:}")
    private String webRoot;

    @Value("${kaoyan.report-dir:报告}")
    private String reportDir;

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
    public void addViewControllers(org.springframework.web.servlet.config.annotation.ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        String abs = new File(uploadDir).getAbsolutePath().replace('\\', '/');
        if (!abs.endsWith("/")) abs += "/";
        registry.addResourceHandler("/uploads/**").addResourceLocations("file:" + abs);

        String repAbs = new File(reportDir).getAbsolutePath().replace('\\', '/');
        if (!repAbs.endsWith("/")) repAbs += "/";
        registry.addResourceHandler("/reports/**").addResourceLocations("file:" + repAbs);

        // 前端产物：优先使用外部配置目录（方便构建后直接替换 dist 而无需重打 jar），否则用 classpath:/static/
        String location = (webRoot != null && !webRoot.isBlank())
                ? "file:" + new File(webRoot).getAbsolutePath().replace('\\', '/') + "/"
                : "classpath:/static/";
        registry.addResourceHandler("/**")
                .addResourceLocations(location)
                .resourceChain(true)
                .addResolver(new PathResourceResolver() {
                    @Override
                    protected Resource getResource(String resourcePath, Resource locationRes) throws IOException {
                        Resource requested = locationRes.createRelative(resourcePath);
                        if (resourcePath.isEmpty() || resourcePath.endsWith("/") || requested.getFile().isDirectory()) {
                            Resource idx = locationRes.createRelative("index.html");
                            return idx.exists() ? idx : null;
                        }
                        if (requested.exists() && requested.isReadable()) return requested;
                        if (resourcePath.startsWith("api/") || resourcePath.startsWith("uploads/") || resourcePath.startsWith("reports/")) return null;
                        Resource index = locationRes.createRelative("index.html");
                        return index.exists() ? index : null;
                    }
                });
    }
}
