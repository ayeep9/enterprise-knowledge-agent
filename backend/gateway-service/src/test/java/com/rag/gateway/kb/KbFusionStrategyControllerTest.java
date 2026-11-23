package com.rag.gateway.kb;

import com.rag.common.ApiResponse;
import com.rag.common.BizException;
import com.rag.common.ErrorCode;
import com.rag.common.context.UserContext;
import com.rag.kb.space.rbac.KbRbacService;
import com.rag.rag.retrieve.strategy.FusionAuditSink;
import com.rag.rag.retrieve.strategy.FusionParam;
import com.rag.rag.retrieve.strategy.LinearWeightFusionStrategy;
import com.rag.rag.retrieve.strategy.RawScoreFusionStrategy;
import com.rag.rag.retrieve.strategy.RetrievalFusionSettings;
import com.rag.rag.retrieve.strategy.RetrievalFusionStrategyFactory;
import com.rag.rag.retrieve.strategy.RrfFusionStrategy;
import com.rag.rag.retrieve.strategy.config.RetrievalFusionProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.env.MockEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 融合策略管理接口单测（P21 交付物 7）：读接口、权限、非法策略、切换申请与审计。
 */
class KbFusionStrategyControllerTest {

    private MockEnvironment env;

    private RetrievalFusionProperties properties;

    private KbRbacService rbac;

    private final List<String[]> audits = new ArrayList<>();

    private FusionAuditSink sink;

    private static ObjectProvider<RetrievalFusionStrategyFactory> factoryProvider(
            RetrievalFusionStrategyFactory factory) {
        return new ObjectProvider<>() {
            @Override
            public RetrievalFusionStrategyFactory getObject(Object... args) {
                return factory;
            }

            @Override
            public RetrievalFusionStrategyFactory getIfAvailable() {
                return factory;
            }

            @Override
            public RetrievalFusionStrategyFactory getIfUnique() {
                return factory;
            }

            @Override
            public RetrievalFusionStrategyFactory getObject() {
                return factory;
            }
        };
    }

    private static ObjectProvider<FusionAuditSink> sinkProvider(FusionAuditSink sink) {
        return new ObjectProvider<>() {
            @Override
            public FusionAuditSink getObject(Object... args) {
                return sink;
            }

            @Override
            public FusionAuditSink getIfAvailable() {
                return sink;
            }

            @Override
            public FusionAuditSink getIfUnique() {
                return sink;
            }

            @Override
            public FusionAuditSink getObject() {
                return sink;
            }
        };
    }

    private KbFusionStrategyController controller(boolean spiEnabled) {
        RetrievalFusionStrategyFactory factory = spiEnabled
                ? new RetrievalFusionStrategyFactory(List.of(new RrfFusionStrategy(),
                new LinearWeightFusionStrategy(), new RawScoreFusionStrategy()),
                new RetrievalFusionSettings(env, properties), null)
                : null;
        return new KbFusionStrategyController(factoryProvider(factory), properties, rbac,
                sinkProvider(sink));
    }

    @BeforeEach
    void setUp() {
        env = new MockEnvironment();
        properties = new RetrievalFusionProperties();
        rbac = mock(KbRbacService.class);
        sink = (event, oldSig, newSig, param) -> audits.add(new String[]{event, oldSig, newSig});
        UserContext.set("alice");
    }

    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    @Test
    @DisplayName("GET /list 返回三策略、灰度列表、别名表与当前参数")
    @SuppressWarnings("unchecked")
    void listReturnsStrategies() {
        ApiResponse<Map<String, Object>> resp = controller(true).list();
        assertEquals(0, resp.getCode());
        Map<String, Object> data = resp.getData();
        assertEquals(true, data.get("spiEnabled"));
        assertEquals(List.of("linear-weight", "raw", "rrf"),
                new ArrayList<>((java.util.Collection<?>) data.get("available")));
        assertEquals(List.of("linear-weight", "raw", "rrf"), data.get("enabled"));
        assertNotNull(data.get("aliases"));
        assertNotNull(data.get("current"));
    }

    @Test
    @DisplayName("GET /list 在 SPI 关闭时降级返回空列表")
    void listDegradesWhenSpiDisabled() {
        ApiResponse<Map<String, Object>> resp = controller(false).list();
        assertEquals(0, resp.getCode());
        assertEquals(false, resp.getData().get("spiEnabled"));
        assertTrue(((java.util.Collection<?>) resp.getData().get("available")).isEmpty());
    }

    @Test
    @DisplayName("GET /current 暴露基线公式、签名与支持判定")
    void currentExposesSignature() {
        ApiResponse<Map<String, Object>> resp = controller(true).current();
        assertEquals(0, resp.getCode());
        Map<String, Object> data = resp.getData();
        assertEquals(true, data.get("spiEnabled"));
        assertTrue(((String) data.get("baseline")).contains("1/(k+rank)"));
        assertEquals(12, ((String) data.get("signature")).length());
        assertEquals(true, data.get("supported"));
        Map<String, Object> current = (Map<String, Object>) data.get("current");
        assertEquals("rrf", current.get("strategy"));
        assertEquals(60, current.get("rrfK"));
    }

    @Test
    @DisplayName("POST /switch 非平台管理员 → 403")
    void switchRequiresPlatformAdmin() {
        when(rbac.isPlatformAdmin(anyString())).thenReturn(false);
        BizException ex = assertThrows(BizException.class,
                () -> controller(true).switchStrategy("linear-weight", "test"));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        assertTrue(ex.getMessage().contains("平台管理员"));
    }

    @Test
    @DisplayName("POST /switch 未知策略 → 400，且不写审计")
    void switchUnknownStrategyRejected() {
        when(rbac.isPlatformAdmin(anyString())).thenReturn(true);
        BizException ex = assertThrows(BizException.class,
                () -> controller(true).switchStrategy("no-such", "test"));
        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        assertTrue(ex.getMessage().contains("未知融合策略"));
        assertTrue(audits.isEmpty());
    }

    @Test
    @DisplayName("POST /switch 合法策略 → 返回下发指引并写 SWITCH_REQUESTED 审计")
    @SuppressWarnings("unchecked")
    void switchWritesAuditAndReturnsNacosKey() {
        when(rbac.isPlatformAdmin(anyString())).thenReturn(true);
        ResponseEntity<ApiResponse<Map<String, Object>>> resp =
                controller(true).switchStrategy("weighted", "压测对比");
        assertEquals(HttpStatus.OK, resp.getStatusCode());
        Map<String, Object> data = resp.getBody().getData();
        assertEquals("weighted", data.get("requested"));
        assertEquals("linear-weight", data.get("canonical"));
        assertEquals(false, data.get("applied"));
        assertEquals(RetrievalFusionSettings.KEY_NAME, data.get("nacosKey"));
        assertEquals("linear-weight", data.get("nacosValue"));
        assertNotNull(data.get("targetSignature"));

        assertEquals(1, audits.size());
        assertEquals("SWITCH_REQUESTED", audits.get(0)[0]);
    }

    @Test
    @DisplayName("SPI 未装配时 /switch → 503（降级不报错）")
    void switchUnavailableWhenSpiDisabled() {
        ResponseEntity<ApiResponse<Map<String, Object>>> resp =
                controller(false).switchStrategy("rrf", "test");
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, resp.getStatusCode());
        assertEquals(ErrorCode.INTERNAL_ERROR.getCode(), resp.getBody().getCode());
    }

    @Test
    @DisplayName("策略被灰度禁用 → 403 并提示 enabled-strategies")
    void switchDisabledStrategyRejected() {
        when(rbac.isPlatformAdmin(anyString())).thenReturn(true);
        env.setProperty(RetrievalFusionSettings.KEY_ENABLED, "rrf");
        BizException ex = assertThrows(BizException.class,
                () -> controller(true).switchStrategy("raw", "test"));
        assertEquals(ErrorCode.FORBIDDEN, ex.getErrorCode());
        assertTrue(ex.getMessage().contains("灰度禁用"));
    }

    @Test
    @DisplayName("FusionParam 模型自检：默认启用全部、签名稳定")
    void fusionParamContract() {
        FusionParam p = new FusionParam("rrf", 60, 0.5d, 0.5d, true, List.of());
        assertTrue(p.enabled("raw"));
        assertEquals(p.signature(), new FusionParam("rrf", 60, 0.5d, 0.5d, true, List.of()).signature());
    }
}
