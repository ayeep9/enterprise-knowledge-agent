package com.rag.gateway.ops;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;

import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * ============================================================================
 * P29/D1 Seata 集群连通性前置校验 SeataEnvironmentPostProcessor
 * ----------------------------------------------------------------------------
 * 问题：prod compose 曾注入 SEATA_ENABLED=true，但 grouplist 写死回环
 * 127.0.0.1:18091；容器内没有 TC，globalTransactionScanner 在上下文刷新阶段
 * 反复连接失败，导致 gateway CrashLoop。
 *
 * 方案：在 Environment 准备完成后、ApplicationContext 刷新之前校验：
 *   1) seata.enabled=true 时必须显式提供 seata.service.grouplist.default；
 *   2) grouplist 中的 TC 地址必须可达，否则直接拒绝启动并给出明确信息。
 * seata.enabled=false（默认）时本处理器不做任何事，完全保持旧行为。
 *
 * 注册：META-INF/spring.factories
 *   org.springframework.boot.env.EnvironmentPostProcessor=\
 *   com.rag.gateway.ops.SeataEnvironmentPostProcessor
 * ============================================================================
 */
public class SeataEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    private static final int CONNECT_TIMEOUT_MS = 3000;

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        if (!enabled(environment)) {
            return;
        }
        String grouplist = firstNonBlank(
                environment.getProperty("SEATA_GROUPLIST"),
                environment.getProperty("seata.service.grouplist.default"));
        if (grouplist == null || grouplist.isBlank()) {
            throw new IllegalStateException(
                    "[deploy] seata.enabled=true 但 seata.service.grouplist.default / SEATA_GROUPLIST 未配置");
        }
        for (String raw : grouplist.split(",")) {
            String address = raw.trim();
            if (!address.isEmpty()) {
                check(address);
            }
        }
    }

    private boolean enabled(Environment environment) {
        String raw = firstNonBlank(
                environment.getProperty("SEATA_ENABLED"),
                environment.getProperty("seata.enabled"));
        return raw != null && Boolean.parseBoolean(raw.trim());
    }

    private void check(String address) {
        String host = address;
        int port = 8091;
        int idx = address.lastIndexOf(':');
        if (idx > 0) {
            host = address.substring(0, idx);
            try {
                port = Integer.parseInt(address.substring(idx + 1).trim());
            } catch (NumberFormatException ex) {
                throw new IllegalStateException("[deploy] Seata TC 地址非法: " + address);
            }
        }
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        } catch (Exception ex) {
            throw new IllegalStateException(
                    "[deploy] seata.enabled=true 但 Seata TC 不可达 " + address + ": " + ex.getMessage(), ex);
        }
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        return second;
    }

    @Override
    public int getOrder() {
        // 早于业务 EnvironmentPostProcessor（Milvus/Nacos 模式），失败即终止
        return Ordered.HIGHEST_PRECEDENCE + 10;
    }
}
