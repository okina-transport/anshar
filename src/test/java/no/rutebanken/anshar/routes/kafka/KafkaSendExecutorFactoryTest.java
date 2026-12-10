package no.rutebanken.anshar.routes.kafka;

import no.rutebanken.anshar.metrics.PrometheusMetricsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class KafkaSendExecutorFactoryTest {

    private static final String TOPIC = "in_sm";

    private final PrometheusMetricsService metricsService = mock(PrometheusMetricsService.class);
    private KafkaSendExecutorFactory factory;

    @AfterEach
    void tearDown() {
        factory.shutdown();
    }

    @Test
    void fullPool_discardsMessageWithoutBlockingNorRunningInCallerThread() throws Exception {
        @SuppressWarnings("unchecked")
        ObjectProvider<PrometheusMetricsService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(metricsService);
        factory = new KafkaSendExecutorFactory(1, 1, provider);
        ExecutorService executor = factory.create(TOPIC);

        // simulates a send blocked by an unavailable broker
        CountDownLatch brokerDown = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        executor.submit(() -> {
            started.countDown();
            brokerDown.await();
            return null;
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        executor.submit(() -> { });  // fills the queue

        Thread caller = Thread.currentThread();
        AtomicBoolean ranInCaller = new AtomicBoolean();
        long start = System.nanoTime();
        assertDoesNotThrow(() -> executor.submit(() -> ranInCaller.set(Thread.currentThread() == caller)));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

        assertFalse(ranInCaller.get(), "A rejected KAFKA send must never run in the caller thread");
        assertTrue(elapsedMs < 1000, "Submitting to a full pool must not block, took " + elapsedMs + " ms");
        verify(metricsService).registerKafkaRecord(TOPIC, PrometheusMetricsService.KafkaStatus.DISCARDED);
        brokerDown.countDown();
    }
}
