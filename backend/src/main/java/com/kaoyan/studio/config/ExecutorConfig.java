package com.kaoyan.studio.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.security.concurrent.DelegatingSecurityContextExecutor;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

@Configuration
public class ExecutorConfig {
    @Bean(name = "taskExecutor")
    @Primary
    public Executor taskExecutor() {
        // 官方装饰器：提交任务时捕获 SecurityContext 并传递到工作虚拟线程，避免异步任务丢失登录态
        return new DelegatingSecurityContextExecutor(Executors.newVirtualThreadPerTaskExecutor());
    }
}
