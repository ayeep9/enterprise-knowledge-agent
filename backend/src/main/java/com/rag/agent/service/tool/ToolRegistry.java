package com.rag.agent.service.tool;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ============================================================================
 * 工具注册表 ToolRegistry（契约 §5.7：@Component 自动注册）
 * ----------------------------------------------------------------------------
 * 职责：
 *   1. 启动时收集 Spring 容器中所有 {@link Tool} 实现 bean；
 *   2. 按名查找；
 *   3. 导出 OpenAI function calling 的 tools schema 数组（传给 ModelGateway）。
 *
 * 新增工具 = 新增一个 @Component 实现 Tool 接口，本类零改动。
 */
@Slf4j
@Component
public class ToolRegistry {

    /** 工具名 → 工具实例 */
    private final Map<String, Tool> tools = new LinkedHashMap<>();

    /**
     * Spring 构造注入：容器自动把所有 Tool bean 收进 List。
     *
     * @param toolBeans 全部工具实现
     */
    public ToolRegistry(List<Tool> toolBeans) {
        for (Tool t : toolBeans) {
            tools.put(t.name(), t);
        }
        log.info("[ToolRegistry] 注册工具: {}", tools.keySet());
    }

    /**
     * 按名查找工具。
     *
     * @param name 工具名
     * @return 工具实例（不存在为 empty）
     */
    public Optional<Tool> get(String name) {
        return Optional.ofNullable(tools.get(name));
    }

    /**
     * 全部工具。
     *
     * @return 工具列表
     */
    public List<Tool> all() {
        return new ArrayList<>(tools.values());
    }

    /**
     * 导出 OpenAI tools schema 数组（function calling 格式）。
     *
     * @return 形如 [{"type":"function","function":{"name":..,"description":..,"parameters":{..}}}]
     */
    public List<Map<String, Object>> definitions() {
        List<Map<String, Object>> out = new ArrayList<>(tools.size());
        for (Tool t : tools.values()) {
            Map<String, Object> function = new HashMap<>();
            function.put("name", t.name());
            function.put("description", t.description());
            // parameters 包装为标准 JSON Schema object
            Map<String, Object> params = new HashMap<>();
            params.put("type", "object");
            params.put("properties", t.parameters());
            function.put("parameters", params);

            Map<String, Object> def = new HashMap<>();
            def.put("type", "function");
            def.put("function", function);
            out.add(def);
        }
        return out;
    }
}
