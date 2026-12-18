package no.rutebanken.anshar.data;

import no.rutebanken.anshar.integration.SpringBootBaseTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import uk.org.siri.siri21.FramedVehicleJourneyRefStructure;
import uk.org.siri.siri21.LineRef;
import uk.org.siri.siri21.MonitoredCallStructure;
import uk.org.siri.siri21.MonitoredStopVisit;
import uk.org.siri.siri21.MonitoredVehicleJourneyStructure;
import uk.org.siri.siri21.MonitoringRefStructure;

import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

/**
 * Theoretical (monitored=false) / real-time (monitored=true) visits sharing the same item identifier in the SM store:
 * real time wins, both ways.
 */
class ThRealtimeMergeTest extends SpringBootBaseTest {

    private static final String DATASET = "MERGE";
    private static final String ITEM_IDENTIFIER = "1_10_20261218_120000";

    @Autowired
    private MonitoredStopVisits monitoredStopVisits;

    @BeforeEach
    void init() {
        monitoredStopVisits.clearAll();
    }

    @Test
    void realtimeReplacesTheoreticalVisit() {
        ZonedDateTime aimed = tomorrowNoon();
        monitoredStopVisits.addAll(DATASET, List.of(visit(aimed, false)));

        monitoredStopVisits.addAll(DATASET, List.of(visit(aimed.plusMinutes(3), true)));

        assertThat(monitoredStopVisits.getAll(DATASET))
                .extracting(visit -> visit.getMonitoredVehicleJourney().isMonitored())
                .containsExactly(true);
    }

    @Test
    void theoreticalVisitDoesNotReplaceRealtime() {
        ZonedDateTime aimed = tomorrowNoon();
        monitoredStopVisits.addAll(DATASET, List.of(visit(aimed, true)));

        monitoredStopVisits.addAll(DATASET, List.of(visit(aimed.plusMinutes(5), false)));

        assertThat(monitoredStopVisits.getAll(DATASET))
                .extracting(visit -> visit.getMonitoredVehicleJourney().isMonitored(),
                        visit -> visit.getMonitoredVehicleJourney().getMonitoredCall().getAimedArrivalTime().toInstant())
                .containsExactly(tuple(true, aimed.toInstant()));
    }

    @Test
    void theoreticalVisitReplacesTheoretical() {
        ZonedDateTime aimed = tomorrowNoon();
        monitoredStopVisits.addAll(DATASET, List.of(visit(aimed, false)));

        monitoredStopVisits.addAll(DATASET, List.of(visit(aimed.plusMinutes(5), false)));

        assertThat(monitoredStopVisits.getAll(DATASET))
                .extracting(visit -> visit.getMonitoredVehicleJourney().getMonitoredCall().getAimedArrivalTime().toInstant())
                .containsExactly(aimed.plusMinutes(5).toInstant());
    }

    private static ZonedDateTime tomorrowNoon() {
        return ZonedDateTime.now().plusDays(1).withHour(12).truncatedTo(ChronoUnit.HOURS);
    }

    private static MonitoredStopVisit visit(ZonedDateTime aimed, boolean monitored) {
        MonitoredStopVisit visit = new MonitoredStopVisit();
        visit.setItemIdentifier(ITEM_IDENTIFIER);
        visit.setRecordedAtTime(ZonedDateTime.now());
        MonitoringRefStructure monitoringRef = new MonitoringRefStructure();
        monitoringRef.setValue("1");
        visit.setMonitoringRef(monitoringRef);

        MonitoredVehicleJourneyStructure journey = new MonitoredVehicleJourneyStructure();
        LineRef lineRef = new LineRef();
        lineRef.setValue("L1");
        journey.setLineRef(lineRef);
        FramedVehicleJourneyRefStructure vehicleJourneyRef = new FramedVehicleJourneyRefStructure();
        vehicleJourneyRef.setDatedVehicleJourneyRef("10");
        journey.setFramedVehicleJourneyRef(vehicleJourneyRef);
        journey.setMonitored(monitored);
        MonitoredCallStructure call = new MonitoredCallStructure();
        call.setAimedArrivalTime(aimed);
        call.setAimedDepartureTime(aimed);
        journey.setMonitoredCall(call);
        visit.setMonitoredVehicleJourney(journey);
        return visit;
    }
}
