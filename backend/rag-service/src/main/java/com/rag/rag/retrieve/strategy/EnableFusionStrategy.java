package com.rag.rag.retrieve.strategy;

import com.rag.rag.retrieve.strategy.config.RetrievalFusionConfiguration;
import org.springframework.context.annotation.Import;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * ============================================================================
 * 启用融合策略扩展 @EnableFusionStrategy（P21）
 * ----------------------------------------------------------------------------
 * 对**不在 `com.rag` 扫描范围内**的宿主应用（例如外部项目只想复用排序 SPI），
 * 在启动类上标注本注解即可导入 {@link RetrievalFusionConfiguration}（参数读取器/三策略/
 * 工厂/指标/监听器）。本项目 gateway 与 rag-service 均扫描 `com.rag`，配置类已被
 * 组件扫描自动装配，无需额外标注。
 * ============================================================================
 */
@Documented
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Import(RetrievalFusionConfiguration.class)
public @interface EnableFusionStrategy {
}
