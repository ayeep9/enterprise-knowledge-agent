package com.rag.agent.service.doc;

import com.rag.agent.common.BizException;
import com.rag.agent.common.ErrorCode;
import com.rag.agent.config.UploadProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1 项2：UploadValidator 单元测试（真实 Tika 嗅探，mock MultipartFile）。
 * 覆盖：伪装扩展名 txt→.pdf 拒绝、空文件拒绝、超 50MB 拒绝、白名单外拒绝、合法 txt/pdf 通过。
 */
class UploadValidatorTest {

    /** 被测校验器（默认配置：pdf/txt/md/doc/docx，50MB） */
    private UploadValidator validator;

    @BeforeEach
    void setUp() {
        validator = new UploadValidator(new UploadProperties());
    }

    /** 构造一个最小合法 PDF（%PDF- 魔数开头，Tika 即可识别为 application/pdf） */
    private byte[] minimalPdf() {
        return ("%PDF-1.4\n1 0 obj\n<< /Type /Catalog >>\nendobj\ntrailer\n<< /Root 1 0 R >>\n%%EOF")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void validTextFile_passes() {
        byte[] content = "员工通过 OA 系统提交请假申请。".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile f = new MockMultipartFile("file", "员工手册.txt", "text/plain", content);
        byte[] out = validator.validate(f);
        assertArrayEquals(content, out);
    }

    @Test
    void validPdf_passes() {
        MockMultipartFile f = new MockMultipartFile("file", "handbook.pdf", "application/pdf", minimalPdf());
        byte[] out = validator.validate(f);
        assertTrue(out.length > 0);
    }

    @Test
    void txtContentRenamedToPdf_rejectedAsMismatch() {
        // 伪装扩展名：文本内容 + .pdf 后缀 → Tika 嗅出 text/* ≠ application/pdf
        MockMultipartFile f = new MockMultipartFile("file", "fake.pdf", "application/pdf",
                "这是一段纯文本，根本不是 PDF".getBytes(StandardCharsets.UTF_8));
        BizException e = assertThrows(BizException.class, () -> validator.validate(f));
        assertEquals(ErrorCode.FILE_TYPE_MISMATCH.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void emptyFile_rejected() {
        MockMultipartFile f = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);
        BizException e = assertThrows(BizException.class, () -> validator.validate(f));
        assertEquals(ErrorCode.FILE_EMPTY.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void oversizeFile_rejected() {
        // 临时把上限压到 10 字节
        UploadProperties small = new UploadProperties();
        small.setMaxFileSizeBytes(10);
        UploadValidator v = new UploadValidator(small);
        byte[] big = "这是超过十字节的一段中文文本".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile f = new MockMultipartFile("file", "big.txt", "text/plain", big);
        BizException e = assertThrows(BizException.class, () -> v.validate(f));
        assertEquals(ErrorCode.FILE_TOO_LARGE.getCode(), e.getErrorCode().getCode());
    }

    @Test
    void extensionNotWhitelisted_rejected() {
        MockMultipartFile f = new MockMultipartFile("file", "evil.exe", "application/octet-stream",
                "MZ".getBytes(StandardCharsets.UTF_8));
        BizException e = assertThrows(BizException.class, () -> validator.validate(f));
        assertEquals(ErrorCode.FILE_TYPE_NOT_ALLOWED.getCode(), e.getErrorCode().getCode());
    }
}
