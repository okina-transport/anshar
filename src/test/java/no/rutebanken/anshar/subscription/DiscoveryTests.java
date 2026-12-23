package no.rutebanken.anshar.subscription;

import no.rutebanken.anshar.config.DiscoverySubscription;
import no.rutebanken.anshar.util.IDUtils;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

class DiscoveryTests {

    @Test
    void test_unique_consumer_address() {
        DiscoverySubscriptionCreator creator = new DiscoverySubscriptionCreator(null, null, null, null, null, null);
        List<String> monitoringRefs = List.of("test1", "test2", "test3");
        DiscoverySubscription parentSubscription = new DiscoverySubscription();
        parentSubscription.setDiscoveryType(SiriDataType.STOP_MONITORING);
        parentSubscription.setVersion("2.0");
        parentSubscription.setDatasetId("DAT1");
        parentSubscription.setSubscriptionIdBase("PARENT-ID");
        parentSubscription.setVendorBaseName("PARENT_VENDOR");
        parentSubscription.setServiceType(SubscriptionSetup.ServiceType.SOAP);
        parentSubscription.setRequestorRef("PARENT-REQ");
        parentSubscription.setChangeBeforeUpdatesSeconds(30);
        parentSubscription.setPreviewIntervalSeconds(10800);
        parentSubscription.setUrl("http://parentURL.com");


        List<SubscriptionSetup> createdSubs = creator.createSubscriptionsSetups(monitoringRefs, parentSubscription);
        Assertions.assertFalse(createdSubs.isEmpty());
        Assertions.assertEquals("null/2.0/ws/PARENT_VENDOR/PARENT-ID", createdSubs.getFirst().buildUrl());
    }

    @Test
    void test_no_duplicate_subscription_when_refs_fill_last_subscription() {
        DiscoverySubscriptionCreator creator = new DiscoverySubscriptionCreator(null, null, null, null, null, null);
        DiscoverySubscription parentSubscription = createParentSubscription();

        List<SubscriptionSetup> createdSubs = creator.createSubscriptionsSetups(createRefs(60), parentSubscription);
        Assertions.assertFalse(createdSubs.isEmpty());
        Assertions.assertEquals(2, createdSubs.stream().map(SubscriptionSetup::getSubscriptionId).distinct().count());

        createdSubs = creator.createSubscriptionsSetups(createRefs(61), parentSubscription);
        Assertions.assertEquals(3, createdSubs.size());
        Assertions.assertEquals(1, createdSubs.getLast().getStopMonitoringRefValues().size());
    }

    @Test
    void test_no_subscription_created_without_refs() {
        DiscoverySubscriptionCreator creator = new DiscoverySubscriptionCreator(null, null, null, null, null, null);

        List<SubscriptionSetup> createdSubs = creator.createSubscriptionsSetups(List.of(), createParentSubscription());
        Assertions.assertTrue(createdSubs.isEmpty());
    }

    @Test
    void test_override_aimed_departure_time_is_copied_to_children() {
        DiscoverySubscriptionCreator creator = new DiscoverySubscriptionCreator(null, null, null, null, null, null);
        DiscoverySubscription parentSubscription = createParentSubscription();

        Assertions.assertTrue(creator.createSubscriptionsSetups(createRefs(61), parentSubscription)
                .stream().noneMatch(SubscriptionSetup::isOverrideAimedDepartureTime));

        parentSubscription.setOverrideAimedDepartureTime(true);
        List<SubscriptionSetup> createdSubs = creator.createSubscriptionsSetups(createRefs(61), parentSubscription);

        Assertions.assertFalse(createdSubs.isEmpty());
        Assertions.assertTrue(createdSubs.stream().allMatch(SubscriptionSetup::isOverrideAimedDepartureTime));
    }

    @Test
    void test_sample_subscription_uses_example_stop_ref_for_stop_monitoring() {
        DiscoverySubscription parentSubscription = createParentSubscription();
        parentSubscription.setDiscoveryType(SiriDataType.STOP_MONITORING);

        SubscriptionSetup sample = createCreator().createSampleSubscriptionSetup(parentSubscription);

        Assertions.assertEquals(List.of("EXEMPLE_STOP_REF"), sample.getStopMonitoringRefValues());
    }

    @Test
    void test_sample_subscription_uses_example_line_ref_for_vm_and_et() {
        for (SiriDataType type : List.of(SiriDataType.VEHICLE_MONITORING, SiriDataType.ESTIMATED_TIMETABLE)) {
            DiscoverySubscription parentSubscription = createParentSubscription();
            parentSubscription.setDiscoveryType(type);

            SubscriptionSetup sample = createCreator().createSampleSubscriptionSetup(parentSubscription);

            Assertions.assertEquals(List.of("EXEMPLE_LINE_REF"), sample.getLineRefValues(), "type " + type);
        }
    }

    @Test
    void test_sample_subscription_has_inbound_address_in_consumer_address() {
        SubscriptionSetup sample = createCreator().createSampleSubscriptionSetup(createParentSubscription());

        // without the address, buildUrl() would silently produce "null/2.0/ws/..."
        Assertions.assertEquals(INBOUND_URL + "/2.0/ws/PARENT_VENDOR/PARENT-ID", sample.buildUrl());
    }

    @Test
    void test_sample_subscription_does_not_consume_internal_id_sequence() {
        DiscoverySubscriptionCreator creator = createCreator();

        long idBefore = IDUtils.getUniqueInternalIdForDiscoverySubscription();
        creator.createSampleSubscriptionSetup(createParentSubscription());
        long idAfter = IDUtils.getUniqueInternalIdForDiscoverySubscription();

        Assertions.assertEquals(idBefore + 1, idAfter);
    }

    @Test
    void test_sample_subscription_does_not_modify_parent_subscription() {
        DiscoverySubscription parentSubscription = createParentSubscription();
        parentSubscription.setCustomHeaders(new HashMap<>(Map.of("X-Test", "abc")));
        DiscoverySubscription parentCopy = createParentSubscription();
        parentCopy.setCustomHeaders(new HashMap<>(Map.of("X-Test", "abc")));

        createCreator().createSampleSubscriptionSetup(parentSubscription);

        Assertions.assertEquals(parentCopy, parentSubscription);
        Assertions.assertEquals(Map.of("X-Test", "abc"), parentSubscription.getCustomHeaders());
    }

    @Test
    void test_sample_subscription_is_same_as_real_child_except_ref_and_id() {
        DiscoverySubscriptionCreator creator = createCreator();
        DiscoverySubscription parentSubscription = createParentSubscription();
        parentSubscription.setCustomHeaders(new HashMap<>(Map.of("X-Test", "abc")));
        parentSubscription.setOverrideAimedDepartureTime(true);

        SubscriptionSetup sample = creator.createSampleSubscriptionSetup(parentSubscription);
        // real children get their address later, in SubscriptionInitializer
        SubscriptionSetup real = creator.createSubscriptionsSetups(List.of("EXEMPLE_STOP_REF"), parentSubscription).getFirst();
        real.setAddress(INBOUND_URL);

        Assertions.assertTrue(real.hasSameSubscriptionRequestConfig(sample));
        Assertions.assertEquals(real.getSubscriptionId(), sample.getSubscriptionId());
        Assertions.assertEquals(real.getName(), sample.getName());
        Assertions.assertEquals(real.getVendor(), sample.getVendor());
        Assertions.assertEquals(real.getUrlMap(), sample.getUrlMap());
        Assertions.assertEquals(real.getCustomHeaders(), sample.getCustomHeaders());
        Assertions.assertEquals(real.getVersion(), sample.getVersion());
        Assertions.assertEquals(real.getContentType(), sample.getContentType());
        Assertions.assertEquals(real.getServiceType(), sample.getServiceType());
        Assertions.assertEquals(real.getSubscriptionMode(), sample.getSubscriptionMode());
        Assertions.assertEquals(real.getOperatorNamespace(), sample.getOperatorNamespace());
        Assertions.assertEquals(real.getMappingAdapterId(), sample.getMappingAdapterId());
        Assertions.assertEquals(real.getHeartbeatInterval(), sample.getHeartbeatInterval());
        Assertions.assertEquals(real.getDurationOfSubscription(), sample.getDurationOfSubscription());
        Assertions.assertEquals(real.isOverrideAimedDepartureTime(), sample.isOverrideAimedDepartureTime());
        Assertions.assertEquals(real.buildUrl(), sample.buildUrl());
    }

    private static final String INBOUND_URL = "http://anshar.example";

    private static DiscoverySubscriptionCreator createCreator() {
        return new DiscoverySubscriptionCreator(null, null, null, null, null, INBOUND_URL);
    }

    private static List<String> createRefs(int nbOfRefs) {
        return IntStream.range(0, nbOfRefs).mapToObj(i -> "test" + i).toList();
    }

    private static DiscoverySubscription createParentSubscription() {
        DiscoverySubscription parentSubscription = new DiscoverySubscription();
        parentSubscription.setDiscoveryType(SiriDataType.STOP_MONITORING);
        parentSubscription.setVersion("2.0");
        parentSubscription.setDatasetId("DAT1");
        parentSubscription.setSubscriptionIdBase("PARENT-ID");
        parentSubscription.setVendorBaseName("PARENT_VENDOR");
        parentSubscription.setServiceType(SubscriptionSetup.ServiceType.SOAP);
        parentSubscription.setRequestorRef("PARENT-REQ");
        parentSubscription.setChangeBeforeUpdatesSeconds(30);
        parentSubscription.setPreviewIntervalSeconds(10800);
        parentSubscription.setUrl("http://parentURL.com");
        return parentSubscription;
    }
}
