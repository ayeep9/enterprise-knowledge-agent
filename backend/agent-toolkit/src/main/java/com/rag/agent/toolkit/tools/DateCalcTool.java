package com.rag.agent.toolkit.tools;

import com.rag.agent.toolkit.annotation.RagTool;
import com.rag.agent.toolkit.annotation.RagToolParam;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;

/**
 * ============================================================================
 * 示例工具 2：日期计算 DateCalcTool（P11）
 * ----------------------------------------------------------------------------
 * 演示「参数正则校验 + 纯计算工具（无权限要求）」：
 *   - 入参格式由 {@code @RagToolParam(pattern=...)} 在切面中校验，
 *     非法格式直接拦截为 INVALID_ARGUMENT（模型收到错误 JSON 后自行改参）；
 *   - 该工具不声明 permission，任何登录用户可用，默认限流阈值（60 次/分钟）。
 * ============================================================================
 */
@Component
public class DateCalcTool {

    /**
     * 计算两个日期相差天数（后 - 前）。
     *
     * @param startDate 起始日期 yyyy-MM-dd
     * @param endDate   结束日期 yyyy-MM-dd
     * @return JSON：start/end/days
     */
    @Tool("计算两个日期相差的天数，入参格式必须是 yyyy-MM-dd")
    @RagTool(rateLimitPerMinute = 60)
    public String daysBetween(@P("起始日期 yyyy-MM-dd") @RagToolParam(
                                      pattern = "\\d{4}-\\d{2}-\\d{2}",
                                      message = "日期格式必须为 yyyy-MM-dd") String startDate,
                              @P("结束日期 yyyy-MM-dd") @RagToolParam(
                                      pattern = "\\d{4}-\\d{2}-\\d{2}",
                                      message = "日期格式必须为 yyyy-MM-dd") String endDate) {
        try {
            LocalDate start = LocalDate.parse(startDate);
            LocalDate end = LocalDate.parse(endDate);
            long days = ChronoUnit.DAYS.between(start, end);
            return "{\"start\":\"" + start + "\",\"end\":\"" + end + "\",\"days\":" + days + "}";
        } catch (DateTimeParseException ex) {
            return "{\"error\":\"日期解析失败，请使用 yyyy-MM-dd 格式\"}";
        }
    }
}
