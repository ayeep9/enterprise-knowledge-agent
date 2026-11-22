package com.rag.kb.space.config;

import com.rag.kb.config.KbSpaceProperties;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 空间配置默认值与边界单测（P19）。
 */
class KbSpacePropertiesTest {

    @Test
    void defaultsMatchContract() {
        KbSpaceProperties props = new KbSpaceProperties();
        assertTrue(props.isEnabled());
        assertTrue(props.isRbacEnabled());
        assertTrue(props.isQuotaEnabled());
        assertTrue(props.isAuditEnabled());
        assertTrue(props.isReadAllowedWhenDisabled());
        assertFalse(props.isAllowQueueWhenExceeded());
        assertEquals(1000, props.effectiveDefaultMaxDocuments());
        assertEquals(100000, props.effectiveDefaultMaxChunks());
        assertEquals(1073741824L, props.effectiveDefaultMaxStorageBytes());
    }

    @Test
    void disabledByConfigIgnoresCaseAndBlank() {
        KbSpaceProperties props = new KbSpaceProperties();
        props.setDisabledSpaces(java.util.List.of("KB-Alice", "kb-bob"));
        assertTrue(props.disabledByConfig("kb-alice"));
        assertTrue(props.disabledByConfig("KB-BOB"));
        assertFalse(props.disabledByConfig("kb-carol"));
        assertFalse(props.disabledByConfig(null));
        assertFalse(props.disabledByConfig(" "));
    }

    @Test
    void negativeDefaultsAreClampedToListedSentinels() {
        KbSpaceProperties props = new KbSpaceProperties();
        props.setDefaultMaxDocuments(-5);
        props.setDefaultMaxChunks(-1);
        props.setDefaultMaxStorageBytes(-100L);
        assertEquals(0, props.effectiveDefaultMaxDocuments());
        assertEquals(0, props.effectiveDefaultMaxChunks());
        assertEquals(0L, props.effectiveDefaultMaxStorageBytes());
    }

    @Test
    void maxPageSizeIsClampedTo1AtLeast() {
        KbSpaceProperties props = new KbSpaceProperties();
        props.setMaxPageSize(0);
        assertEquals(1, props.effectiveMaxPageSize());
        props.setMaxPageSize(1000);
        assertEquals(500, props.effectiveMaxPageSize());
        props.setMaxPageSize(50);
        assertEquals(50, props.effectiveMaxPageSize());
    }
}
