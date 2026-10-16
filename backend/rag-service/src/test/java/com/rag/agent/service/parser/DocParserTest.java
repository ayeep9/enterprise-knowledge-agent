package com.rag.agent.service.parser;

import org.junit.jupiter.api.Test;

import java.io.FileInputStream;
import java.nio.file.Path;
import java.nio.file.Paths;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DocParser 单元测试（真实解析 sample-docs 下的 TXT 与手写最小合法 PDF）。
 * 运行目录为 backend/（maven surefire 默认 user.dir），样例文档位于 ../sample-docs/。
 * 不依赖任何在线服务，纯本地 Tika 解析。
 */
class DocParserTest {

    /** 样例文档目录（相对 backend 模块 basedir）。 */
    private Path sampleDir() {
        // maven test 工作目录 = backend/
        Path p = Paths.get("..", "sample-docs");
        if (!p.toFile().exists()) {
            // 兜底：从 backend/src/test 再退一层
            p = Paths.get("..", "..", "sample-docs");
        }
        return p;
    }

    @Test
    void parseTxt_employeeHandbook() throws Exception {
        DocParser parser = new DocParser();
        Path file = sampleDir().resolve("员工手册.txt");
        assertTrue(file.toFile().exists(), "样例 TXT 必须存在: " + file.toAbsolutePath());
        try (FileInputStream in = new FileInputStream(file.toFile())) {
            String text = parser.parseToString(in, file.getFileName().toString());
            // 契约指定可验证细节：考勤时间、弹性半小时、年假天数
            assertTrue(text.contains("9:00-18:00"), "应包含考勤时间");
            assertTrue(text.contains("弹性"), "应包含弹性工作制说明");
            assertTrue(text.contains("5 天起") || text.contains("年假"), "应包含年假规则");
            assertFalse(text.isBlank());
        }
    }

    @Test
    void parseTxt_opsManual() throws Exception {
        DocParser parser = new DocParser();
        Path file = sampleDir().resolve("运维规范.txt");
        assertTrue(file.toFile().exists(), "样例运维规范必须存在");
        try (FileInputStream in = new FileInputStream(file.toFile())) {
            String text = parser.parseToString(in, file.getFileName().toString());
            assertTrue(text.contains("周三") && text.contains("22:00"), "应包含发布窗口");
            assertTrue(text.contains("kubectl rollout undo"), "应包含回滚命令");
        }
    }

    /**
     * 手写最小合法 PDF：Tika(PDFBox) 必须能提取出英文文本。
     */
    @Test
    void parseMinimalPdf_extractsEnglishText() throws Exception {
        DocParser parser = new DocParser();
        Path file = sampleDir().resolve("Employee_Handbook.pdf");
        assertTrue(file.toFile().exists(), "手写最小 PDF 必须存在: " + file.toAbsolutePath());
        try (FileInputStream in = new FileInputStream(file.toFile())) {
            String text = parser.parseToString(in, file.getFileName().toString());
            assertFalse(text == null || text.isBlank(), "PDF 必须提取出文本");
            assertTrue(text.contains("Employee Handbook"), "PDF 应包含标题文本");
            assertTrue(text.contains("9:00-18:00"), "PDF 应包含考勤时间");
        }
    }
}
