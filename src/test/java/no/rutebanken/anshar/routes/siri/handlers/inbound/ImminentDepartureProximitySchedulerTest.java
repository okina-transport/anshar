package no.rutebanken.anshar.routes.siri.handlers.inbound;

import com.hazelcast.map.IMap;
import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.data.MonitoredStopVisits;
import no.rutebanken.anshar.data.SiriObjectStorageKey;
import no.rutebanken.anshar.data.collections.ExtendedHazelcastService;
import no.rutebanken.anshar.integration.SpringBootBaseTest;
import no.rutebanken.anshar.util.StopMonitoringUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import uk.org.siri.siri21.MonitoredStopVisit;
import uk.org.siri.siri21.MonitoredStopVisitCancellation;

import java.time.ZonedDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static no.rutebanken.anshar.idTests.TestUtils.createMonitoredStopVisit;
import static no.rutebanken.anshar.idTests.TestUtils.createMonitoredStopVisitCancellation;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Feature flag enabled on AnsharConfiguration at runtime (no @TestPropertySource, to share the Spring context with
 * other tests). The scheduled job also sees the flag, but it uses the real clock : trigger times used here are at
 * least 30s in the future in real time, so it never picks them up. The job is triggered manually through updateAndNotify.
 */
class ImminentDepartureProximitySchedulerTest extends SpringBootBaseTest {

    private static final String DATASET = "IMMINENT";

    @Autowired
    private MonitoredStopVisits monitoredStopVisits;

    @Autowired
    private ImminentDepartureProximityScheduler scheduler;

    @Autowired
    private ExtendedHazelcastService hazelcastService;

    @Autowired
    private AnsharConfiguration configuration;

    @BeforeEach
    void init() {
        monitoredStopVisits.clearAll();
        setFeatureEnabled(true);
    }

    @AfterEach
    void tearDown() {
        setFeatureEnabled(false);
        monitoredStopVisits.clearAll();
    }

    private void setFeatureEnabled(boolean enabled) {
        configuration.setImminentDepartureProximityTextEnabled(enabled);
    }

    @Test
    void textIsSetWhenExpectedTimeBecomesImminentWithoutUpdate() {
        ZonedDateTime now = ZonedDateTime.now();
        MonitoredStopVisit visit = visit("STOP:1", "item-1", now.plusSeconds(90));
        monitoredStopVisits.addAll(DATASET, List.of(visit));

        // still more than 60s before expected time
        assertThat(monitoredStopVisits.applyImminentDepartureProximityText(now)).isEmpty();
        assertThat(StopMonitoringUtils.hasImminentDepartureProximityText(stored("STOP:1"))).isFalse();

        // 40s later : 50s before expected time
        Map<String, List<MonitoredStopVisit>> updated = monitoredStopVisits.applyImminentDepartureProximityText(now.plusSeconds(40));
        assertThat(updated).containsOnlyKeys(DATASET);
        assertThat(updated.get(DATASET)).hasSize(1);
        assertThat(StopMonitoringUtils.hasImminentDepartureProximityText(stored("STOP:1"))).isTrue();

        // already processed : not updated / notified twice
        assertThat(monitoredStopVisits.applyImminentDepartureProximityText(now.plusSeconds(45))).isEmpty();
    }

    @Test
    void schedulerNotifiesUpdatedVisits() {
        ZonedDateTime now = ZonedDateTime.now();
        monitoredStopVisits.addAll(DATASET, List.of(
                visit("STOP:2", "item-2", now.plusSeconds(90)),
                visit("STOP:3", "item-3", now.plusMinutes(10))));

        assertThat(scheduler.updateAndNotify(now.plusSeconds(40))).isEqualTo(1);
        assertThat(StopMonitoringUtils.hasImminentDepartureProximityText(stored("STOP:2"))).isTrue();
        assertThat(StopMonitoringUtils.hasImminentDepartureProximityText(stored("STOP:3"))).isFalse();
    }

    @Test
    void delayedVisitIsHandledWithNewExpectedTime() {
        ZonedDateTime now = ZonedDateTime.now();
        monitoredStopVisits.addAll(DATASET, List.of(visit("STOP:4", "item-4", now.plusSeconds(90))));

        // producer sends a delay : expected time moved 5 minutes later
        MonitoredStopVisit delayed = visit("STOP:4", "item-4", now.plusMinutes(5));
        delayed.setRecordedAtTime(now.plusSeconds(1));
        monitoredStopVisits.addAll(DATASET, List.of(delayed));

        assertThat(monitoredStopVisits.applyImminentDepartureProximityText(now.plusSeconds(40))).isEmpty();
        assertThat(StopMonitoringUtils.hasImminentDepartureProximityText(stored("STOP:4"))).isFalse();

        assertThat(monitoredStopVisits.applyImminentDepartureProximityText(now.plusSeconds(250))).containsOnlyKeys(DATASET);
        assertThat(StopMonitoringUtils.hasImminentDepartureProximityText(stored("STOP:4"))).isTrue();
    }

    @Test
    void cancelledVisitIsNotUpdated() {
        ZonedDateTime now = ZonedDateTime.now();
        monitoredStopVisits.addAll(DATASET, List.of(visit("STOP:5", "item-5", now.plusSeconds(90))));

        MonitoredStopVisitCancellation cancellation = createMonitoredStopVisitCancellation(now, "STOP:5", "item-5");
        monitoredStopVisits.cancelStopVsits(DATASET, List.of(cancellation));

        assertThat(monitoredStopVisits.applyImminentDepartureProximityText(now.plusSeconds(40))).isEmpty();
    }

    @Test
    void visitAlreadyWithTextIsNotWatched() {
        ZonedDateTime now = ZonedDateTime.now();
        MonitoredStopVisit visit = visit("STOP:6", "item-6", now.plusSeconds(30));
        StopMonitoringUtils.setImminentDepartureProximityText(visit, now);
        monitoredStopVisits.addAll(DATASET, List.of(visit));

        assertThat(monitoredStopVisits.applyImminentDepartureProximityText(now.plusSeconds(10))).isEmpty();
    }

    @Test
    void lockedVisitIsSkippedAndRetriedOnNextRun() throws Exception {
        ZonedDateTime now = ZonedDateTime.now();
        monitoredStopVisits.addAll(DATASET, List.of(visit("STOP:7", "item-7", now.plusSeconds(90))));
        IMap<SiriObjectStorageKey, MonitoredStopVisit> cache = hazelcastService.getMonitoredStopVisitsForDataset(DATASET);
        SiriObjectStorageKey key = cache.keySet().iterator().next();

        // another thread (e.g. an incoming update) holds the lock on the stop visit
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> {
            cache.lock(key);
            try {
                locked.countDown();
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                cache.unlock(key);
            }
        });
        assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();

        assertThat(monitoredStopVisits.applyImminentDepartureProximityText(now.plusSeconds(40))).isEmpty();
        assertThat(StopMonitoringUtils.hasImminentDepartureProximityText(stored("STOP:7"))).isFalse();

        release.countDown();
        holder.get(5, TimeUnit.SECONDS);

        // watch entry kept : processed on next run
        assertThat(monitoredStopVisits.applyImminentDepartureProximityText(now.plusSeconds(45))).containsOnlyKeys(DATASET);
        assertThat(StopMonitoringUtils.hasImminentDepartureProximityText(stored("STOP:7"))).isTrue();
    }

    @Test
    void writeOnLockedVisitWaitsForUnlock() throws Exception {
        ZonedDateTime now = ZonedDateTime.now();
        monitoredStopVisits.addAll(DATASET, List.of(visit("STOP:8", "item-8", now.plusSeconds(90))));
        IMap<SiriObjectStorageKey, MonitoredStopVisit> cache = hazelcastService.getMonitoredStopVisitsForDataset(DATASET);
        SiriObjectStorageKey key = cache.keySet().iterator().next();

        // the job holds the lock : an incoming update from another thread must wait
        cache.lock(key);
        CompletableFuture<Void> writer;
        try {
            MonitoredStopVisit newer = visit("STOP:8", "item-8", now.plusMinutes(5));
            newer.setRecordedAtTime(now.plusSeconds(1));
            writer = CompletableFuture.runAsync(() -> monitoredStopVisits.addAll(DATASET, List.of(newer)));
            Thread.sleep(500);
            assertThat(writer).isNotDone();
        } finally {
            cache.unlock(key);
        }
        writer.get(5, TimeUnit.SECONDS);
        assertThat(stored("STOP:8").getMonitoredVehicleJourney().getMonitoredCall().getExpectedArrivalTime())
                .isEqualTo(now.plusMinutes(5));
    }

    private MonitoredStopVisit visit(String stopRef, String itemIdentifier, ZonedDateTime expectedArrivalTime) {
        MonitoredStopVisit visit = createMonitoredStopVisit(ZonedDateTime.now(), stopRef, itemIdentifier);
        visit.getMonitoredVehicleJourney().getMonitoredCall().setExpectedArrivalTime(expectedArrivalTime);
        return visit;
    }

    private MonitoredStopVisit stored(String stopRef) {
        Collection<MonitoredStopVisit> all = monitoredStopVisits.getAll(DATASET);
        return all.stream()
                .filter(v -> stopRef.equals(v.getMonitoringRef().getValue()))
                .findFirst()
                .orElseThrow();
    }
}
