package com.rag.common.dto.request;

import lombok.Data;

/**
 * 评测运行请求（契约 §6：POST /api/eval/run，body {testSet:"demo"}）。
 */
@Data
public class EvalRunRequest {

    /** 测试集名（演示固定 demo） */
    private String testSet;
}
