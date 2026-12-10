package no.rutebanken.anshar.routes.kafka;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import no.rutebanken.anshar.metrics.PrometheusMetricsService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Creates the thread pools used by the KAFKA wireTaps.
 * <p>
 * When the KAFKA broker is down, each send blocks for up to {@code maxBlockMs}. With the default Camel thread pool
 * profile (rejection policy {@code CallerRuns}), a full pool makes the calling thread perform the send itself, so the
 * blocking propagates to the ProducerTemplate threads and then to the SIRI ingestion threads, freezing the application.
 * <p>
 * These pools are bounded and discard messages when full: KAFKA is a secondary export, losing messages while the
 * broker is unavailable is preferable to blocking the data ingestion.
 */
@Slf4j
@Component
public class KafkaSendExecutorFactory {

    private static final long DISCARD_LOG_INTERVAL_MS = 60_000;

    private final int poolSize;
    private final int queueSize;
    private final ObjectProvider<PrometheusMetricsService> metricsServiceProvider;
    private final List<ExecutorService> executors = new CopyOnWriteArrayList<>();

    public KafkaSendExecutorFactory(@Value("${anshar.kafka.send.pool.size:10}") int poolSize,
                                    @Value("${anshar.kafka.send.queue.size:1000}") int queueSize,
                                    ObjectProvider<PrometheusMetricsService> metricsServiceProvider) {
        this.poolSize = poolSize;
        this.queueSize = queueSize;
        this.metricsServiceProvider = metricsServiceProvider;
    }

    /**
     * Creates a bounded thread pool dedicated to sending messages to the given KAFKA topic.
     * Messages submitted while the pool and its queue are full are discarded (never run by the caller thread).
     */
    public ExecutorService create(String topic) {
        ThreadPoolExecutor executor = new ThreadPoolExecutor(poolSize, poolSize, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueSize), new KafkaSendThreadFactory(topic), new DiscardAndCountPolicy(topic));
        executor.allowCoreThreadTimeOut(true);
        executors.add(executor);
        return executor;
    }

    @PreDestroy
    public void shutdown() {
        executors.forEach(ExecutorService::shutdownNow);
    }

    private static final class KafkaSendThreadFactory implements ThreadFactory {
        private final String prefix;
        private final AtomicInteger counter = new AtomicInteger();

        private KafkaSendThreadFactory(String topic) {
            this.prefix = "kafka-send-" + topic + "-";
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, prefix + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }

    private final class DiscardAndCountPolicy implements RejectedExecutionHandler {
        private final String topic;
        private final AtomicLong discardedSinceLastLog = new AtomicLong();
        private final AtomicLong lastLogTime = new AtomicLong();

        private DiscardAndCountPolicy(String topic) {
            this.topic = topic;
        }

        @Override
        public void rejectedExecution(Runnable runnable, ThreadPoolExecutor executor) {
            long discarded = discardedSinceLastLog.incrementAndGet();
            PrometheusMetricsService metricsService = metricsServiceProvider.getIfAvailable();
            if (metricsService != null) {
                metricsService.registerKafkaRecord(topic, PrometheusMetricsService.KafkaStatus.DISCARDED);
            }
            long now = System.currentTimeMillis();
            long last = lastLogTime.get();
            if (now - last >= DISCARD_LOG_INTERVAL_MS && lastLogTime.compareAndSet(last, now)) {
                discardedSinceLastLog.addAndGet(-discarded);
                log.warn("KAFKA send pool for topic '{}' is full (broker down or too slow?): {} message(s) discarded since last warning",
                        topic, discarded);
            }
        }
    }
}
