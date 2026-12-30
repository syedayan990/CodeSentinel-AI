//
//package io.github.syedayan990.codesentinel.indexing;
//
//import org.springframework.data.redis.connection.RedisListCommands;
//import org.springframework.data.redis.core.StringRedisTemplate;
//import org.springframework.stereotype.Component;
//
//import java.time.Duration;
//import java.util.Optional;
//
//@Component
//public class IndexingQueue {
//
//    private final StringRedisTemplate redis;
//    private final String queueKey;
//    private final String processingKey;
//
//    public IndexingQueue(StringRedisTemplate redis, IndexingProperties props) {
//        this.redis = redis;
//        this.queueKey = props.queueKey();
//        this.processingKey = props.queueKey() + ":processing";
//    }
//
//    public void enqueue(Long jobId) {
//        redis.opsForList().leftPush(queueKey, jobId.toString());
//    }
//
//    public Optional<Long> take(Duration timeout) {
//        String value = redis.opsForList().move(
//                queueKey,
//                RedisListCommands.Direction.RIGHT,
//                processingKey,
//                RedisListCommands.Direction.LEFT,
//                timeout
//        );
//
//        return Optional.ofNullable(value).map(Long::valueOf);
//    }
//
//    public void ack(Long jobId) {
//        redis.opsForList().remove(
//                processingKey,
//                1,
//                jobId.toString()
//        );
//    }
//
//    public int requeueInFlight() {
//        int count = 0;
//
//        while (redis.opsForList().move(
//                processingKey,
//                RedisListCommands.Direction.RIGHT,
//                queueKey,
//                RedisListCommands.Direction.LEFT
//        ) != null) {
//            count++;
//        }
//
//        return count;
//    }
//}

package io.github.syedayan990.codesentinel.indexing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisListCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Component
public class IndexingQueue {

    private static final Logger log =
            LoggerFactory.getLogger(IndexingQueue.class);

    private static final int MAX_LOGGED_PAYLOAD_CHARS = 64;

    private final StringRedisTemplate redis;
    private final String queueKey;
    private final String processingKey;

    public IndexingQueue(StringRedisTemplate redis, IndexingProperties props) {
        this.redis = redis;
        this.queueKey = props.queueKey();
        this.processingKey = props.queueKey() + ":processing";
    }

    public void enqueue(Long jobId) {
        redis.opsForList().leftPush(queueKey, jobId.toString());
    }

    public Optional<Long> take(Duration timeout) {

        String value = redis.opsForList().move(
                queueKey,
                RedisListCommands.Direction.RIGHT,
                processingKey,
                RedisListCommands.Direction.LEFT,
                timeout
        );

        if (value == null) {
            return Optional.empty();
        }

        try {
            return Optional.of(Long.valueOf(value));

        } catch (NumberFormatException e) {

            Long removed = redis.opsForList().remove(
                    processingKey,
                    1,
                    value
            );

            log.warn(
                    "Discarded malformed indexing queue payload '{}' (length={}, removedFromProcessing={})",
                    preview(value),
                    value.length(),
                    removed
            );

            return Optional.empty();
        }
    }

    public void ack(Long jobId) {
        redis.opsForList().remove(
                processingKey,
                1,
                jobId.toString()
        );
    }

    public int requeueInFlight() {

        int count = 0;

        while (redis.opsForList().move(
                processingKey,
                RedisListCommands.Direction.RIGHT,
                queueKey,
                RedisListCommands.Direction.LEFT
        ) != null) {

            count++;
        }

        return count;
    }

    /**
     * Re-enqueues job IDs that are absent from BOTH
     * the main queue and the processing list.
     */
    public int enqueueMissing(Collection<Long> jobIds) {

        if (jobIds.isEmpty()) {
            return 0;
        }

        Set<String> present = new HashSet<>(range(queueKey));

        present.addAll(range(processingKey));

        int added = 0;

        for (Long id : jobIds) {

            if (present.add(id.toString())) {

                enqueue(id);
                added++;
            }
        }

        return added;
    }

    private List<String> range(String key) {

        List<String> values = redis.opsForList().range(key, 0, -1);

        return values == null ? List.of() : values;
    }

    private static String preview(String value) {

        String safe = value.replaceAll("\\p{Cntrl}", "?");

        return safe.length() <= MAX_LOGGED_PAYLOAD_CHARS
                ? safe
                : safe.substring(0, MAX_LOGGED_PAYLOAD_CHARS - 3) + "...";
    }
}
