package com.rag.agent.toolkit.registry;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.config.ToolProperties;
import dev.langchain4j.agent.tool.Tool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * ============================================================================
 * 工具扫描器 ToolScanner（P11）
 * ----------------------------------------------------------------------------
 * 只做「发现 + 解析」：遍历 Spring 容器 Bean，解包 CGLIB 代理得到目标类，
 * 扫描 public 方法上的 {@code @Tool}，结合 {@code @RagTool} 生成 ToolDescriptor。
 *
 * 不重写 LangChain4j function call 解析逻辑；扫描结果交给 ToolRegistry 托管。
 * 包过滤来自 ai.agent.toolkit.scan-packages（逗号分隔前缀），避免误扫框架 Bean。
 * ============================================================================
 */
public class ToolScanner {

    private static final Logger log = LoggerFactory.getLogger(ToolScanner.class);

    /**
     * 扫描容器内全部工具。
     *
     * @param context    Spring 容器
     * @param properties 工具配置（取扫描包）
     * @return 工具描述符列表（按 Bean 名 + 方法名稳定排序）
     */
    public List<ToolDescriptor> scan(ApplicationContext context, ToolProperties properties) {
        List<ToolDescriptor> result = new ArrayList<>();
        String[] prefixes = properties.getScanPackages() == null
                ? new String[]{"com.rag"}
                : properties.getScanPackages().split(",");
        for (String beanName : context.getBeanDefinitionNames()) {
            Object bean;
            try {
                bean = context.getBean(beanName);
            } catch (Exception ex) {
                continue;
            }
            Class<?> target = AopUtils.getTargetClass(bean);
            if (!inPackages(target.getName(), prefixes)) {
                continue;
            }
            for (Method method : target.getDeclaredMethods()) {
                Tool tool = method.getAnnotation(Tool.class);
                if (tool == null || !Modifier.isPublic(method.getModifiers())) {
                    continue;
                }
                RagTool ragTool = method.getAnnotation(RagTool.class);
                try {
                    result.add(ToolDescriptor.of(bean, target, method, tool, ragTool, beanName));
                } catch (Exception ex) {
                    log.warn("[ToolRegistry] 工具解析失败 bean={} method={}: {}", beanName, method.getName(), ex.getMessage());
                }
            }
        }
        return result;
    }

    /**
     * 包前缀过滤。
     *
     * @param className 类名
     * @param prefixes  逗号分隔前缀
     * @return true = 在扫描范围
     */
    private boolean inPackages(String className, String[] prefixes) {
        for (String raw : prefixes) {
            String prefix = raw == null ? "" : raw.trim();
            if (!prefix.isEmpty() && className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
