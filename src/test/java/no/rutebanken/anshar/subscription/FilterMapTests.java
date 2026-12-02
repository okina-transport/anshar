package no.rutebanken.anshar.subscription;

import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.integration.SpringBootBaseTest;
import no.rutebanken.anshar.routes.mapping.StopPlaceUpdaterService;
import no.rutebanken.anshar.routes.outbound.ServerSubscriptionManager;
import no.rutebanken.anshar.routes.outbound.SiriHelper;
import no.rutebanken.anshar.routes.siri.handlers.OutboundIdMappingPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import uk.org.siri.siri21.*;

import java.util.Map;
import java.util.Set;

class FilterMapTests extends SpringBootBaseTest {

    private static final String LOC_DATASET = "FILTER_LOC_TEST";
    private static final String OTHER_DATASET = "FILTER_OTHER_TEST";
    private static final String LOC_MOBIITI_STOP = "MOBIITI:Quay:FILTER_LOC_1";

    @Autowired
    private SiriHelper siriHelper;

    @Autowired
    private SubscriptionConfig subscriptionConfig;

    @Autowired
    private StopPlaceUpdaterService stopPlaceUpdaterService;

    @AfterEach
    void removeLocTestData() {
        subscriptionConfig.getIdProcessingParameters().removeIf(params -> LOC_DATASET.equals(params.getDatasetId()) || OTHER_DATASET.equals(params.getDatasetId()));
        stopPlaceUpdaterService.getReverseStopPlaceMappings().remove(LOC_MOBIITI_STOP);
    }


    @Test
    public void test_VM_raw_line_without_id_processings_keeped() {
        SubscriptionRequest subscriptionRequest = new SubscriptionRequest();
        VehicleMonitoringSubscriptionStructure vmSubscription = new VehicleMonitoringSubscriptionStructure();
        VehicleMonitoringRequestStructure vmReqStructure = new VehicleMonitoringRequestStructure();
        LineRef lineRef = new LineRef();
        lineRef.setValue("3001");
        vmReqStructure.setLineRef(lineRef);
        vmSubscription.setVehicleMonitoringRequest(vmReqStructure);
        subscriptionRequest.getVehicleMonitoringSubscriptionRequests().add(vmSubscription);

        Map<Class, Set<String>> filterMap = siriHelper.getFilter(subscriptionRequest, OutboundIdMappingPolicy.ORIGINAL_ID, "DAT_WITHOUT_PROCESSING_ID");
        Assertions.assertFalse(filterMap.isEmpty());
        Assertions.assertTrue(filterMap.containsKey(LineRef.class));
        Assertions.assertTrue(filterMap.get(LineRef.class).contains("3001"));
    }

    @Test
    public void test_ET_raw_line_with_dataset_without_id_processings_keeped() {
        String dataset = "DAT_WITHOUT_PROCESSING_ID";

        SubscriptionRequest subscriptionRequest = new SubscriptionRequest();
        EstimatedTimetableSubscriptionStructure etSubscription = new EstimatedTimetableSubscriptionStructure();

        EstimatedTimetableRequestStructure etReqStructure = new EstimatedTimetableRequestStructure();
        EstimatedTimetableRequestStructure.Lines lines = new EstimatedTimetableRequestStructure.Lines();
        LineDirectionStructure lineDirection = new LineDirectionStructure();
        LineRef lineRef = new LineRef();
        lineRef.setValue("3001");
        lineDirection.setLineRef(lineRef);
        lines.getLineDirections().add(lineDirection);
        etReqStructure.setLines(lines);
        etSubscription.setEstimatedTimetableRequest(etReqStructure);
        subscriptionRequest.getEstimatedTimetableSubscriptionRequests().add(etSubscription);


        Map<String, Map<Class, Set<String>>> filterMapByDataset = siriHelper.getFiltersByDataset(subscriptionRequest, OutboundIdMappingPolicy.ORIGINAL_ID, dataset);
        Assertions.assertFalse(filterMapByDataset.isEmpty());
        Assertions.assertTrue(filterMapByDataset.containsKey(dataset));
        Assertions.assertTrue(filterMapByDataset.get(dataset).get(LineRef.class).contains("3001"));
    }


    @Test
    public void test_ET_raw_line_without_dataset_without_id_processings_keeped() {


        SubscriptionRequest subscriptionRequest = new SubscriptionRequest();
        EstimatedTimetableSubscriptionStructure etSubscription = new EstimatedTimetableSubscriptionStructure();

        EstimatedTimetableRequestStructure etReqStructure = new EstimatedTimetableRequestStructure();
        EstimatedTimetableRequestStructure.Lines lines = new EstimatedTimetableRequestStructure.Lines();
        LineDirectionStructure lineDirection = new LineDirectionStructure();
        LineRef lineRef = new LineRef();
        lineRef.setValue("3001");
        lineDirection.setLineRef(lineRef);
        lines.getLineDirections().add(lineDirection);
        etReqStructure.setLines(lines);
        etSubscription.setEstimatedTimetableRequest(etReqStructure);
        subscriptionRequest.getEstimatedTimetableSubscriptionRequests().add(etSubscription);


        Map<String, Map<Class, Set<String>>> filterMapByDataset = siriHelper.getFiltersByDataset(subscriptionRequest, OutboundIdMappingPolicy.ORIGINAL_ID, null);
        Assertions.assertFalse(filterMapByDataset.isEmpty());
        Assertions.assertTrue(filterMapByDataset.containsKey(ServerSubscriptionManager.DEFAULT_DATASET));
        Assertions.assertTrue(filterMapByDataset.get(ServerSubscriptionManager.DEFAULT_DATASET).get(LineRef.class).contains("3001"));
    }


    @Test
    public void test_SM_original_id_without_output_suffix_reverted_with_request_dataset() {
        addLocStopIdProcessing();

        Map<Class, Set<String>> filterMap = siriHelper.getFilter(createSmSubscriptionRequest(LOC_DATASET + ":Quay:278200"), OutboundIdMappingPolicy.ORIGINAL_ID, LOC_DATASET);

        Assertions.assertEquals(Set.of("278200"), filterMap.get(MonitoringRefStructure.class));
    }

    @Test
    public void test_SM_original_id_with_output_suffix_reverted() {
        addLocStopIdProcessing();

        Map<Class, Set<String>> filterMap = siriHelper.getFilter(createSmSubscriptionRequest(LOC_DATASET + ":Quay:278200:LOC"), OutboundIdMappingPolicy.ORIGINAL_ID, LOC_DATASET);

        Assertions.assertEquals(Set.of("278200"), filterMap.get(MonitoringRefStructure.class));
    }

    @Test
    public void test_SM_mobiiti_id_reverted_with_provider_dataset_when_output_suffix() {
        addLocStopIdProcessing();
        stopPlaceUpdaterService.addStopPlaceReverseMappings(Map.of(LOC_MOBIITI_STOP, Set.of(LOC_DATASET + ":Quay:278200")));

        Map<Class, Set<String>> filterMap = siriHelper.getFilter(createSmSubscriptionRequest(LOC_MOBIITI_STOP), OutboundIdMappingPolicy.DEFAULT, null);

        Assertions.assertEquals(Set.of("278200"), filterMap.get(MonitoringRefStructure.class));
    }

    @Test
    public void test_SM_request_dataset_ignored_when_id_has_not_its_output_prefix() {
        addLocStopIdProcessing();
        IdProcessingParameters otherParams = new IdProcessingParameters();
        otherParams.setDatasetId(OTHER_DATASET);
        otherParams.setObjectType(ObjectType.STOP);
        otherParams.setInputPrefixToRemove("SAE_");
        otherParams.setOutputPrefixToAdd(OTHER_DATASET + ":Quay:");
        subscriptionConfig.getIdProcessingParameters().add(otherParams);

        // id of LOC_DATASET requested with datasetId OTHER_DATASET : OTHER_DATASET rules must not be applied
        Map<Class, Set<String>> filterMap = siriHelper.getFilter(createSmSubscriptionRequest(LOC_DATASET + ":Quay:278200:LOC"), OutboundIdMappingPolicy.ORIGINAL_ID, OTHER_DATASET);

        Assertions.assertEquals(Set.of("278200"), filterMap.get(MonitoringRefStructure.class));
    }

    @Test
    public void test_SM_default_policy_id_unknown_by_stop_mapping_reverted_with_request_dataset() {
        addLocStopIdProcessing();

        Map<Class, Set<String>> filterMap = siriHelper.getFilter(createSmSubscriptionRequest(LOC_DATASET + ":Quay:RT_ONLY_1"), OutboundIdMappingPolicy.DEFAULT, LOC_DATASET);

        Assertions.assertEquals(Set.of("RT_ONLY_1"), filterMap.get(MonitoringRefStructure.class));
    }

    private void addLocStopIdProcessing() {
        IdProcessingParameters stopParams = new IdProcessingParameters();
        stopParams.setDatasetId(LOC_DATASET);
        stopParams.setObjectType(ObjectType.STOP);
        stopParams.setOutputPrefixToAdd(LOC_DATASET + ":Quay:");
        stopParams.setOutputSuffixToAdd(":LOC");
        subscriptionConfig.getIdProcessingParameters().add(stopParams);
    }

    private SubscriptionRequest createSmSubscriptionRequest(String monitoringRefValue) {
        SubscriptionRequest subscriptionRequest = new SubscriptionRequest();
        StopMonitoringSubscriptionStructure smSubscription = new StopMonitoringSubscriptionStructure();
        StopMonitoringRequestStructure smReqStructure = new StopMonitoringRequestStructure();
        MonitoringRefStructure monitoringRef = new MonitoringRefStructure();
        monitoringRef.setValue(monitoringRefValue);
        smReqStructure.setMonitoringRef(monitoringRef);
        smSubscription.setStopMonitoringRequest(smReqStructure);
        subscriptionRequest.getStopMonitoringSubscriptionRequests().add(smSubscription);
        return subscriptionRequest;
    }

}
