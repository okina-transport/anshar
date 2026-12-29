package no.rutebanken.anshar.routes.outbound;

import no.rutebanken.anshar.routes.siri.helpers.SiriObjectFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import uk.org.siri.siri21.*;

import java.time.Instant;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class SiriHelperSplitDeliveriesTest {

    private static final String SUBSCRIPTION_ID = "subscription-1";
    private static final String PRODUCER_REF = "producer-1";
    private static final String REQUEST_MESSAGE_REF = "request-message-1";

    private static final SiriObjectFactory FACTORY = new SiriObjectFactory(Instant.now());

    private final SiriHelper siriHelper = new SiriHelper(FACTORY);

    static Stream<Arguments> payloads() {
        return Stream.of(
                payload("SX", FACTORY.createSXServiceDelivery(List.of(new PtSituationElement(), new PtSituationElement()), null, REQUEST_MESSAGE_REF),
                        ServiceDelivery::getSituationExchangeDeliveries),
                payload("VM", FACTORY.createVMServiceDelivery(List.of(new VehicleActivityStructure(), new VehicleActivityStructure()), null, REQUEST_MESSAGE_REF),
                        ServiceDelivery::getVehicleMonitoringDeliveries),
                payload("ET", FACTORY.createETServiceDelivery(List.of(new EstimatedVehicleJourney(), new EstimatedVehicleJourney()), null, REQUEST_MESSAGE_REF),
                        ServiceDelivery::getEstimatedTimetableDeliveries),
                payload("SM", FACTORY.createSMServiceDelivery(List.of(new MonitoredStopVisit(), new MonitoredStopVisit()), null, REQUEST_MESSAGE_REF),
                        ServiceDelivery::getStopMonitoringDeliveries),
                payload("SM cancellations", FACTORY.createSMServiceDelivery(List.of(new MonitoredStopVisitCancellation(), new MonitoredStopVisitCancellation()), null, REQUEST_MESSAGE_REF),
                        ServiceDelivery::getStopMonitoringDeliveries),
                payload("GM and GM cancellations", FACTORY.createGMServiceDelivery(List.of(new GeneralMessage(), new GeneralMessageCancellation()), null, REQUEST_MESSAGE_REF),
                        ServiceDelivery::getGeneralMessageDeliveries),
                payload("FM", FACTORY.createFMServiceDelivery(List.of(new FacilityConditionStructure(), new FacilityConditionStructure()), null, REQUEST_MESSAGE_REF),
                        ServiceDelivery::getFacilityMonitoringDeliveries)
        );
    }

    private static Arguments payload(String label, Siri siri, Function<ServiceDelivery, List<? extends AbstractServiceDeliveryStructure>> deliveries) {
        RequestorRef producerRef = new RequestorRef();
        producerRef.setValue(PRODUCER_REF);
        siri.getServiceDelivery().setProducerRef(producerRef);
        return Arguments.of(label, siri, deliveries);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("payloads")
    void subscriptionRefIsTheSubscriptionId(String label, Siri siri, Function<ServiceDelivery, List<? extends AbstractServiceDeliveryStructure>> deliveries) {
        assertRefs(siriHelper.splitDeliveries(siri, 1, SUBSCRIPTION_ID), deliveries, SUBSCRIPTION_ID);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("payloads")
    void subscriptionRefFallsBackToProducerRefWithoutSubscriptionId(String label, Siri siri, Function<ServiceDelivery, List<? extends AbstractServiceDeliveryStructure>> deliveries) {
        assertRefs(siriHelper.splitDeliveries(siri, 1), deliveries, PRODUCER_REF);
    }

    @Test
    void noSubscriptionRefWithoutSubscriptionIdNorProducerRef() {
        Siri siri = FACTORY.createSXServiceDelivery(List.of(new PtSituationElement()), null, null);
        siri.getServiceDelivery().setProducerRef(null);

        List<Siri> result = siriHelper.splitDeliveries(siri, 1);

        assertEquals(1, result.size());
        assertNull(result.getFirst().getServiceDelivery().getSituationExchangeDeliveries().getFirst().getSubscriptionRef());
    }

    private static void assertRefs(List<Siri> result, Function<ServiceDelivery, List<? extends AbstractServiceDeliveryStructure>> deliveries, String expectedSubscriptionRef) {
        assertEquals(2, result.size());
        for (Siri siri : result) {
            ServiceDelivery serviceDelivery = siri.getServiceDelivery();
            assertEquals(REQUEST_MESSAGE_REF, serviceDelivery.getRequestMessageRef().getValue());

            List<? extends AbstractServiceDeliveryStructure> structures = deliveries.apply(serviceDelivery);
            assertEquals(1, structures.size());
            assertEquals(expectedSubscriptionRef, structures.getFirst().getSubscriptionRef().getValue());
            assertEquals(REQUEST_MESSAGE_REF, structures.getFirst().getRequestMessageRef().getValue());
        }
    }
}
