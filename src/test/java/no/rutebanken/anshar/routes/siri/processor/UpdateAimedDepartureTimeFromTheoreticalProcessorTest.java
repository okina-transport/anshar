package no.rutebanken.anshar.routes.siri.processor;

import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VJMappingFileParser;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VehicleJourneyCache;
import no.rutebanken.anshar.subscription.SubscriptionConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import uk.org.siri.siri21.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UpdateAimedDepartureTimeFromTheoreticalProcessorTest {

    private static final String DATASET_ID = "DS1";
    private static final ZoneId ZONE = ZoneId.systemDefault();
    private static final String VJ_OUTPUT_PREFIX = "MOBIITI:VehicleJourney:";
    private static final String STOP_OUTPUT_PREFIX = "MOBIITI:Quay:";
    private static final String VJ_ID = "vj1";
    private static final ZonedDateTime INITIAL_AIMED_DEPARTURE = ZonedDateTime.of(2026, 11, 30, 23, 59, 0, 0, ZoneId.systemDefault());

    private VehicleJourneyCache vjCache;
    private UpdateAimedDepartureTimeFromTheoreticalProcessor processor;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() throws IOException {
        Path csv = tempDir.resolve("vehicleJourneyMapping.csv");
        Files.writeString(csv, String.join("\n",
                "date,time,line,direction,stop,parent_stop,vj_id,position,dataset",
                row(DATASET_ID, "20261130", "080100", 1, "stopA", "parentA"),
                row(DATASET_ID, "20261130", "081100", 2, "stopB", "parentB"),
                row(DATASET_ID, "20261130", "082100", 3, "stopA", "parentA"),
                row(DATASET_ID, "20261130", "243100", 4, "stopC", "stopC"),
                // same journey, next day
                row(DATASET_ID, "20261201", "081500", 2, "stopB", "parentB"),
                // same journey and stop in another dataset: must be ignored
                row("OTHER", "20261130", "081000", 2, "stopB", "parentB"),
                // vehicle journey id with colons, received with Chouette transformation
                "20261130,090000,1,A,stopD,parentD,DS1:VehicleJourney:vj2,1," + DATASET_ID));

        vjCache = new VehicleJourneyCache(new VJMappingFileParser(csv.toFile()), mock(AnsharConfiguration.class));
        vjCache.refill();

        SubscriptionConfig subscriptionConfig = mock(SubscriptionConfig.class);
        when(subscriptionConfig.getIdParametersForDataset(DATASET_ID, ObjectType.VEHICLE_JOURNEY))
                .thenReturn(Optional.of(idParameters(VJ_OUTPUT_PREFIX)));
        when(subscriptionConfig.getIdParametersForDataset(DATASET_ID, ObjectType.STOP))
                .thenReturn(Optional.of(idParameters(STOP_OUTPUT_PREFIX)));

        processor = new UpdateAimedDepartureTimeFromTheoreticalProcessor(DATASET_ID, vjCache, subscriptionConfig);
    }

    @AfterEach
    void tearDown() {
        vjCache.getVjCache().clear();
    }

    @Test
    void smAimedDepartureTimeIsSetFromTheoreticalWithPrefixedIds() {
        MonitoredStopVisit visit = stopVisit(VJ_OUTPUT_PREFIX + VJ_ID, STOP_OUTPUT_PREFIX + "stopB", time(30, 8, 10));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(30, 8, 11));
    }

    @Test
    void smParentStopMatches() {
        MonitoredStopVisit visit = stopVisit(VJ_ID, "parentB", time(30, 8, 10));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(30, 8, 11));
    }

    @Test
    void smClosestDateToArrivalTimeIsChosen() {
        MonitoredStopVisit visit = stopVisit(VJ_ID, "stopB", time(1, 8, 14));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(1, 8, 15));
    }

    @Test
    void smStopVisitedTwiceUsesClosestToArrivalTime() {
        MonitoredStopVisit firstPassage = stopVisit(VJ_ID, "stopA", time(30, 8, 0));
        MonitoredStopVisit secondPassage = stopVisit(VJ_ID, "stopA", time(30, 8, 20));

        processor.process(smSiri(firstPassage));
        processor.process(smSiri(secondPassage));

        assertThat(aimedDeparture(firstPassage)).isEqualTo(time(30, 8, 1));
        assertThat(aimedDeparture(secondPassage)).isEqualTo(time(30, 8, 21));
    }

    @Test
    void smExpectedArrivalTimeIsUsedWhenNoAimedArrivalTime() {
        MonitoredStopVisit visit = stopVisit(VJ_ID, "stopA", null);
        visit.getMonitoredVehicleJourney().getMonitoredCall().setExpectedArrivalTime(time(30, 8, 22));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(30, 8, 21));
    }

    @Test
    void smWithoutArrivalTimeUsesVehicleJourneyAndStop() {
        // stopC only served once, after midnight
        MonitoredStopVisit visit = stopVisit(VJ_ID, "stopC", null);

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(1, 0, 31));
    }

    @Test
    void smVehicleJourneyIdWithChouetteTransformationMatches() {
        MonitoredStopVisit visit = stopVisit("DS1##3A##VehicleJourney##3A##vj2", "stopD", time(30, 8, 58));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(30, 9, 0));
    }

    @Test
    void smUnknownVehicleJourneyIsLeftUntouched() {
        MonitoredStopVisit visit = stopVisit("unknownVj", "stopB", time(30, 8, 10));
        visit.getMonitoredVehicleJourney().getMonitoredCall().setAimedDepartureTime(INITIAL_AIMED_DEPARTURE);

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(INITIAL_AIMED_DEPARTURE);
    }

    @Test
    void smAimedDepartureTimeIsPreferredOverAimedArrivalTime() {
        // stopA served at 08:01 and 08:21: arrival points to the first passage, departure to the second
        MonitoredStopVisit visit = stopVisit(VJ_ID, "stopA", time(30, 8, 0));
        visit.getMonitoredVehicleJourney().getMonitoredCall().setAimedDepartureTime(time(30, 8, 20));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(30, 8, 21));
    }

    @Test
    void smAimedArrivalTimeIsPreferredOverExpectedDepartureTime() {
        MonitoredStopVisit visit = stopVisit(VJ_ID, "stopA", time(30, 8, 0));
        visit.getMonitoredVehicleJourney().getMonitoredCall().setExpectedDepartureTime(time(30, 8, 20));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(30, 8, 1));
    }

    @Test
    void smExpectedDepartureTimeIsPreferredOverExpectedArrivalTime() {
        MonitoredStopVisit visit = stopVisit(VJ_ID, "stopA", null);
        MonitoredCallStructure call = visit.getMonitoredVehicleJourney().getMonitoredCall();
        call.setExpectedArrivalTime(time(30, 8, 0));
        call.setExpectedDepartureTime(time(30, 8, 20));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(30, 8, 21));
    }

    @Test
    void smAimedDepartureTimeOnlyIsUsedToPickClosestDate() {
        MonitoredStopVisit visit = stopVisit(VJ_ID, "stopB", null);
        visit.getMonitoredVehicleJourney().getMonitoredCall().setAimedDepartureTime(time(1, 8, 14));

        processor.process(smSiri(visit));

        assertThat(aimedDeparture(visit)).isEqualTo(time(1, 8, 15));
    }

    @Test
    void vmAimedDepartureTimeIsPreferredOverAimedArrivalTime() {
        VehicleActivityStructure.MonitoredVehicleJourney journey = new VehicleActivityStructure.MonitoredVehicleJourney();
        journey.setFramedVehicleJourneyRef(framedRef(VJ_ID));
        MonitoredCallStructure call = monitoredCall("stopA", time(30, 8, 0));
        call.setAimedDepartureTime(time(30, 8, 20));
        journey.setMonitoredCall(call);
        VehicleActivityStructure activity = new VehicleActivityStructure();
        activity.setMonitoredVehicleJourney(journey);

        VehicleMonitoringDeliveryStructure delivery = new VehicleMonitoringDeliveryStructure();
        delivery.getVehicleActivities().add(activity);
        Siri siri = siri();
        siri.getServiceDelivery().getVehicleMonitoringDeliveries().add(delivery);

        processor.process(siri);

        assertThat(call.getAimedDepartureTime()).isEqualTo(time(30, 8, 21));
    }

    @Test
    void vmMonitoredCallAimedDepartureTimeIsSet() {
        VehicleActivityStructure.MonitoredVehicleJourney journey = new VehicleActivityStructure.MonitoredVehicleJourney();
        journey.setFramedVehicleJourneyRef(framedRef(VJ_ID));
        journey.setMonitoredCall(monitoredCall("stopB", time(30, 8, 10)));
        VehicleActivityStructure activity = new VehicleActivityStructure();
        activity.setMonitoredVehicleJourney(journey);

        VehicleMonitoringDeliveryStructure delivery = new VehicleMonitoringDeliveryStructure();
        delivery.getVehicleActivities().add(activity);
        Siri siri = siri();
        siri.getServiceDelivery().getVehicleMonitoringDeliveries().add(delivery);

        processor.process(siri);

        assertThat(journey.getMonitoredCall().getAimedDepartureTime()).isEqualTo(time(30, 8, 11));
    }

    @Test
    void etRecordedAndEstimatedCallsAimedDepartureTimesAreSet() {
        RecordedCall recordedCall = new RecordedCall();
        recordedCall.setStopPointRef(stopPointRef("stopA"));
        recordedCall.setAimedArrivalTime(time(30, 8, 0));

        EstimatedCall estimatedCall = new EstimatedCall();
        estimatedCall.setStopPointRef(stopPointRef("stopB"));
        estimatedCall.setExpectedArrivalTime(time(30, 8, 13));

        EstimatedCall unknownStopCall = new EstimatedCall();
        unknownStopCall.setStopPointRef(stopPointRef("unknownStop"));
        unknownStopCall.setAimedArrivalTime(time(30, 8, 40));
        unknownStopCall.setAimedDepartureTime(INITIAL_AIMED_DEPARTURE);

        EstimatedVehicleJourney journey = new EstimatedVehicleJourney();
        journey.setFramedVehicleJourneyRef(framedRef(VJ_OUTPUT_PREFIX + VJ_ID));
        journey.setRecordedCalls(new EstimatedVehicleJourney.RecordedCalls());
        journey.getRecordedCalls().getRecordedCalls().add(recordedCall);
        journey.setEstimatedCalls(new EstimatedVehicleJourney.EstimatedCalls());
        journey.getEstimatedCalls().getEstimatedCalls().addAll(List.of(estimatedCall, unknownStopCall));

        EstimatedVersionFrameStructure frame = new EstimatedVersionFrameStructure();
        frame.getEstimatedVehicleJourneies().add(journey);
        EstimatedTimetableDeliveryStructure delivery = new EstimatedTimetableDeliveryStructure();
        delivery.getEstimatedJourneyVersionFrames().add(frame);
        Siri siri = siri();
        siri.getServiceDelivery().getEstimatedTimetableDeliveries().add(delivery);

        processor.process(siri);

        assertThat(recordedCall.getAimedDepartureTime()).isEqualTo(time(30, 8, 1));
        assertThat(estimatedCall.getAimedDepartureTime()).isEqualTo(time(30, 8, 11));
        assertThat(unknownStopCall.getAimedDepartureTime()).isEqualTo(INITIAL_AIMED_DEPARTURE);
    }

    @Test
    void etRecordedAndEstimatedCallsUseDepartureTimesAsReference() {
        // stopA served at 08:01 and 08:21: arrival times point to the first passage, departure times to the second
        RecordedCall recordedCall = new RecordedCall();
        recordedCall.setStopPointRef(stopPointRef("stopA"));
        recordedCall.setAimedArrivalTime(time(30, 8, 0));
        recordedCall.setAimedDepartureTime(time(30, 8, 20));

        EstimatedCall aimedDepartureCall = new EstimatedCall();
        aimedDepartureCall.setStopPointRef(stopPointRef("stopA"));
        aimedDepartureCall.setAimedArrivalTime(time(30, 8, 0));
        aimedDepartureCall.setAimedDepartureTime(time(30, 8, 20));

        EstimatedCall expectedDepartureCall = new EstimatedCall();
        expectedDepartureCall.setStopPointRef(stopPointRef("stopA"));
        expectedDepartureCall.setExpectedArrivalTime(time(30, 8, 0));
        expectedDepartureCall.setExpectedDepartureTime(time(30, 8, 20));

        EstimatedCall aimedArrivalOverExpectedDepartureCall = new EstimatedCall();
        aimedArrivalOverExpectedDepartureCall.setStopPointRef(stopPointRef("stopA"));
        aimedArrivalOverExpectedDepartureCall.setAimedArrivalTime(time(30, 8, 0));
        aimedArrivalOverExpectedDepartureCall.setExpectedDepartureTime(time(30, 8, 20));

        EstimatedVehicleJourney journey = new EstimatedVehicleJourney();
        journey.setFramedVehicleJourneyRef(framedRef(VJ_ID));
        journey.setRecordedCalls(new EstimatedVehicleJourney.RecordedCalls());
        journey.getRecordedCalls().getRecordedCalls().add(recordedCall);
        journey.setEstimatedCalls(new EstimatedVehicleJourney.EstimatedCalls());
        journey.getEstimatedCalls().getEstimatedCalls()
                .addAll(List.of(aimedDepartureCall, expectedDepartureCall, aimedArrivalOverExpectedDepartureCall));

        EstimatedVersionFrameStructure frame = new EstimatedVersionFrameStructure();
        frame.getEstimatedVehicleJourneies().add(journey);
        EstimatedTimetableDeliveryStructure delivery = new EstimatedTimetableDeliveryStructure();
        delivery.getEstimatedJourneyVersionFrames().add(frame);
        Siri siri = siri();
        siri.getServiceDelivery().getEstimatedTimetableDeliveries().add(delivery);

        processor.process(siri);

        assertThat(recordedCall.getAimedDepartureTime()).isEqualTo(time(30, 8, 21));
        assertThat(aimedDepartureCall.getAimedDepartureTime()).isEqualTo(time(30, 8, 21));
        assertThat(expectedDepartureCall.getAimedDepartureTime()).isEqualTo(time(30, 8, 21));
        assertThat(aimedArrivalOverExpectedDepartureCall.getAimedDepartureTime()).isEqualTo(time(30, 8, 1));
    }

    @Test
    void toZonedDateTimeHandlesInvalidValues() {
        assertThat(UpdateAimedDepartureTimeFromTheoreticalProcessor.toZonedDateTime("20261130", "bad", ZONE)).isEmpty();
        assertThat(UpdateAimedDepartureTimeFromTheoreticalProcessor.toZonedDateTime("bad", "080000", ZONE)).isEmpty();
        assertThat(UpdateAimedDepartureTimeFromTheoreticalProcessor.toZonedDateTime(null, "080000", ZONE)).isEmpty();
    }

    @Test
    void toZonedDateTimeIsExpressedInOutputZone() {
        ZoneId utc = ZoneId.of("UTC");
        assertThat(UpdateAimedDepartureTimeFromTheoreticalProcessor.toZonedDateTime("20261130", "080500", utc))
                .contains(time(30, 8, 5).withZoneSameInstant(utc));
    }

    /**
     * Mimics {@link VJMappingFileParser}: one row stored under its stop key and its parent stop key
     */
    private static String row(String datasetId, String date, String time, int position, String stopId, String parentStopId) {
        return String.join(",", date, time, "1", "A", stopId, parentStopId, VJ_ID, String.valueOf(position), datasetId);
    }

    /**
     * @param day 30 = 2026-11-30, otherwise day of December 2026
     */
    private static ZonedDateTime time(int day, int hour, int minute) {
        int month = day == 30 ? 11 : 12;
        return ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, ZONE);
    }

    private static ZonedDateTime aimedDeparture(MonitoredStopVisit visit) {
        return visit.getMonitoredVehicleJourney().getMonitoredCall().getAimedDepartureTime();
    }

    private static IdProcessingParameters idParameters(String outputPrefix) {
        IdProcessingParameters parameters = new IdProcessingParameters();
        parameters.setOutputPrefixToAdd(outputPrefix);
        return parameters;
    }

    private static MonitoredStopVisit stopVisit(String vehicleJourneyRef, String stopId, ZonedDateTime aimedArrival) {
        MonitoredVehicleJourneyStructure journey = new MonitoredVehicleJourneyStructure();
        journey.setFramedVehicleJourneyRef(framedRef(vehicleJourneyRef));
        journey.setMonitoredCall(monitoredCall(stopId, aimedArrival));
        MonitoredStopVisit visit = new MonitoredStopVisit();
        MonitoringRefStructure monitoringRef = new MonitoringRefStructure();
        monitoringRef.setValue(stopId);
        visit.setMonitoringRef(monitoringRef);
        visit.setMonitoredVehicleJourney(journey);
        return visit;
    }

    private static MonitoredCallStructure monitoredCall(String stopId, ZonedDateTime aimedArrival) {
        MonitoredCallStructure call = new MonitoredCallStructure();
        call.setStopPointRef(stopPointRef(stopId));
        call.setAimedArrivalTime(aimedArrival);
        return call;
    }

    private static StopPointRefStructure stopPointRef(String stopId) {
        StopPointRefStructure ref = new StopPointRefStructure();
        ref.setValue(stopId);
        return ref;
    }

    private static FramedVehicleJourneyRefStructure framedRef(String vehicleJourneyRef) {
        FramedVehicleJourneyRefStructure ref = new FramedVehicleJourneyRefStructure();
        ref.setDatedVehicleJourneyRef(vehicleJourneyRef);
        return ref;
    }

    private static Siri smSiri(MonitoredStopVisit visit) {
        StopMonitoringDeliveryStructure delivery = new StopMonitoringDeliveryStructure();
        delivery.getMonitoredStopVisits().add(visit);
        Siri siri = siri();
        siri.getServiceDelivery().getStopMonitoringDeliveries().add(delivery);
        return siri;
    }

    private static Siri siri() {
        Siri siri = new Siri();
        siri.setServiceDelivery(new ServiceDelivery());
        return siri;
    }
}
