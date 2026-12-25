package com.kaoyan.studio.config;

import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 复用 Spring 容器 ObjectMapper 配置的 Jackson 类型处理器（供 JSON 列自动映射对象/数组） */
public class JsonTypeHandler extends JacksonTypeHandler {
    public JsonTypeHandler(Class<?> type) {
        super(type);
    }
}
