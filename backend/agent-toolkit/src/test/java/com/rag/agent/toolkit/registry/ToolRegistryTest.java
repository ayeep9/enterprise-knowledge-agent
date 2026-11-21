package com.rag.agent.toolkit.registry;

import com.rag.agent.toolkit.config.ToolProperties;
import com.rag.agent.toolkit.tools.DateCalcTool;
import com.rag.agent.toolkit.tools.DocumentMetaTool;
import com.rag.common.repository.DocumentRepository;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * ToolRegistry 单测：注解扫描、名冲突、单工具开关、总开关降级（P11 门禁①②）。
 */
class ToolRegistryTest {

    @Test
    void scansAnnotatedBeansAndBuildsLangChain4jToolMap() throws Exception {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("dateCalcTool", DateCalcTool.class);
            context.registerBean("documentMetaTool", DocumentMetaTool.class,
                    () -> new DocumentMetaTool(mock(DocumentRepository.class)));
            context.refresh();

            ToolProperties properties = new ToolProperties();
            ToolRegistry registry = new ToolRegistry(context, properties);

            assertThat(registry.rescan()).isEqualTo(2);
            assertThat(registry.size()).isEqualTo(2);
            assertThat(registry.find("daysBetween")).isPresent();
            assertThat(registry.find("queryDocument")).isPresent();

            Map<ToolSpecification, ToolExecutor> toolMap = registry.toolMap();
            assertThat(toolMap).hasSize(2);
            assertThat(toolMap.keySet()).extracting(ToolSpecification::name)
                    .containsExactlyInAnyOrder("daysBetween", "queryDocument");
            assertThat(registry.findByMethod(
                    DateCalcTool.class.getMethod("daysBetween", String.class, String.class))).isNotNull();
        }
    }

    @Test
    void singleToolSwitchHidesToolFromAgent() {
        try (GenericApplicationContext context = contextWithBothTools()) {
            ToolProperties properties = new ToolProperties();
            ToolRegistry registry = new ToolRegistry(context, properties);
            registry.rescan();
            assertThat(registry.visibleTools()).hasSize(2);

            ToolProperties.ToolConfig config = new ToolProperties.ToolConfig();
            config.setEnabled(false);
            properties.getTools().put("queryDocument", config);

            assertThat(registry.toolMap()).hasSize(1);
            assertThat(registry.toolMap().keySet()).extracting(ToolSpecification::name)
                    .containsExactly("daysBetween");
            assertThat(registry.visibleTools()).hasSize(1);
            // 仍可按名查询（运维排查），但不参与模型可见表
            assertThat(registry.find("queryDocument")).isPresent();
            assertThat(registry.snapshot()).containsEntry("registered", 2).containsEntry("visible", 1);
        }
    }

    @Test
    void masterSwitchDisablesAllToolsAndDegradesAgent() {
        try (GenericApplicationContext context = contextWithBothTools()) {
            ToolProperties properties = new ToolProperties();
            ToolRegistry registry = new ToolRegistry(context, properties);
            registry.rescan();
            assertThat(registry.toolMap()).hasSize(2);

            properties.setEnabled(false);

            assertThat(registry.enabled()).isFalse();
            assertThat(registry.visibleTools()).isEmpty();
            assertThat(registry.toolMap()).isEmpty();
            assertThat(registry.all()).hasSize(2);
        }
    }

    @Test
    void nameConflictKeepsFirstRegisteredTool() {
        try (GenericApplicationContext context = new GenericApplicationContext()) {
            context.registerBean("dateCalcTool", DateCalcTool.class);
            context.registerBean("dateCalcToolDuplicate", DateCalcTool.class);
            context.refresh();

            ToolRegistry registry = new ToolRegistry(context, new ToolProperties());

            assertThat(registry.rescan()).isEqualTo(1);
            assertThat(registry.find("daysBetween").orElseThrow().beanName()).isEqualTo("dateCalcTool");
        }
    }

    @Test
    void findByMethodReturnsNullForNonToolMethod() throws Exception {
        try (GenericApplicationContext context = contextWithBothTools()) {
            ToolRegistry registry = new ToolRegistry(context, new ToolProperties());
            registry.rescan();

            assertThat(registry.findByMethod(String.class.getMethod("length"))).isNull();
        }
    }

    private GenericApplicationContext contextWithBothTools() {
        GenericApplicationContext context = new GenericApplicationContext();
        context.registerBean("dateCalcTool", DateCalcTool.class);
        context.registerBean("documentMetaTool", DocumentMetaTool.class,
                () -> new DocumentMetaTool(mock(DocumentRepository.class)));
        context.refresh();
        return context;
    }
}
