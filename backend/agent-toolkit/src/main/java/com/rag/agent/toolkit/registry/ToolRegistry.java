package com.rag.agent.toolkit.registry;

import com.rag.agent.toolkit.config.ToolProperties;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ============================================================================
 * 统一工具注册中心 ToolRegistry（P11）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 启动期（afterSingletonsInstantiated，代理已就绪）扫描 {@code @Tool} 方法并托管元信息；
 *   2. 提供按名查询、可见工具列表、LangChain4j 标准工具表
 *      {@code Map<ToolSpecification, ToolExecutor>}（直接喂给 AiServices）；
 *   3. 每次取工具表时实时读取 ToolProperties → 单个工具开关 / 总开关热生效；
 *   4. 总开关关闭时返回空表：Agent 不再生成 function call，退化为纯文本问答。
 *
 * 元信息变更（名称/描述/Schema）需重启；启停/限流/白名单走 Nacos 热刷新。
 * ============================================================================
 */
public class ToolRegistry implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(ToolRegistry.class);

    private final ApplicationContext context;

    private final ToolProperties properties;

    private final ToolScanner scanner;

    private final Map<String, ToolDescriptor> byName = new LinkedHashMap<>();

    private final Map<String, ToolDescriptor> bySignature = new HashMap<>();

    private volatile boolean scannedOnce = false;

    /**
     * Spring 构造注入。
     *
     * @param context    Spring 容器
     * @param properties 工具配置
     */
    public ToolRegistry(ApplicationContext context, ToolProperties properties) {
        this(context, properties, new ToolScanner());
    }

    /**
     * 可注入扫描器的构造器（测试用）。
     *
     * @param context    Spring 容器
     * @param properties 工具配置
     * @param scanner    扫描器
     */
    public ToolRegistry(ApplicationContext context, ToolProperties properties, ToolScanner scanner) {
        this.context = context;
        this.properties = properties;
        this.scanner = scanner;
    }

    /** 全部单例就绪后再扫描，确保拿到的是 AOP 代理（切面才能生效）。 */
    @Override
    public void afterSingletonsInstantiated() {
        if (properties.isEnabled()) {
            rescan();
        } else {
            log.warn("[ToolRegistry] ai.agent.toolkit.enabled=false，注册中心不加载任何工具，Agent 退化为纯文本问答");
        }
    }

    /**
     * 重新扫描并替换注册表。
     *
     * @return 注册工具数
     */
    public synchronized int rescan() {
        List<ToolDescriptor> found = scanner.scan(context, properties);
        byName.clear();
        bySignature.clear();
        for (ToolDescriptor d : found) {
            ToolDescriptor previous = byName.putIfAbsent(d.name(), d);
            if (previous != null) {
                log.warn("[ToolRegistry] 工具名冲突，保留先注册者 name={} bean={} 冲突bean={}",
                        d.name(), previous.beanName(), d.beanName());
                continue;
            }
            bySignature.put(d.signature(), d);
        }
        scannedOnce = true;
        log.info("[ToolRegistry] 工具注册完成 count={} names={} scan-packages={}",
                byName.size(), byName.keySet(), properties.getScanPackages());
        return byName.size();
    }

    /** 总开关（Nacos 热生效）。 */
    public boolean enabled() {
        return properties.isEnabled();
    }

    /**
     * 单个工具是否可见/可调用（注解 + Nacos）。
     *
     * @param d 描述符
     * @return true = 启用
     */
    public boolean isToolEnabled(ToolDescriptor d) {
        return properties.isToolEnabled(d.name(), d.annotationEnabled());
    }

    /** 全部已注册工具（含禁用，供运维排查）。 */
    public List<ToolDescriptor> all() {
        return List.copyOf(byName.values());
    }

    /** 当前对模型可见的工具（总开关 + 单工具开关过滤）。 */
    public List<ToolDescriptor> visibleTools() {
        if (!enabled()) {
            return List.of();
        }
        List<ToolDescriptor> visible = new ArrayList<>();
        for (ToolDescriptor d : byName.values()) {
            if (isToolEnabled(d)) {
                visible.add(d);
            }
        }
        return visible;
    }

    /**
     * 按名查询（含禁用工具）。
     *
     * @param name 工具名
     * @return 描述符
     */
    public Optional<ToolDescriptor> find(String name) {
        return Optional.ofNullable(byName.get(name));
    }

    /**
     * 切面按方法反查描述符。
     *
     * @param method 目标方法
     * @return 描述符；null = 非注册工具
     */
    public ToolDescriptor findByMethod(Method method) {
        return bySignature.get(ToolDescriptor.signatureOf(method));
    }

    /**
     * 构建 LangChain4j 标准工具表（只含可见工具）。
     *
     * @return {ToolSpecification → ToolExecutor}
     */
    public Map<ToolSpecification, ToolExecutor> toolMap() {
        if (!enabled()) {
            return Map.of();
        }
        if (!scannedOnce && byName.isEmpty()) {
            // 热开启场景：启动时总开关关闭导致未扫描，首次取表时补扫
            rescan();
        }
        Map<ToolSpecification, ToolExecutor> map = new LinkedHashMap<>();
        for (ToolDescriptor d : visibleTools()) {
            map.put(d.specification(), new RegistryToolExecutor(d));
        }
        return map;
    }

    /** 已注册工具数量（含禁用）。 */
    public int size() {
        return byName.size();
    }

    /** 清空注册表（测试/热重载用）。 */
    public synchronized void clear() {
        byName.clear();
        bySignature.clear();
        scannedOnce = false;
    }

    /**
     * 运维快照（/internal/tool-agent/status 使用）。
     *
     * @return 状态 Map
     */
    public Map<String, Object> snapshot() {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("enabled", enabled());
        snap.put("registered", byName.size());
        List<Map<String, Object>> visible = new ArrayList<>();
        for (ToolDescriptor d : visibleTools()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", d.name());
            item.put("bean", d.beanName());
            visible.add(item);
        }
        snap.put("visible", visible.size());
        snap.put("visibleTools", visible);
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolDescriptor d : byName.values()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", d.name());
            item.put("description", d.description());
            item.put("enabled", isToolEnabled(d));
            item.put("permission", d.permission());
            item.put("rateLimitKey", d.rateLimitKey());
            item.put("rateLimitPerMinute", d.rateLimitPerMinute());
            item.put("allowedUsers", d.allowedUsers());
            item.put("redactFields", d.redactFields());
            item.put("bean", d.beanName());
            tools.add(item);
        }
        snap.put("tools", tools);
        return snap;
    }
}
