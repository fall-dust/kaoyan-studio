package com.kaoyan.studio.config;

import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.baomidou.mybatisplus.core.handlers.MetaObjectHandler;
import com.kaoyan.studio.common.CurrentUser;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.StringValue;
import org.apache.ibatis.reflection.MetaObject;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.LocalDateTime;
import java.util.Set;

@Configuration
public class MybatisPlusConfig {

    /** 仅对严格以 uid 列做归属且主要为单表查询的用户私有表启用官方多租户插件 */
    private static final Set<String> UID_TENANT_TABLES = Set.of(
            "answer_record", "practice_attempt", "drill_state", "drill_progress",
            "study_time_log", "paper_score", "ai_chat_session"
    );

    @Bean
    public MybatisPlusInterceptor mybatisPlusInterceptor() {
        MybatisPlusInterceptor interceptor = new MybatisPlusInterceptor();
        TenantLineInnerInterceptor tenant = new TenantLineInnerInterceptor(new TenantLineHandler() {
            @Override
            public Expression getTenantId() {
                String uid = CurrentUser.uidOrNull();
                return new StringValue(uid == null ? "__anonymous__" : uid);
            }

            @Override
            public String getTenantIdColumn() {
                return "uid";
            }

            @Override
            public boolean ignoreTable(String tableName) {
                String logical = tableName.toLowerCase().startsWith("studio_")
                        ? tableName.toLowerCase().substring("studio_".length())
                        : tableName.toLowerCase();
                return !UID_TENANT_TABLES.contains(logical);
            }
        });
        interceptor.addInnerInterceptor(tenant);
        interceptor.addInnerInterceptor(new PaginationInnerInterceptor(DbType.MYSQL));
        return interceptor;
    }

    @Bean
    public MetaObjectHandler auditMetaObjectHandler() {
        return new MetaObjectHandler() {
            @Override
            public void insertFill(MetaObject metaObject) {
                this.strictInsertFill(metaObject, "createdAt", LocalDateTime.class, LocalDateTime.now());
                this.strictInsertFill(metaObject, "updatedAt", LocalDateTime.class, LocalDateTime.now());
                if (metaObject.hasSetter("uid")) {
                    Object existing = getFieldValByName("uid", metaObject);
                    if (existing == null) {
                        String uid = CurrentUser.uidOrNull();
                        if (uid != null) this.strictInsertFill(metaObject, "uid", String.class, uid);
                    }
                }
            }

            @Override
            public void updateFill(MetaObject metaObject) {
                this.strictUpdateFill(metaObject, "updatedAt", LocalDateTime.class, LocalDateTime.now());
            }
        };
    }
}
