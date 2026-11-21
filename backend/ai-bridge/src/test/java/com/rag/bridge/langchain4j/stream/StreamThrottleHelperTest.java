package com.rag.bridge.langchain4j.stream;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P15 门禁②：分片合并/最小间隔/关闭节流原样透传/flush 余量。
 */
class StreamThrottleHelperTest {

    @Test
    void throttleDisabledPassesEveryDelta() {
        StreamThrottleHelper helper = new StreamThrottleHelper(24, 40, false, 0L);
        assertThat(helper.offer("你", 0L)).containsExactly("你");
        assertThat(helper.offer("好", 1L)).containsExactly("好");
        assertThat(helper.buffered()).isZero();
        assertThat(helper.flush(2L)).isEmpty();
    }

    @Test
    void buffersUntilChunkSizeReached() {
        StreamThrottleHelper helper = new StreamThrottleHelper(4, 10_000, true, 0L);
        assertThat(helper.offer("ab", 0L)).isEmpty();
        assertThat(helper.offer("cd", 1L)).containsExactly("abcd");
        assertThat(helper.buffered()).isZero();
    }

    @Test
    void flushesWhenMinIntervalElapsed() {
        StreamThrottleHelper helper = new StreamThrottleHelper(10, 1000, true, 0L);
        assertThat(helper.offer("ab", 0L)).isEmpty();
        assertThat(helper.offer("cd", 500L)).isEmpty();
        assertThat(helper.offer("ef", 1200L)).containsExactly("abcdef");
        assertThat(helper.buffered()).isZero();
    }

    @Test
    void takesOnlyChunkSizePerOfferWhenDeltaLarge() {
        StreamThrottleHelper helper = new StreamThrottleHelper(4, 0, true, 0L);
        assertThat(helper.offer("abcdefgh", 0L)).containsExactly("abcd");
        assertThat(helper.buffered()).isEqualTo(4);
        assertThat(helper.flush(1L)).isEqualTo("efgh");
    }

    @Test
    void flushReturnsTailIgnoringInterval() {
        StreamThrottleHelper helper = new StreamThrottleHelper(10, 60_000, true, 0L);
        helper.offer("tail", 0L);
        assertThat(helper.flush(1L)).isEqualTo("tail");
        assertThat(helper.flush(2L)).isEmpty();
    }

    @Test
    void ignoresEmptyDelta() {
        StreamThrottleHelper helper = new StreamThrottleHelper(4, 0, true, 0L);
        assertThat(helper.offer(null, 0L)).isEqualTo(List.of());
        assertThat(helper.offer("", 0L)).isEqualTo(List.of());
        assertThat(helper.buffered()).isZero();
    }
}
