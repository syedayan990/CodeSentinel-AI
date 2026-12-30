package io.github.syedayan990.codesentinel.indexing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.connection.RedisListCommands.Direction;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * IndexingQueue against a mocked StringRedisTemplate. No real Redis is used,
 * so the shared development queue is never touched.
 */
@ExtendWith(MockitoExtension.class)
class IndexingQueueTest {

    private static final String QUEUE = "test:index-queue";
    private static final String PROCESSING = QUEUE + ":processing";

    @Mock
    private StringRedisTemplate redis;

    @Mock
    private ListOperations<String, String> list;

    private IndexingQueue queue;

    @BeforeEach
    void setUp() {
        // Lenient: some paths (e.g. enqueueMissing of an empty list) must never touch Redis.
        lenient().when(redis.opsForList()).thenReturn(list);
        queue = new IndexingQueue(
                redis,
                new IndexingProperties(QUEUE, 500, 200_000, 64, 0)
        );
    }

    @Test
    void enqueueLeftPushesJobIdOntoMainQueue() {
        queue.enqueue(42L);

        verify(list).leftPush(QUEUE, "42");
    }

    @Test
    void takeMovesFromQueueToProcessingAndParsesId() {
        Duration timeout = Duration.ofSeconds(5);
        when(list.move(QUEUE, Direction.RIGHT, PROCESSING, Direction.LEFT, timeout))
                .thenReturn("42");

        assertThat(queue.take(timeout)).contains(42L);
        verify(list, never()).remove(anyString(), anyLong(), any());
    }

    @Test
    void takeReturnsEmptyOnTimeout() {
        Duration timeout = Duration.ofSeconds(5);
        when(list.move(QUEUE, Direction.RIGHT, PROCESSING, Direction.LEFT, timeout))
                .thenReturn(null);

        assertThat(queue.take(timeout)).isEmpty();
        verify(list, never()).remove(anyString(), anyLong(), any());
    }

    @Test
    void takeDiscardsMalformedPayloadFromProcessingList() {
        Duration timeout = Duration.ofSeconds(5);
        when(list.move(QUEUE, Direction.RIGHT, PROCESSING, Direction.LEFT, timeout))
                .thenReturn("not-a-number");
        when(list.remove(PROCESSING, 1, "not-a-number")).thenReturn(1L);

        assertThat(queue.take(timeout)).isEmpty();
        verify(list).remove(PROCESSING, 1, "not-a-number");
    }

    @Test
    void takeDiscardsOversizedPayloadWithControlCharacters() {
        // Exercises the log-preview path (truncation and control-char masking).
        String hostile = "\n\r\u0000" + "9".repeat(200) + "x";
        Duration timeout = Duration.ofSeconds(1);
        when(list.move(QUEUE, Direction.RIGHT, PROCESSING, Direction.LEFT, timeout))
                .thenReturn(hostile);

        assertThat(queue.take(timeout)).isEmpty();
        verify(list).remove(PROCESSING, 1, hostile);
    }

    @Test
    void takeTreatsWhitespacePaddedAndOverflowIdsAsMalformed() {
        Duration timeout = Duration.ofSeconds(1);
        when(list.move(QUEUE, Direction.RIGHT, PROCESSING, Direction.LEFT, timeout))
                .thenReturn(" 7", "99999999999999999999");

        assertThat(queue.take(timeout)).isEmpty();
        assertThat(queue.take(timeout)).isEmpty();
        verify(list).remove(PROCESSING, 1, " 7");
        verify(list).remove(PROCESSING, 1, "99999999999999999999");
    }

    @Test
    void ackRemovesOneOccurrenceFromProcessingList() {
        queue.ack(42L);

        verify(list).remove(PROCESSING, 1, "42");
        verify(list, never()).remove(QUEUE, 1, "42");
    }

    @Test
    void requeueInFlightMovesEverythingBackAndCounts() {
        when(list.move(PROCESSING, Direction.RIGHT, QUEUE, Direction.LEFT))
                .thenReturn("1", "2", null);

        assertThat(queue.requeueInFlight()).isEqualTo(2);
        verify(list, times(3)).move(PROCESSING, Direction.RIGHT, QUEUE, Direction.LEFT);
    }

    @Test
    void requeueInFlightReturnsZeroWhenProcessingIsEmpty() {
        when(list.move(PROCESSING, Direction.RIGHT, QUEUE, Direction.LEFT))
                .thenReturn(null);

        assertThat(queue.requeueInFlight()).isZero();
    }

    @Test
    void enqueueMissingWithNoIdsDoesNotTouchRedis() {
        assertThat(queue.enqueueMissing(List.of())).isZero();

        verify(redis, never()).opsForList();
        verifyNoInteractions(list);
    }

    @Test
    void enqueueMissingOnlyAddsIdsAbsentFromBothListsAndDeduplicates() {
        when(list.range(QUEUE, 0, -1)).thenReturn(List.of("1"));
        when(list.range(PROCESSING, 0, -1)).thenReturn(List.of("2"));

        int added = queue.enqueueMissing(List.of(1L, 2L, 3L, 3L, 4L));

        assertThat(added).isEqualTo(2);
        var order = inOrder(list);
        order.verify(list).leftPush(QUEUE, "3");
        order.verify(list).leftPush(QUEUE, "4");
        verify(list, never()).leftPush(QUEUE, "1");
        verify(list, never()).leftPush(QUEUE, "2");
        verify(list, times(2)).leftPush(anyString(), anyString());
    }

    @Test
    void enqueueMissingTreatsNullRangeAsEmpty() {
        when(list.range(QUEUE, 0, -1)).thenReturn(null);
        when(list.range(PROCESSING, 0, -1)).thenReturn(null);

        assertThat(queue.enqueueMissing(List.of(5L))).isEqualTo(1);
        verify(list).leftPush(QUEUE, "5");
    }
}
