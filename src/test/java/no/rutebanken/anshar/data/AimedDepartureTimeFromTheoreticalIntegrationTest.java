package no.rutebanken.anshar.data;

import no.rutebanken.anshar.config.IncomingSiriParameters;
import no.rutebanken.anshar.integration.SpringBootBaseTest;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VJMappingFileParser;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VehicleJourneyCache;
import no.rutebanken.anshar.routes.siri.handlers.SiriHandler;
import no.rutebanken.anshar.routes.siri.helpers.SiriObjectFactory;
import no.rutebanken.anshar.subscription.SiriDataType;
import no.rutebanken.anshar.subscription.SubscriptionInitializer;
import no.rutebanken.anshar.subscription.SubscriptionManager;
import no.rutebanken.anshar.subscription.SubscriptionSetup;
import no.rutebanken.anshar.subscription.helpers.RequestType;
import org.apache.camel.CamelContext;
import org.apache.camel.ProducerTemplate;
import org.entur.siri21.util.SiriXml;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.util.ReflectionTestUtils;
import uk.org.siri.siri21.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * End-to-end test of the "overrideAimedDepartureTime" subscription parameter: subscription adapters built by
 * {@link SubscriptionInitializer}, applied by the "direct:process.mapping" route, data stored by {@link SiriHandler}, theoretical times read from the
 * vehicle journey mapping CSV loaded in {@link VehicleJourneyCache}, data checked in the repositories.
 */
class AimedDepartureTimeFromTheoreticalIntegrationTest extends SpringBootBaseTest {

    private static final DateTimeFormatter DF_YYYYMMDD = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter DF_HHMMSS = DateTimeFormatter.ofPattern("HHmmss");

    private static final String DATASET_ID = "AIMED_DEP_TH";
    private static final String VEHICLE_JOURNEY_ID = "VJ_AIMED_1";
    private static final String STOP_A = "STOP_AIMED_A";
    private static final String STOP_B = "STOP_AIMED_B";
    private static final String PARENT_STOP = "PARENT_AIMED";

    @Autowired
    private SubscriptionInitializer subscriptionInitializer;

    @Autowired
    private SubscriptionManager subscriptionManager;

    @Autowired
    private SiriHandler handler;

    @Autowired
    private SiriObjectFactory factory;

    @Autowired
    private CamelContext camelContext;

    private ProducerTemplate producerTemplate;

    @Autowired
    private VehicleJourneyCache vehicleJourneyCache;

    @Autowired
    private MonitoredStopVisits monitoredStopVisits;

    @Autowired
    private EstimatedTimetables estimatedTimetables;

    @Autowired
    private VehicleActivities vehicleActivities;

    @TempDir
    Path tempDir;

    private Object originalParser;

    /**
     * Theoretical departure at STOP_A today; STOP_B is 10 minutes later.
     */
    private ZonedDateTime theoreticalDepartureA;

    @BeforeEach
    void init() throws Exception {
        monitoredStopVisits.clearAll();
        estimatedTimetables.clearAll();
        vehicleActivities.clearAll();
        producerTemplate = camelContext.createProducerTemplate();

        theoreticalDepartureA = ZonedDateTime.now(ZoneId.systemDefault()).plusMinutes(30).truncatedTo(ChronoUnit.MINUTES);
        ZonedDateTime theoreticalDepartureB = theoreticalDepartureA.plusMinutes(10);

        Path csv = tempDir.resolve("vj_mapping.csv");
        Files.writeString(csv, String.join("\n",
                "date,time,line,direction,stop,parent_stop,vj_id,position,dataset",
                row(theoreticalDepartureA, STOP_A, 1, DATASET_ID),
                row(theoreticalDepartureB, STOP_B, 2, DATASET_ID),
                // same journey known the day before: must not be chosen, the call arrival time is closer to today
                row(theoreticalDepartureA.minusDays(1), STOP_A, 1, DATASET_ID),
                // same journey and stop in another dataset: must be ignored
                row(theoreticalDepartureA.minusMinutes(7), STOP_A, 1, "OTHER_DATASET")
        ), StandardCharsets.UTF_8);

        originalParser = ReflectionTestUtils.getField(vehicleJourneyCache, "parser");
        ReflectionTestUtils.setField(vehicleJourneyCache, "parser", new VJMappingFileParser(csv.toFile()));
        vehicleJourneyCache.refill();
    }

    @AfterEach
    void restoreVehicleJourneyCache() {
        ReflectionTestUtils.setField(vehicleJourneyCache, "parser", originalParser);
        vehicleJourneyCache.refill();
    }

    @Test
    void smAimedDepartureTimeIsOverriddenWhenEnabled() throws Exception {
        SubscriptionSetup subscription = createSubscription(SiriDataType.STOP_MONITORING, true);

        ZonedDateTime receivedAimedDeparture = theoreticalDepartureA.plusMinutes(5);
        handle(subscription, factory.createSMServiceDelivery(
                List.of(createMonitoredStopVisit(STOP_A, theoreticalDepartureA.plusMinutes(2), receivedAimedDeparture)), null, null));

        MonitoredCallStructure call = singleMonitoredCall();
        assertSameInstant(theoreticalDepartureA, call.getAimedDepartureTime());
        // other times untouched
        assertSameInstant(theoreticalDepartureA.plusMinutes(2), call.getAimedArrivalTime());
        assertSameInstant(receivedAimedDeparture.plusMinutes(1), call.getExpectedDepartureTime());

        subscriptionManager.removeSubscription(subscription.getSubscriptionId());
    }

    @Test
    void smAimedDepartureTimeIsOverriddenFromParentStop() throws Exception {
        SubscriptionSetup subscription = createSubscription(SiriDataType.STOP_MONITORING, true);

        handle(subscription, factory.createSMServiceDelivery(
                List.of(createMonitoredStopVisit(PARENT_STOP, theoreticalDepartureA.plusMinutes(2), theoreticalDepartureA.plusMinutes(5))), null, null));

        assertSameInstant(theoreticalDepartureA, singleMonitoredCall().getAimedDepartureTime());

        subscriptionManager.removeSubscription(subscription.getSubscriptionId());
    }

    @Test
    void smAimedDepartureTimeIsKeptWhenDisabled() throws Exception {
        SubscriptionSetup subscription = createSubscription(SiriDataType.STOP_MONITORING, false);

        ZonedDateTime receivedAimedDeparture = theoreticalDepartureA.plusMinutes(5);
        handle(subscription, factory.createSMServiceDelivery(
                List.of(createMonitoredStopVisit(STOP_A, theoreticalDepartureA.plusMinutes(2), receivedAimedDeparture)), null, null));

        assertSameInstant(receivedAimedDeparture, singleMonitoredCall().getAimedDepartureTime());

        subscriptionManager.removeSubscription(subscription.getSubscriptionId());
    }

    @Test
    void smAimedDepartureTimeIsKeptWhenNoTheoreticalData() throws Exception {
        SubscriptionSetup subscription = createSubscription(SiriDataType.STOP_MONITORING, true);

        ZonedDateTime receivedAimedDeparture = theoreticalDepartureA.plusMinutes(5);
        handle(subscription, factory.createSMServiceDelivery(
                List.of(createMonitoredStopVisit("UNKNOWN_STOP", theoreticalDepartureA.plusMinutes(2), receivedAimedDeparture)), null, null));

        assertSameInstant(receivedAimedDeparture, singleMonitoredCall().getAimedDepartureTime());

        subscriptionManager.removeSubscription(subscription.getSubscriptionId());
    }

    @Test
    void etAimedDepartureTimesAreOverriddenWhenEnabled() throws Exception {
        SubscriptionSetup subscription = createSubscription(SiriDataType.ESTIMATED_TIMETABLE, true);

        handle(subscription, factory.createETServiceDelivery(List.of(createEstimatedVehicleJourney()), null, null));

        Collection<EstimatedVehicleJourney> journeys = estimatedTimetables.getAll(DATASET_ID);
        assertEquals(1, journeys.size());
        List<EstimatedCall> calls = journeys.iterator().next().getEstimatedCalls().getEstimatedCalls();
        assertEquals(3, calls.size());

        assertSameInstant(theoreticalDepartureA, calls.get(0).getAimedDepartureTime());
        assertSameInstant(theoreticalDepartureA.plusMinutes(10), calls.get(1).getAimedDepartureTime());
        // unknown stop: untouched
        assertSameInstant(theoreticalDepartureA.plusMinutes(25), calls.get(2).getAimedDepartureTime());

        subscriptionManager.removeSubscription(subscription.getSubscriptionId());
    }

    @Test
    void etAimedDepartureTimesAreKeptWhenDisabled() throws Exception {
        SubscriptionSetup subscription = createSubscription(SiriDataType.ESTIMATED_TIMETABLE, false);

        handle(subscription, factory.createETServiceDelivery(List.of(createEstimatedVehicleJourney()), null, null));

        Collection<EstimatedVehicleJourney> journeys = estimatedTimetables.getAll(DATASET_ID);
        assertEquals(1, journeys.size());
        List<EstimatedCall> calls = journeys.iterator().next().getEstimatedCalls().getEstimatedCalls();

        assertSameInstant(theoreticalDepartureA.plusMinutes(5), calls.get(0).getAimedDepartureTime());
        assertSameInstant(theoreticalDepartureA.plusMinutes(15), calls.get(1).getAimedDepartureTime());

        subscriptionManager.removeSubscription(subscription.getSubscriptionId());
    }

    @Test
    void vmAimedDepartureTimeIsOverriddenFromMonitoredCallStopPointRef() throws Exception {
        SubscriptionSetup subscription = createSubscription(SiriDataType.VEHICLE_MONITORING, true);

        ZonedDateTime receivedAimedDeparture = theoreticalDepartureA.plusMinutes(15);
        handle(subscription, factory.createVMServiceDelivery(
                List.of(createVehicleActivity(STOP_B, theoreticalDepartureA.plusMinutes(12), receivedAimedDeparture)), null, null));

        MonitoredCallStructure call = singleVehicleActivityCall();
        assertSameInstant(theoreticalDepartureA.plusMinutes(10), call.getAimedDepartureTime());
        // other times untouched
        assertSameInstant(theoreticalDepartureA.plusMinutes(12), call.getAimedArrivalTime());
        assertSameInstant(receivedAimedDeparture.plusMinutes(1), call.getExpectedDepartureTime());

        subscriptionManager.removeSubscription(subscription.getSubscriptionId());
    }

    @Test
    void vmAimedDepartureTimeIsKeptWhenDisabled() throws Exception {
        SubscriptionSetup subscription = createSubscription(SiriDataType.VEHICLE_MONITORING, false);

        ZonedDateTime receivedAimedDeparture = theoreticalDepartureA.plusMinutes(15);
        handle(subscription, factory.createVMServiceDelivery(
                List.of(createVehicleActivity(STOP_B, theoreticalDepartureA.plusMinutes(12), receivedAimedDeparture)), null, null));

        assertSameInstant(receivedAimedDeparture, singleVehicleActivityCall().getAimedDepartureTime());

        subscriptionManager.removeSubscription(subscription.getSubscriptionId());
    }

    /**
     * Same path as received data: "direct:process.mapping" applies the subscription value adapters, then the
     * handler stores the result.
     */
    private void handle(SubscriptionSetup subscription, Siri siri) throws Exception {
        String xml = producerTemplate.requestBodyAndHeader("direct:process.mapping", SiriXml.toXml(siri),
                "subscriptionId", subscription.getSubscriptionId(), String.class);
        assertNotNull(xml);
        handler.handleIncomingSiri(IncomingSiriParameters.buildFromSubscription(subscription.getSubscriptionId(),
                new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8))));
    }

    private MonitoredCallStructure singleMonitoredCall() {
        Collection<MonitoredStopVisit> visits = monitoredStopVisits.getAll(DATASET_ID);
        assertEquals(1, visits.size());
        MonitoredCallStructure call = visits.iterator().next().getMonitoredVehicleJourney().getMonitoredCall();
        assertNotNull(call);
        return call;
    }

    private MonitoredCallStructure singleVehicleActivityCall() {
        Collection<VehicleActivityStructure> activities = vehicleActivities.getAll(DATASET_ID);
        assertEquals(1, activities.size());
        MonitoredCallStructure call = activities.iterator().next().getMonitoredVehicleJourney().getMonitoredCall();
        assertNotNull(call);
        return call;
    }

    /**
     * Subscription registered as at startup: value adapters built by SubscriptionInitializer from the setup.
     */
    private SubscriptionSetup createSubscription(SiriDataType type, boolean overrideAimedDepartureTime) {
        SubscriptionSetup subscription = new SubscriptionSetup();
        subscription.setSubscriptionId("AIMED-DEP-" + type + "-" + UUID.randomUUID());
        subscription.setDatasetId(DATASET_ID);
        subscription.setVendor("TSTvendor");
        subscription.setSubscriptionType(type);
        subscription.setSubscriptionMode(SubscriptionSetup.SubscriptionMode.REQUEST_RESPONSE);
        subscription.setServiceType(SubscriptionSetup.ServiceType.REST);
        subscription.setVersion("2.0");
        subscription.setRequestorRef("TST");
        subscription.setContentType("text/xml");
        subscription.setDurationOfSubscriptionHours(1);
        subscription.setHeartbeatIntervalSeconds(60);
        subscription.setActive(true);
        subscription.setOverrideAimedDepartureTime(overrideAimedDepartureTime);

        Map<RequestType, String> urlMap = new EnumMap<>(RequestType.class);
        urlMap.put(RequestType.GET_STOP_MONITORING, "http://localhost/sm");
        urlMap.put(RequestType.GET_ESTIMATED_TIMETABLE, "http://localhost/et");
        urlMap.put(RequestType.GET_VEHICLE_MONITORING, "http://localhost/vm");
        subscription.setUrlMap(urlMap);
        if (SiriDataType.STOP_MONITORING.equals(type)) {
            subscription.setStopMonitoringRefValue(List.of(STOP_A));
        }

        ReflectionTestUtils.invokeMethod(subscriptionInitializer, "addInfoToSubscription", new HashMap<String, Class>(), subscription);
        subscriptionManager.addSubscription(subscription.getSubscriptionId(), subscription);
        return subscription;
    }

    private MonitoredStopVisit createMonitoredStopVisit(String stopId, ZonedDateTime aimedArrival, ZonedDateTime aimedDeparture) {
        MonitoredStopVisit visit = new MonitoredStopVisit();
        visit.setRecordedAtTime(ZonedDateTime.now());
        visit.setItemIdentifier(UUID.randomUUID().toString());

        MonitoringRefStructure monitoringRef = new MonitoringRefStructure();
        monitoringRef.setValue(stopId);
        visit.setMonitoringRef(monitoringRef);

        MonitoredVehicleJourneyStructure journey = new MonitoredVehicleJourneyStructure();
        LineRef lineRef = new LineRef();
        lineRef.setValue("LINE_AIMED");
        journey.setLineRef(lineRef);
        FramedVehicleJourneyRefStructure framedVehicleJourneyRef = new FramedVehicleJourneyRefStructure();
        framedVehicleJourneyRef.setDatedVehicleJourneyRef(VEHICLE_JOURNEY_ID);
        DataFrameRefStructure dataFrameRef = new DataFrameRefStructure();
        dataFrameRef.setValue(aimedArrival.toLocalDate().toString());
        framedVehicleJourneyRef.setDataFrameRef(dataFrameRef);
        journey.setFramedVehicleJourneyRef(framedVehicleJourneyRef);
        journey.setMonitored(true);

        MonitoredCallStructure call = new MonitoredCallStructure();
        StopPointRefStructure stopPointRef = new StopPointRefStructure();
        stopPointRef.setValue(stopId);
        call.setStopPointRef(stopPointRef);
        call.setAimedArrivalTime(aimedArrival);
        call.setExpectedArrivalTime(aimedArrival.plusMinutes(1));
        call.setAimedDepartureTime(aimedDeparture);
        call.setExpectedDepartureTime(aimedDeparture.plusMinutes(1));
        journey.setMonitoredCall(call);

        visit.setMonitoredVehicleJourney(journey);
        return visit;
    }

    /**
     * VM activity whose MonitoredCall is at the given stop (VM has no MonitoringRef: the stop comes from StopPointRef).
     */
    private VehicleActivityStructure createVehicleActivity(String stopId, ZonedDateTime aimedArrival, ZonedDateTime aimedDeparture) {
        VehicleActivityStructure activity = new VehicleActivityStructure();
        activity.setRecordedAtTime(ZonedDateTime.now());
        activity.setValidUntilTime(ZonedDateTime.now().plusMinutes(10));
        activity.setItemIdentifier(UUID.randomUUID().toString());
        VehicleMonitoringRefStructure vehicleMonitoringRef = new VehicleMonitoringRefStructure();
        vehicleMonitoringRef.setValue("VEHICLE_AIMED");
        activity.setVehicleMonitoringRef(vehicleMonitoringRef);

        VehicleActivityStructure.MonitoredVehicleJourney journey = new VehicleActivityStructure.MonitoredVehicleJourney();
        LineRef lineRef = new LineRef();
        lineRef.setValue("LINE_AIMED");
        journey.setLineRef(lineRef);
        VehicleRef vehicleRef = new VehicleRef();
        vehicleRef.setValue("VEHICLE_AIMED");
        journey.setVehicleRef(vehicleRef);
        journey.setLocationRecordedAtTime(ZonedDateTime.now());
        LocationStructure location = new LocationStructure();
        location.setLatitude(java.math.BigDecimal.valueOf(45.0));
        location.setLongitude(java.math.BigDecimal.valueOf(5.0));
        journey.setVehicleLocation(location);

        FramedVehicleJourneyRefStructure framedVehicleJourneyRef = new FramedVehicleJourneyRefStructure();
        framedVehicleJourneyRef.setDatedVehicleJourneyRef(VEHICLE_JOURNEY_ID);
        DataFrameRefStructure dataFrameRef = new DataFrameRefStructure();
        dataFrameRef.setValue(aimedArrival.toLocalDate().toString());
        framedVehicleJourneyRef.setDataFrameRef(dataFrameRef);
        journey.setFramedVehicleJourneyRef(framedVehicleJourneyRef);
        journey.setMonitored(true);

        MonitoredCallStructure call = new MonitoredCallStructure();
        StopPointRefStructure stopPointRef = new StopPointRefStructure();
        stopPointRef.setValue(stopId);
        call.setStopPointRef(stopPointRef);
        call.setAimedArrivalTime(aimedArrival);
        call.setExpectedArrivalTime(aimedArrival.plusMinutes(1));
        call.setAimedDepartureTime(aimedDeparture);
        call.setExpectedDepartureTime(aimedDeparture.plusMinutes(1));
        journey.setMonitoredCall(call);

        activity.setMonitoredVehicleJourney(journey);
        return activity;
    }

    private EstimatedVehicleJourney createEstimatedVehicleJourney() {
        EstimatedVehicleJourney journey = new EstimatedVehicleJourney();
        LineRef lineRef = new LineRef();
        lineRef.setValue("LINE_AIMED");
        journey.setLineRef(lineRef);
        VehicleRef vehicleRef = new VehicleRef();
        vehicleRef.setValue("VEHICLE_AIMED");
        journey.setVehicleRef(vehicleRef);
        journey.setIsCompleteStopSequence(true);
        journey.setRecordedAtTime(ZonedDateTime.now());

        FramedVehicleJourneyRefStructure framedVehicleJourneyRef = new FramedVehicleJourneyRefStructure();
        framedVehicleJourneyRef.setDatedVehicleJourneyRef(VEHICLE_JOURNEY_ID);
        DataFrameRefStructure dataFrameRef = new DataFrameRefStructure();
        dataFrameRef.setValue(theoreticalDepartureA.toLocalDate().toString());
        framedVehicleJourneyRef.setDataFrameRef(dataFrameRef);
        journey.setFramedVehicleJourneyRef(framedVehicleJourneyRef);

        EstimatedVehicleJourney.EstimatedCalls estimatedCalls = new EstimatedVehicleJourney.EstimatedCalls();
        estimatedCalls.getEstimatedCalls().add(createEstimatedCall(STOP_A, 1, theoreticalDepartureA.plusMinutes(2), theoreticalDepartureA.plusMinutes(5)));
        estimatedCalls.getEstimatedCalls().add(createEstimatedCall(STOP_B, 2, theoreticalDepartureA.plusMinutes(12), theoreticalDepartureA.plusMinutes(15)));
        estimatedCalls.getEstimatedCalls().add(createEstimatedCall("UNKNOWN_STOP", 3, theoreticalDepartureA.plusMinutes(22), theoreticalDepartureA.plusMinutes(25)));
        journey.setEstimatedCalls(estimatedCalls);
        return journey;
    }

    private static EstimatedCall createEstimatedCall(String stopId, int order, ZonedDateTime aimedArrival, ZonedDateTime aimedDeparture) {
        EstimatedCall call = new EstimatedCall();
        StopPointRefStructure stopPointRef = new StopPointRefStructure();
        stopPointRef.setValue(stopId);
        call.setStopPointRef(stopPointRef);
        call.setOrder(java.math.BigInteger.valueOf(order));
        call.setVisitNumber(java.math.BigInteger.valueOf(order));
        call.setAimedArrivalTime(aimedArrival);
        call.setExpectedArrivalTime(aimedArrival.plusMinutes(1));
        call.setAimedDepartureTime(aimedDeparture);
        call.setExpectedDepartureTime(aimedDeparture.plusMinutes(1));
        return call;
    }

    private static String row(ZonedDateTime departure, String stopId, int position, String datasetId) {
        return String.join(",",
                departure.format(DF_YYYYMMDD), departure.format(DF_HHMMSS), "LINE_AIMED", "A",
                stopId, PARENT_STOP, VEHICLE_JOURNEY_ID, String.valueOf(position), datasetId);
    }

    private static void assertSameInstant(ZonedDateTime expected, ZonedDateTime actual) {
        assertNotNull(actual);
        assertEquals(expected.toInstant(), actual.toInstant(), () -> "expected " + expected + " but was " + actual);
    }
}
