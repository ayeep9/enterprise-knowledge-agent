package com.rag.agent.toolkit.registry;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.annotation.RagToolParam;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ============================================================================
 * 工具元信息 ToolDescriptor（P11）
 * ----------------------------------------------------------------------------
 * 由 {@link ToolScanner} 在启动期从 {@code @Tool} + {@code @RagTool} 方法解析而来，
 * 固化：工具名、描述、JSON Schema、目标 Bean/Method、权限标识、限流 key/阈值、
 * 白名单、脱敏字段、参数校验规则。
 *
 * 不可变对象；运行期可变的是「是否启用/限流阈值/白名单」，从 ToolProperties 实时读取。
 * ============================================================================
 */
public final class ToolDescriptor {

    private final String name;

    private final String description;

    private final String beanName;

    private final Object bean;

    private final Method method;

    private final ToolSpecification specification;

    private final String permission;

    private final String rateLimitKey;

    private final int rateLimitPerMinute;

    private final List<String> allowedUsers;

    private final List<String> redactFields;

    private final List<String> paramNames;

    private final Map<String, ParamRule> paramRules;

    private final boolean annotationEnabled;

    private ToolDescriptor(Builder b) {
        this.name = b.name;
        this.description = b.description;
        this.beanName = b.beanName;
        this.bean = b.bean;
        this.method = b.method;
        this.specification = b.specification;
        this.permission = b.permission;
        this.rateLimitKey = b.rateLimitKey;
        this.rateLimitPerMinute = b.rateLimitPerMinute;
        this.allowedUsers = List.copyOf(b.allowedUsers);
        this.redactFields = List.copyOf(b.redactFields);
        this.paramNames = List.copyOf(b.paramNames);
        this.paramRules = Map.copyOf(b.paramRules);
        this.annotationEnabled = b.annotationEnabled;
    }

    /**
     * 从注解方法构建描述符。
     *
     * @param bean        Spring Bean（可能是 AOP 代理）
     * @param targetClass 目标类（代理已解包）
     * @param method      目标方法
     * @param tool        LangChain4j 原生注解
     * @param ragTool     扩展注解（可空）
     * @param beanName    Bean 名
     * @return 描述符
     */
    public static ToolDescriptor of(Object bean, Class<?> targetClass, Method method,
                                    Tool tool, RagTool ragTool, String beanName) {
        String name = firstNonBlank(ragTool == null ? null : ragTool.name(),
                tool.name(), method.getName());
        String description = firstNonBlank(tool.value() == null ? null : String.join(" ", tool.value()),
                ragTool == null ? null : ragTool.description(), name);

        List<String> paramNames = new ArrayList<>();
        List<String> required = new ArrayList<>();
        Map<String, ParamRule> rules = new LinkedHashMap<>();
        JsonObjectSchema.Builder schema = JsonObjectSchema.builder();
        for (Parameter p : method.getParameters()) {
            String pname = p.getName();
            P pAnn = p.getAnnotation(P.class);
            RagToolParam rule = p.getAnnotation(RagToolParam.class);
            String pdesc = pAnn == null ? "" : pAnn.value();
            schema.addProperty(pname, schemaFor(p.getType(), pdesc));
            if (pAnn == null || pAnn.required()) {
                required.add(pname);
            }
            paramNames.add(pname);
            rules.put(pname, new ParamRule(pname,
                    pAnn == null || pAnn.required(),
                    rule == null ? "" : rule.pattern(),
                    rule == null ? Long.MIN_VALUE : rule.min(),
                    rule == null ? Long.MAX_VALUE : rule.max(),
                    rule == null ? -1 : rule.maxLength(),
                    rule == null ? "" : rule.message()));
        }
        schema.required(required).additionalProperties(false);

        ToolSpecification spec = ToolSpecification.builder()
                .name(name)
                .description(description)
                .parameters(schema.build())
                .build();
        return new Builder()
                .name(name)
                .description(description)
                .beanName(beanName)
                .bean(bean)
                .method(method)
                .specification(spec)
                .permission(ragTool == null ? "" : ragTool.permission())
                .rateLimitKey(ragTool == null || ragTool.rateLimitKey().isBlank() ? name : ragTool.rateLimitKey())
                .rateLimitPerMinute(ragTool == null ? -1 : ragTool.rateLimitPerMinute())
                .allowedUsers(ragTool == null ? List.of() : Arrays.asList(ragTool.allowedUsers()))
                .redactFields(ragTool == null ? List.of() : Arrays.asList(ragTool.redactFields()))
                .annotationEnabled(ragTool == null || ragTool.enabled())
                .paramNames(paramNames)
                .paramRules(rules)
                .build();
    }

    /**
     * 原子类型 → JSON Schema。
     *
     * @param type Java 类型
     * @param desc 参数描述
     * @return Schema 元素
     */
    private static JsonSchemaElement schemaFor(Class<?> type, String desc) {
        if (type == int.class || type == Integer.class || type == long.class || type == Long.class
                || type == short.class || type == Short.class) {
            return JsonIntegerSchema.builder().description(desc).build();
        }
        if (type == double.class || type == Double.class || type == float.class || type == Float.class) {
            return JsonNumberSchema.builder().description(desc).build();
        }
        if (type == boolean.class || type == Boolean.class) {
            return JsonBooleanSchema.builder().description(desc).build();
        }
        return JsonStringSchema.builder().description(desc).build();
    }

    /**
     * 取第一个非空白字符串。
     *
     * @param values 候选
     * @return 非空白值（全空返回空串）
     */
    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    /** 工具名（全局唯一）。 */
    public String name() {
        return name;
    }

    /** 工具描述（供模型选择工具）。 */
    public String description() {
        return description;
    }

    /** 所属 Bean 名。 */
    public String beanName() {
        return beanName;
    }

    /** 目标 Bean（可能是 CGLIB 代理，调用即经过切面）。 */
    public Object bean() {
        return bean;
    }

    /** 目标方法。 */
    public Method method() {
        return method;
    }

    /** LangChain4j 标准工具声明。 */
    public ToolSpecification specification() {
        return specification;
    }

    /** 逻辑权限标识（空 = 不校验）。 */
    public String permission() {
        return permission;
    }

    /** 限流 key。 */
    public String rateLimitKey() {
        return rateLimitKey;
    }

    /** 注解级限流阈值（&lt;=0 = 用全局默认）。 */
    public int rateLimitPerMinute() {
        return rateLimitPerMinute;
    }

    /** 注解级白名单。 */
    public List<String> allowedUsers() {
        return allowedUsers;
    }

    /** 注解级脱敏字段。 */
    public List<String> redactFields() {
        return redactFields;
    }

    /** 参数名顺序（与反射入参位置一致）。 */
    public List<String> paramNames() {
        return paramNames;
    }

    /** 单参数校验规则。 */
    public ParamRule rule(String paramName) {
        return paramRules.get(paramName);
    }

    /** 注解级启用状态。 */
    public boolean annotationEnabled() {
        return annotationEnabled;
    }

    /** 方法签名（用于切面反查描述符）。 */
    public String signature() {
        StringBuilder sb = new StringBuilder(method.getName()).append('(');
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(types[i].getName());
        }
        return sb.append(')').toString();
    }

    /**
     * 按方法反查签名。
     *
     * @param m 方法
     * @return 签名文本
     */
    public static String signatureOf(Method m) {
        StringBuilder sb = new StringBuilder(m.getName()).append('(');
        Class<?>[] types = m.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(types[i].getName());
        }
        return sb.append(')').toString();
    }

    /** 单参数校验规则（不可变）。 */
    public record ParamRule(String name, boolean required, String pattern, long min, long max,
                            int maxLength, String message) {
    }

    /** Builder（仅本类使用）。 */
    private static final class Builder {

        private String name;
        private String description;
        private String beanName;
        private Object bean;
        private Method method;
        private ToolSpecification specification;
        private String permission;
        private String rateLimitKey;
        private int rateLimitPerMinute;
        private List<String> allowedUsers;
        private List<String> redactFields;
        private List<String> paramNames;
        private Map<String, ParamRule> paramRules;
        private boolean annotationEnabled;

        private Builder name(String v) {
            this.name = v;
            return this;
        }

        private Builder description(String v) {
            this.description = v;
            return this;
        }

        private Builder beanName(String v) {
            this.beanName = v;
            return this;
        }

        private Builder bean(Object v) {
            this.bean = v;
            return this;
        }

        private Builder method(Method v) {
            this.method = v;
            return this;
        }

        private Builder specification(ToolSpecification v) {
            this.specification = v;
            return this;
        }

        private Builder permission(String v) {
            this.permission = v;
            return this;
        }

        private Builder rateLimitKey(String v) {
            this.rateLimitKey = v;
            return this;
        }

        private Builder rateLimitPerMinute(int v) {
            this.rateLimitPerMinute = v;
            return this;
        }

        private Builder allowedUsers(List<String> v) {
            this.allowedUsers = v;
            return this;
        }

        private Builder redactFields(List<String> v) {
            this.redactFields = v;
            return this;
        }

        private Builder paramNames(List<String> v) {
            this.paramNames = v;
            return this;
        }

        private Builder paramRules(Map<String, ParamRule> v) {
            this.paramRules = v;
            return this;
        }

        private Builder annotationEnabled(boolean v) {
            this.annotationEnabled = v;
            return this;
        }

        private ToolDescriptor build() {
            return new ToolDescriptor(this);
        }
    }
}
