package com.rag.agent.toolkit.invoke;

import com.rag.agent.toolkit.error.ToolErrorType;
import com.rag.agent.toolkit.error.ToolExecutionException;
import com.rag.agent.toolkit.registry.ToolDescriptor;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * ============================================================================
 * 工具入参校验器 ToolArgumentValidator（P11）
 * ----------------------------------------------------------------------------
 * 在工具方法执行前按 {@link ToolDescriptor.ParamRule} 校验：
 *   必填非空、字符串最大长度、正则整体匹配、数值上下界。
 * 失败抛 ToolExecutionException(INVALID_ARGUMENT)，由切面统一记录并回传模型。
 *
 * 说明：JSON → Java 的类型转换由 LangChain4j DefaultToolExecutor 完成，转换失败
 * （缺字段/类型不符）会以 IllegalArgumentException 形式抛出，由执行器映射为
 * INVALID_ARGUMENT，二者共同构成「Schema + 语义」双层校验。
 * ============================================================================
 */
public class ToolArgumentValidator {

    /**
     * 校验全部入参。
     *
     * @param descriptor 工具描述符
     * @param args       参数名 → 实参
     * @throws ToolExecutionException 校验失败（INVALID_ARGUMENT）
     */
    public void validate(ToolDescriptor descriptor, Map<String, Object> args) {
        for (String name : descriptor.paramNames()) {
            ToolDescriptor.ParamRule rule = descriptor.rule(name);
            Object value = args.get(name);
            if (rule == null) {
                continue;
            }
            if (value == null) {
                if (rule.required()) {
                    throw invalid(descriptor, "缺少必填参数 " + name);
                }
                continue;
            }
            if (value instanceof CharSequence cs) {
                checkText(descriptor, rule, cs.toString());
            } else if (value instanceof Number number) {
                checkNumber(descriptor, rule, number);
            }
        }
    }

    /**
     * 字符串规则校验。
     *
     * @param descriptor 工具
     * @param rule       参数规则
     * @param text       实参文本
     */
    private void checkText(ToolDescriptor descriptor, ToolDescriptor.ParamRule rule, String text) {
        if (text.isBlank()) {
            if (rule.required()) {
                throw invalid(descriptor, "参数 " + rule.name() + " 不能为空白");
            }
            return;
        }
        if (rule.maxLength() > 0 && text.length() > rule.maxLength()) {
            throw invalid(descriptor, "参数 " + rule.name() + " 长度超限（最大 " + rule.maxLength() + "）");
        }
        if (!rule.pattern().isBlank() && !Pattern.matches(rule.pattern(), text)) {
            String message = rule.message().isBlank()
                    ? "参数 " + rule.name() + " 格式非法（需匹配 " + rule.pattern() + "）"
                    : rule.message();
            throw invalid(descriptor, message);
        }
    }

    /**
     * 数值边界校验。
     *
     * @param descriptor 工具
     * @param rule       参数规则
     * @param number     实参数值
     */
    private void checkNumber(ToolDescriptor descriptor, ToolDescriptor.ParamRule rule, Number number) {
        double v = number.doubleValue();
        if (rule.min() != Long.MIN_VALUE && v < rule.min()) {
            throw invalid(descriptor, "参数 " + rule.name() + " 小于下界 " + rule.min());
        }
        if (rule.max() != Long.MAX_VALUE && v > rule.max()) {
            throw invalid(descriptor, "参数 " + rule.name() + " 大于上界 " + rule.max());
        }
    }

    /**
     * 构造标准校验异常。
     *
     * @param descriptor 工具
     * @param message    提示
     * @return 标准异常
     */
    private ToolExecutionException invalid(ToolDescriptor descriptor, String message) {
        return new ToolExecutionException(descriptor.name(), ToolErrorType.INVALID_ARGUMENT, message);
    }
}
