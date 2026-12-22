package no.rutebanken.anshar.util;

import no.rutebanken.anshar.routes.outbound.model.OutSubscriptionIdentifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import uk.org.siri.siri21.*;

import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class SiriUtilsSubscriptionRefTest {

    private static final String SUBSCRIPTION_ID = "subscription-1";
    private static final String SUBSCRIBER_REF = "subscriber-1";
    private static final String REQUESTOR_REF = "requestor-1";

    @ParameterizedTest
    @NullAndEmptySource
    void subscriptionRefIsSetWithoutSubscriberRef(String subscriberRef) {
        Siri siri = siriWithAllDeliveryTypes();

        SiriUtils.setSubscriberAndSubscriptionRef(siri, new OutSubscriptionIdentifier(subscriberRef, SUBSCRIPTION_ID));

        List<AbstractServiceDeliveryStructure> deliveries = allDeliveries(siri);
        assertEquals(6, deliveries.size());
        for (AbstractServiceDeliveryStructure delivery : deliveries) {
            assertEquals(SUBSCRIPTION_ID, delivery.getSubscriptionRef().getValue(), delivery.getClass().getSimpleName());
            assertNull(delivery.getSubscriberRef(), delivery.getClass().getSimpleName());
        }
    }

    @Test
    void bothRefsAreSetWithSubscriberRef() {
        Siri siri = siriWithAllDeliveryTypes();

        SiriUtils.setSubscriberAndSubscriptionRef(siri, new OutSubscriptionIdentifier(SUBSCRIBER_REF, SUBSCRIPTION_ID));

        List<AbstractServiceDeliveryStructure> deliveries = allDeliveries(siri);
        assertEquals(6, deliveries.size());
        for (AbstractServiceDeliveryStructure delivery : deliveries) {
            assertEquals(SUBSCRIPTION_ID, delivery.getSubscriptionRef().getValue(), delivery.getClass().getSimpleName());
            assertEquals(SUBSCRIBER_REF, delivery.getSubscriberRef().getValue(), delivery.getClass().getSimpleName());
        }
    }

    @Test
    void siriWithoutServiceDeliveryIsUnchanged() {
        Siri siri = new Siri();

        assertSame(siri, SiriUtils.setSubscriberAndSubscriptionRef(siri, new OutSubscriptionIdentifier("", SUBSCRIPTION_ID)));
        assertNull(siri.getServiceDelivery());
    }

    /**
     * Deliveries initially hold the requestor ref as subscription ref, as the VM, SM and ET full deliveries do
     */
    private static Siri siriWithAllDeliveryTypes() {
        ServiceDelivery serviceDelivery = new ServiceDelivery();
        serviceDelivery.getStopMonitoringDeliveries().add(new StopMonitoringDeliveryStructure());
        serviceDelivery.getEstimatedTimetableDeliveries().add(new EstimatedTimetableDeliveryStructure());
        serviceDelivery.getVehicleMonitoringDeliveries().add(new VehicleMonitoringDeliveryStructure());
        serviceDelivery.getSituationExchangeDeliveries().add(new SituationExchangeDeliveryStructure());
        serviceDelivery.getGeneralMessageDeliveries().add(new GeneralMessageDeliveryStructure());
        serviceDelivery.getFacilityMonitoringDeliveries().add(new FacilityMonitoringDeliveryStructure());
        Siri siri = new Siri();
        siri.setServiceDelivery(serviceDelivery);

        for (AbstractServiceDeliveryStructure delivery : allDeliveries(siri)) {
            SubscriptionRefStructure requestorRef = new SubscriptionRefStructure();
            requestorRef.setValue(REQUESTOR_REF);
            delivery.setSubscriptionRef(requestorRef);
        }
        return siri;
    }

    private static List<AbstractServiceDeliveryStructure> allDeliveries(Siri siri) {
        ServiceDelivery serviceDelivery = siri.getServiceDelivery();
        return Stream.<List<? extends AbstractServiceDeliveryStructure>>of(
                        serviceDelivery.getStopMonitoringDeliveries(),
                        serviceDelivery.getEstimatedTimetableDeliveries(),
                        serviceDelivery.getVehicleMonitoringDeliveries(),
                        serviceDelivery.getSituationExchangeDeliveries(),
                        serviceDelivery.getGeneralMessageDeliveries(),
                        serviceDelivery.getFacilityMonitoringDeliveries())
                .<AbstractServiceDeliveryStructure>flatMap(List::stream)
                .toList();
    }
}
