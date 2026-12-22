/*
 * Licensed under the EUPL, Version 1.2 or – as soon they will be approved by
 * the European Commission - subsequent versions of the EUPL (the "Licence");
 * You may not use this work except in compliance with the Licence.
 * You may obtain a copy of the Licence at:
 *
 *   https://joinup.ec.europa.eu/software/page/eupl
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the Licence is distributed on an "AS IS" basis,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the Licence for the specific language governing permissions and
 * limitations under the Licence.
 */

package no.rutebanken.anshar.routes.outbound;

import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.data.DiscoveryCache;
import no.rutebanken.anshar.data.EstimatedTimetables;
import no.rutebanken.anshar.data.MonitoredStopVisits;
import no.rutebanken.anshar.data.Situations;
import no.rutebanken.anshar.data.VehicleActivities;
import no.rutebanken.anshar.data.util.CustomStringUtils;
import no.rutebanken.anshar.routes.mapping.OutputExternalIdsService;
import no.rutebanken.anshar.routes.mapping.ParkingIdsService;
import no.rutebanken.anshar.routes.mapping.StopPlaceUpdaterService;
import no.rutebanken.anshar.routes.siri.handlers.OutboundIdMappingPolicy;
import no.rutebanken.anshar.routes.siri.helpers.SiriObjectFactory;
import no.rutebanken.anshar.routes.siri.transformer.SiriValueTransformer;
import no.rutebanken.anshar.routes.siri.transformer.impl.OutboundIdAdapter;
import no.rutebanken.anshar.subscription.SubscriptionConfig;
import no.rutebanken.anshar.util.IDUtils;
import no.rutebanken.anshar.util.SiriUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.entur.siri.validator.SiriValidator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import uk.org.siri.siri21.*;

import java.util.*;
import java.util.stream.Collectors;

import static no.rutebanken.anshar.routes.outbound.ServerSubscriptionManager.DEFAULT_DATASET;

@SuppressWarnings("unchecked")
@Component
public class SiriHelper {
    public static final String FALLBACK_SIRI_VERSION = "2.1";
    private static final Logger logger = LoggerFactory.getLogger(SiriHelper.class);


    @Autowired
    private Situations situations;

    @Autowired
    private VehicleActivities vehicleActivities;

    @Autowired
    private EstimatedTimetables estimatedTimetables;

    @Autowired
    private MonitoredStopVisits monitoredStopVisits;

    @Autowired
    private StopPlaceUpdaterService stopPlaceUpdaterService;

    @Autowired
    private ParkingIdsService parkingIdsService;

    @Autowired
    private SubscriptionConfig subscriptionConfig;

    private final SiriObjectFactory siriObjectFactory;

    @Autowired
    OutputExternalIdsService outputExternalIdsService;

    @Autowired
    private SubscriptionConfig incomingSubscriptionConfig;

    @Autowired
    private DiscoveryCache discoveryCache;


    public SiriHelper(@Autowired SiriObjectFactory siriObjectFactory) {
        this.siriObjectFactory = siriObjectFactory;
    }


    public Map<Class, Set<String>> getFilter(SubscriptionRequest subscriptionRequest, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {
        if (CollectionUtils.isNotEmpty(subscriptionRequest.getSituationExchangeSubscriptionRequests())) {
            return getFilter(subscriptionRequest.getSituationExchangeSubscriptionRequests().getFirst());
        } else if (CollectionUtils.isNotEmpty(subscriptionRequest.getVehicleMonitoringSubscriptionRequests())) {
            return getFilter(subscriptionRequest.getVehicleMonitoringSubscriptionRequests().getFirst(), outboundIdMappingPolicy, datasetId);
        } else if (CollectionUtils.isNotEmpty(subscriptionRequest.getStopMonitoringSubscriptionRequests())) {
            return getFilter(subscriptionRequest.getStopMonitoringSubscriptionRequests().getFirst(), outboundIdMappingPolicy, datasetId);
        } else if (CollectionUtils.isNotEmpty(subscriptionRequest.getGeneralMessageSubscriptionRequests())) {
            return getFilter(subscriptionRequest.getGeneralMessageSubscriptionRequests().getFirst(), outboundIdMappingPolicy, datasetId);
        } else if (CollectionUtils.isNotEmpty(subscriptionRequest.getFacilityMonitoringSubscriptionRequests())) {
            return getFilter(subscriptionRequest.getFacilityMonitoringSubscriptionRequests().getFirst());
        }

        return new HashMap<>();
    }

    public Map<String, Map<Class, Set<String>>> getFiltersByDataset(SubscriptionRequest subscriptionRequest, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {

        if (subscriptionRequest.getEstimatedTimetableSubscriptionRequests() == null || subscriptionRequest.getEstimatedTimetableSubscriptionRequests().size() == 0) {
            // Currently only ET handles values/filterMap by dataset. will be modified progressively to handle all kind of Siri
            return null;
        }

        List<EstimatedTimetableSubscriptionStructure> estimatedTimetableSubscriptionRequests = subscriptionRequest.getEstimatedTimetableSubscriptionRequests();

        Map<String, Map<Class, Set<String>>> filterMapByDataset = new HashMap<>();
        for (EstimatedTimetableSubscriptionStructure estimatedTimetableSubscriptionRequest : estimatedTimetableSubscriptionRequests) {

            if (estimatedTimetableSubscriptionRequest.getEstimatedTimetableRequest().getLines() == null) {
                continue;
            }

            for (LineDirectionStructure lineDirection : estimatedTimetableSubscriptionRequest.getEstimatedTimetableRequest().getLines().getLineDirections()) {
                String rawLineRef = lineDirection.getLineRef().getValue();
                HashSet<String> searchedIds = new HashSet<>(Collections.singleton(rawLineRef));
                String currentDataset;
                if (datasetId == null) {
                    currentDataset = incomingSubscriptionConfig.findDatasetFromSearch(searchedIds, ObjectType.LINE).orElse(DEFAULT_DATASET);
                } else {
                    currentDataset = datasetId;
                }

                Set<String> linerefValues = revertLineIds(outboundIdMappingPolicy, searchedIds, currentDataset);
                if (linerefValues.isEmpty()) {
                    // unable to revert. Subscription on raw id withoutIdProcessingParameters. Need to keep the raw id
                    linerefValues = searchedIds;
                }
                Map<Class, Set<String>> currentFilterMapByDataset;
                if (filterMapByDataset.containsKey(currentDataset)) {
                    currentFilterMapByDataset = filterMapByDataset.get(currentDataset);
                } else {
                    currentFilterMapByDataset = new HashMap<>();
                    filterMapByDataset.put(currentDataset, currentFilterMapByDataset);
                }

                if (currentFilterMapByDataset.containsKey(LineRef.class)) {
                    currentFilterMapByDataset.get(LineRef.class).addAll(linerefValues);
                } else {
                    currentFilterMapByDataset.put(LineRef.class, linerefValues);
                }
            }
        }

        return filterMapByDataset;
    }

    private Map<Class, Set<String>> getFilter(FacilityMonitoringSubscriptionStructure facilityMonitoringSubscriptionStructure) {
        Map<Class, Set<String>> filterMap = new HashMap<>();

        List<FacilityRef> requestedFacilities = facilityMonitoringSubscriptionStructure.getFacilityMonitoringRequest().getFacilityReves();

        Set<String> requestedFacilitiesSet = requestedFacilities.stream()
                .map(FacilityRef::getValue)
                .collect(Collectors.toSet());

        if (facilityMonitoringSubscriptionStructure.getFacilityMonitoringRequest().getSiteRef() != null) {
            // SiteRef filtering is done by FacilityRef as well atm
            requestedFacilitiesSet.add(facilityMonitoringSubscriptionStructure.getFacilityMonitoringRequest().getSiteRef().getValue());
        }

        requestedFacilitiesSet = requestedFacilitiesSet.stream()
                .map(requestedFacility -> parkingIdsService.getOriginalParkingIdByNetexId(requestedFacility).orElse(requestedFacility))
                .collect(Collectors.toSet());

        if (!requestedFacilitiesSet.isEmpty()) {
            filterMap.put(FacilityRef.class, requestedFacilitiesSet);
        }

        return filterMap;
    }


    private Map<Class, Set<String>> getFilter(GeneralMessageSubscriptionStructure generalMessageSubscriptionStructure, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {

        Map<Class, Set<String>> filterMap = new HashMap<>();

        List<InfoChannelRefStructure> requestedChennels = generalMessageSubscriptionStructure.getGeneralMessageRequest().getInfoChannelReves();


        Set<String> requestedChannels = requestedChennels.stream()
                .map(InfoChannelRefStructure::getValue)
                .collect(Collectors.toSet());

        Map<ObjectType, Optional<IdProcessingParameters>> idProcessingParams = subscriptionConfig.buildIdProcessingParamsFromDataset(datasetId);

        if (!requestedChannels.isEmpty()) {
            filterMap.put(InfoChannel.class, requestedChannels);
        }

        return filterMap;


    }

    private Map<Class, Set<String>> getFilter(SituationExchangeSubscriptionStructure subscriptionStructure) {
        SituationExchangeRequestStructure situationExchangeRequest = subscriptionStructure.getSituationExchangeRequest();

        Map<Class, Set<String>> filterMap = new HashMap<>();
        List<LineRef> lineReves = situationExchangeRequest.getLineReves();
        if (lineReves != null) {
            Set<String> linerefValues = new HashSet<>();

            lineReves.forEach(ref -> linerefValues.add(ref.getValue()));

            filterMap.put(LineRef.class, linerefValues);
        }
        return filterMap;
    }


    private Map<Class, Set<String>> getFilter(VehicleMonitoringSubscriptionStructure subscriptionStructure, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {
        VehicleMonitoringRequestStructure vehicleMonitoringRequest = subscriptionStructure.getVehicleMonitoringRequest();

        Map<Class, Set<String>> filterMap = new HashMap<>();

        LineRef lineRef = vehicleMonitoringRequest.getLineRef();
        if (lineRef != null) {
            String rawLineValue = lineRef.getValue();
            Set<String> searchedValues = new HashSet<>();
            searchedValues.add(rawLineValue);
            Set<String> linerefValues = revertLineIds(outboundIdMappingPolicy, searchedValues, datasetId);
            if (linerefValues.isEmpty()) {
                // lines can't be reverted, happens when no idProcessings are defined. need to keep rawId
                linerefValues.add(rawLineValue);
            }

            filterMap.put(LineRef.class, linerefValues);
        }
        return filterMap;
    }

    public Set<String> revertLineIds(OutboundIdMappingPolicy outboundIdMappingPolicy, Set<String> rawLineValues, String datasetId) {
        Set<String> processedLineValues = new HashSet<>();
        if (rawLineValues == null || rawLineValues.isEmpty()) {
            return processedLineValues;
        }

        if (OutboundIdMappingPolicy.ALT_ID.equals(outboundIdMappingPolicy)) {
            Optional<IdProcessingParameters> idProcessingOpt = subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.LINE);
            for (String rawLineValue : rawLineValues) {
                List<String> originalIdLines = outputExternalIdsService.getReverseAltIdLines(datasetId, rawLineValue);

                if (idProcessingOpt.isPresent()) {
                    IdProcessingParameters idProcessing = idProcessingOpt.get();
                    originalIdLines = originalIdLines.stream()
                            .map(idProcessing::revertTransformationToString)
                            .collect(Collectors.toList());

                }
                processedLineValues.addAll(originalIdLines);
            }
        } else {
            Optional<String> datasetOpt = subscriptionConfig.findDatasetFromSearch(rawLineValues, ObjectType.LINE);
            if (datasetOpt.isPresent()) {
                Optional<IdProcessingParameters> idProcLineOpt = subscriptionConfig.getIdParametersForDataset(datasetOpt.get(), ObjectType.LINE);
                processedLineValues = IDUtils.revertMonitoringRefs(rawLineValues, idProcLineOpt);
            }
        }
        return processedLineValues;
    }


    /**
     * Returns optional filters for stopMonitoringSubscription
     *
     * @param stopMonitoringSubscription
     * @return
     */
    public Map<Class, Set<String>> getFilter(StopMonitoringSubscriptionStructure stopMonitoringSubscription, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {
        Map<Class, Set<String>> filterMap = new HashMap<>();
        Set<String> stopPointRefValues = new HashSet<>();


        String requestedId = stopMonitoringSubscription.getStopMonitoringRequest().getMonitoringRef().getValue();
        Collection<String> originalRequestedIds = Collections.singletonList(requestedId);
        if (OutboundIdMappingPolicy.DEFAULT.equals(outboundIdMappingPolicy)) {
            originalRequestedIds = stopPlaceUpdaterService.getReverseWithoutDatasetId(requestedId);
            if (originalRequestedIds.isEmpty()) {
                originalRequestedIds = Collections.singletonList(requestedId);
            }
        } else if (OutboundIdMappingPolicy.ALT_ID.equals(outboundIdMappingPolicy)) {
            originalRequestedIds = outputExternalIdsService.getReverseAltIdStop(datasetId, requestedId);
        }

        for (String originalRequestedId : originalRequestedIds) {
            Optional<String> guessedDataset = resolveStopDataset(originalRequestedId, outboundIdMappingPolicy, datasetId);
            if (guessedDataset.isEmpty()) {
                stopPointRefValues.add(originalRequestedId);
                continue;
            }

            Optional<IdProcessingParameters> idProcessingParams = subscriptionConfig.getIdParametersForDataset(guessedDataset.get(), ObjectType.STOP);
            String revertedMonitoringRef = IDUtils.revertMonitoringRef(originalRequestedId, idProcessingParams);
            revertedMonitoringRef = CustomStringUtils.revertChouetteIdTransformation(revertedMonitoringRef);
            stopPointRefValues.add(revertedMonitoringRef);
        }

        filterMap.put(MonitoringRefStructure.class, stopPointRefValues);

        if (stopMonitoringSubscription.getStopMonitoringRequest().getLineRef() != null) {
            String lineRefValue = stopMonitoringSubscription.getStopMonitoringRequest().getLineRef().getValue();
            Set<String> lineRefs = new HashSet<>();
            Set<String> rawLines = Collections.singleton(lineRefValue);
            Set<String> revertedLines = revertLineIds(outboundIdMappingPolicy, rawLines, datasetId);

            if (revertedLines.isEmpty()) {
                lineRefs.add(lineRefValue);
            } else {
                lineRefs.addAll(revertedLines);
            }

            filterMap.put(LineRef.class, lineRefs);
        }

        return filterMap;
    }

    private Optional<String> resolveStopDataset(String stopId, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {
        if (OutboundIdMappingPolicy.DEFAULT.equals(outboundIdMappingPolicy) && stopId.contains(":")) {
            String providerDataset = stopId.split(":")[0];
            if (startsWithStopOutputPrefix(stopId, providerDataset)) {
                return Optional.of(providerDataset);
            }
        }

        if (StringUtils.isNotBlank(datasetId) && !datasetId.contains(",") && startsWithStopOutputPrefix(stopId, datasetId.trim())) {
            return Optional.of(datasetId.trim());
        }

        return subscriptionConfig.findDatasetFromSearch(stopId, ObjectType.STOP);
    }

    private boolean startsWithStopOutputPrefix(String stopId, String datasetId) {
        return subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.STOP)
                .map(IdProcessingParameters::getOutputPrefixToAdd)
                .filter(StringUtils::isNotEmpty)
                .map(prefix -> stopId.startsWith(prefix) || stopId.startsWith(prefix.replace(":Quay:", ":StopPlace:")))
                .orElse(false);
    }

    public boolean isKnownRealtimeStop(String stopId, String datasetId) {
        Set<String> datasets = StringUtils.isNotBlank(datasetId)
                ? SiriUtils.generateDatasetListFromHeader(datasetId).stream().map(String::trim).collect(Collectors.toSet())
                : subscriptionConfig.getIdProcessingParameters().stream()
                .filter(params -> ObjectType.STOP.equals(params.getObjectType()))
                .map(IdProcessingParameters::getDatasetId)
                .filter(dataset -> startsWithStopOutputPrefix(stopId, dataset))
                .collect(Collectors.toSet());

        for (String dataset : datasets) {
            Optional<IdProcessingParameters> idProcessingParams = subscriptionConfig.getIdParametersForDataset(dataset, ObjectType.STOP);
            if (idProcessingParams.isPresent() && !isInAcceptedStopFormat(stopId, idProcessingParams.get())) {
                continue;
            }
            String storedId = CustomStringUtils.revertChouetteIdTransformation(IDUtils.revertMonitoringRef(stopId, idProcessingParams));
            if (discoveryCache.isRealtimeStop(dataset, storedId)) {
                return true;
            }
        }
        return false;
    }

    private boolean isInAcceptedStopFormat(String stopId, IdProcessingParameters idProcessingParams) {
        String prefix = idProcessingParams.getOutputPrefixToAdd();
        String suffix = idProcessingParams.getOutputSuffixToAdd();
        boolean prefixOk = StringUtils.isEmpty(prefix) || stopId.startsWith(prefix) || stopId.startsWith(prefix.replace(":Quay:", ":StopPlace:"));
        boolean suffixOk = StringUtils.isEmpty(suffix) || !stopId.endsWith(suffix);
        return prefixOk && suffixOk;
    }


    public Map<ObjectType, Optional<IdProcessingParameters>> getIdProcessingParamsFromSubscription(StopMonitoringSubscriptionStructure stopMonitoringSubscription, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {

        String requestedId = stopMonitoringSubscription.getStopMonitoringRequest().getMonitoringRef().getValue();
        List<String> originalRequestedIds = new ArrayList<>();
        if (OutboundIdMappingPolicy.DEFAULT.equals(outboundIdMappingPolicy)) {
            originalRequestedIds = stopPlaceUpdaterService.canBeReverted(requestedId, datasetId) ? stopPlaceUpdaterService.getReverse(requestedId, datasetId) : Arrays.asList(requestedId);
        }

        HashSet<String> requestedIds = new HashSet<>(originalRequestedIds);

        return subscriptionConfig.buildIdProcessingParams(datasetId, requestedIds, ObjectType.STOP);
    }


    public Set<String> getDatasetsFromSubscription(StopMonitoringSubscriptionStructure stopMonitoringSubscription, OutboundIdMappingPolicy outboundIdMappingPolicy) {
        Set<String> datasets = new HashSet<>();

        String requestedId = stopMonitoringSubscription.getStopMonitoringRequest().getMonitoringRef().getValue();
        if (OutboundIdMappingPolicy.DEFAULT.equals(outboundIdMappingPolicy)) {
            // ids with format : MOBIITI:Quay:xxx . We need to get provider ids with format : PROV1:Quay:xxx to get the datasetId
            Collection<String> providerIds = stopPlaceUpdaterService.getReverseWithoutDatasetId(requestedId);
            for (String providerId : providerIds) {
                datasets.add(providerId.split(":")[0]);
            }
            if (providerIds.isEmpty()) {
                resolveStopDataset(requestedId, outboundIdMappingPolicy, null).ifPresent(datasets::add);
            }
        } else {
            // id with format : PROV1:Quay:xxx. We wan recover the datasetId
            datasets.add(requestedId.split(":")[0]);
        }
        return datasets;
    }

    public Map<ObjectType, Optional<IdProcessingParameters>> getIdProcessingParamsFromSubscription(VehicleMonitoringSubscriptionStructure vehMonitoringSubscription, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {

        if (StringUtils.isNotEmpty(datasetId)) {
            return subscriptionConfig.buildIdProcessingParamsFromDataset(datasetId);
        } else if (vehMonitoringSubscription.getVehicleMonitoringRequest().getLineRef() != null) {
            String requestedId = vehMonitoringSubscription.getVehicleMonitoringRequest().getLineRef().getValue();

            Set<String> requestedIds = new HashSet<>();
            requestedIds.add(requestedId);
            return subscriptionConfig.buildIdProcessingParams(datasetId, requestedIds, ObjectType.LINE);
        }

        return new HashMap<>();
    }

    public Map<ObjectType, Optional<IdProcessingParameters>> getIdProcessingParamsFromDataset(String datasetId) {
        return subscriptionConfig.buildIdProcessingParamsFromDataset(datasetId);
    }


    public Map<ObjectType, Optional<IdProcessingParameters>> getIdProcessingParamsFromSubscription(EstimatedTimetableSubscriptionStructure estimatedTimetableSubscription, OutboundIdMappingPolicy outboundIdMappingPolicy, String datasetId) {

        Set<String> requestedIds = new HashSet<>();
        if (estimatedTimetableSubscription.getEstimatedTimetableRequest().getLines() != null) {
            for (LineDirectionStructure lineDirection : estimatedTimetableSubscription.getEstimatedTimetableRequest().getLines().getLineDirections()) {
                requestedIds.add(lineDirection.getLineRef().getValue());
            }
        }

        return subscriptionConfig.buildIdProcessingParams(datasetId, requestedIds, ObjectType.LINE);
    }


    public Set<String> getLineFiltersForDatasetId(OutboundSubscriptionSetup subscriptionRequest, String datasetId) {
        Set<String> results = new HashSet<>();
        if (subscriptionRequest.getFilterMap() != null && subscriptionRequest.getFilterMap().containsKey(LineRef.class)) {
            results.addAll(subscriptionRequest.getFilterMap().get(LineRef.class));
        }

        if (subscriptionRequest.getFilterMapByDataset() != null && !subscriptionRequest.getFilterMapByDataset().isEmpty()) {
            if (subscriptionRequest.getFilterMapByDataset().containsKey(datasetId) &&
                    subscriptionRequest.getFilterMapByDataset().get(datasetId).containsKey(LineRef.class)) {
                results.addAll(subscriptionRequest.getFilterMapByDataset().get(datasetId).get(LineRef.class));
            }

            if (subscriptionRequest.getFilterMapByDataset().containsKey(DEFAULT_DATASET) &&
                    subscriptionRequest.getFilterMapByDataset().get(DEFAULT_DATASET).containsKey(LineRef.class)) {
                results.addAll(subscriptionRequest.getFilterMapByDataset().get(DEFAULT_DATASET).get(LineRef.class));
            }
        }
        return results;
    }


    public Set<String> getSearchedStopIds(OutboundSubscriptionSetup subscriptionRequest) {
        Set<String> searchedStopIds = new HashSet<>();

        if (subscriptionRequest.getFilterMap() != null && subscriptionRequest.getFilterMap().containsKey(MonitoringRefStructure.class)) {
            searchedStopIds.addAll(subscriptionRequest.getFilterMap().get(MonitoringRefStructure.class));
        }

        if (subscriptionRequest.getFilterMapByDataset() != null) {
            for (Map<Class, Set<String>> entry : subscriptionRequest.getFilterMapByDataset().values()) {
                if (entry.containsKey(MonitoringRefStructure.class)) {
                    searchedStopIds.addAll(entry.get(MonitoringRefStructure.class));
                }
            }
        }

        return searchedStopIds;
    }

    public List<Siri> splitDeliveries(Siri payload, int maximumSizePerDelivery) {
        return splitDeliveries(payload, maximumSizePerDelivery, null);
    }

    public List<Siri> splitDeliveries(Siri payload, int maximumSizePerDelivery, String subscriptionId) {

        List<Siri> siriList = new ArrayList<>();

        if (payload.getServiceDelivery() == null) {
            siriList.add(payload);
            return siriList;
        }

        MessageRefStructure requestMessageRef = payload.getServiceDelivery().getRequestMessageRef();
        String requestMessageRefValue = null;
        if (requestMessageRef != null) {
            requestMessageRefValue = requestMessageRef.getValue();
        }
        String subscriptionRef = resolveSubscriptionRef(payload.getServiceDelivery(), subscriptionId);

        if (CollectionUtils.isNotEmpty(payload.getServiceDelivery().getSituationExchangeDeliveries())) {

            List<PtSituationElement> situationElementList = payload.getServiceDelivery()
                    .getSituationExchangeDeliveries().getFirst()
                    .getSituations()
                    .getPtSituationElements();

            List<List> sxList = splitList(situationElementList, maximumSizePerDelivery);

            for (List<PtSituationElement> list : sxList) {
                siriList.add(siriObjectFactory.createSXServiceDelivery(list, subscriptionRef, requestMessageRefValue));
            }

        } else if (CollectionUtils.isNotEmpty(payload.getServiceDelivery().getVehicleMonitoringDeliveries())) {

            List<VehicleActivityStructure> vehicleActivities = payload.getServiceDelivery()
                    .getVehicleMonitoringDeliveries().getFirst()
                    .getVehicleActivities();

            List<List> vmList = splitList(vehicleActivities, maximumSizePerDelivery);

            for (List<VehicleActivityStructure> list : vmList) {
                siriList.add(siriObjectFactory.createVMServiceDelivery(list, subscriptionRef, requestMessageRefValue));
            }

        } else if (CollectionUtils.isNotEmpty(payload.getServiceDelivery().getEstimatedTimetableDeliveries())) {

            List<EstimatedVehicleJourney> timetables = payload.getServiceDelivery()
                    .getEstimatedTimetableDeliveries().getFirst()
                    .getEstimatedJourneyVersionFrames().getFirst()
                    .getEstimatedVehicleJourneies();

            List<List> etList = splitList(timetables, maximumSizePerDelivery);

            for (List<EstimatedVehicleJourney> list : etList) {
                siriList.add(siriObjectFactory.createETServiceDelivery(list, subscriptionRef, requestMessageRefValue));
            }

        } else if (CollectionUtils.isNotEmpty(payload.getServiceDelivery().getStopMonitoringDeliveries())) {
            // stop visits
            List<MonitoredStopVisit> monitoredStopVisits = payload.getServiceDelivery()
                    .getStopMonitoringDeliveries().getFirst()
                    .getMonitoredStopVisits();

            if (!monitoredStopVisits.isEmpty()) {
                List<List> etList = splitList(monitoredStopVisits, maximumSizePerDelivery);

                for (List<MonitoredStopVisit> list : etList) {
                    siriList.add(siriObjectFactory.createSMServiceDelivery(list, subscriptionRef, requestMessageRefValue));
                }
            }

            // cancellations
            List<MonitoredStopVisitCancellation> cancellations = payload.getServiceDelivery()
                    .getStopMonitoringDeliveries().getFirst()
                    .getMonitoredStopVisitCancellations();

            if (!cancellations.isEmpty()) {
                List<List> cancellationList = splitList(cancellations, maximumSizePerDelivery);
                for (List<MonitoredStopVisit> list : cancellationList) {
                    siriList.add(siriObjectFactory.createSMServiceDelivery(list, subscriptionRef, requestMessageRefValue));
                }
            }

        } else if (CollectionUtils.isNotEmpty(payload.getServiceDelivery().getGeneralMessageDeliveries())) {

            List<GeneralMessage> generalMsgList = payload.getServiceDelivery()
                    .getGeneralMessageDeliveries().getFirst()
                    .getGeneralMessages();

            List<List> gmList = splitList(generalMsgList, maximumSizePerDelivery);

            for (List<GeneralMessage> list : gmList) {
                siriList.add(siriObjectFactory.createGMServiceDelivery(list, subscriptionRef, requestMessageRefValue));
            }

            // GM cancellations
            List<GeneralMessageCancellation> gmCancellationsList = payload.getServiceDelivery()
                    .getGeneralMessageDeliveries().getFirst()
                    .getGeneralMessageCancellations();

            List<List> gmCancellationList = splitList(gmCancellationsList, maximumSizePerDelivery);

            for (List<GeneralMessageCancellation> list : gmCancellationList) {
                siriList.add(siriObjectFactory.createGMServiceDelivery(list, subscriptionRef, requestMessageRefValue));
            }


        } else if (CollectionUtils.isNotEmpty(payload.getServiceDelivery().getFacilityMonitoringDeliveries())) {

            List<FacilityConditionStructure> facilityConditionsList = payload.getServiceDelivery()
                    .getFacilityMonitoringDeliveries().getFirst()
                    .getFacilityConditions();

            List<List> fmList = splitList(facilityConditionsList, maximumSizePerDelivery);

            for (List<FacilityConditionStructure> list : fmList) {
                siriList.add(siriObjectFactory.createFMServiceDelivery(list, subscriptionRef, requestMessageRefValue));
            }

        }

        return siriList;
    }

    /**
     * @return the subscription id, or the ProducerRef of the delivery when there is no subscription (SX sent to Kafka)
     */
    private static String resolveSubscriptionRef(ServiceDelivery serviceDelivery, String subscriptionId) {
        if (subscriptionId != null) {
            return subscriptionId;
        }
        return serviceDelivery.getProducerRef() != null ? serviceDelivery.getProducerRef().getValue() : null;
    }

    private List<List> splitList(List fullList, int maximumSizePerDelivery) {
        int startIndex = 0;
        int endIndex = Math.min(startIndex + maximumSizePerDelivery, fullList.size());

        List<List> list = new ArrayList<>();
        boolean hasMoreElements = true;
        while (hasMoreElements) {

            list.add(fullList.subList(startIndex, endIndex));
            if (endIndex >= fullList.size()) {
                hasMoreElements = false;
            }
            startIndex += maximumSizePerDelivery;
            endIndex = Math.min(startIndex + maximumSizePerDelivery, fullList.size());
        }
        return list;
    }

    public static Siri filterSiriPayload(Siri siri, Map<Class, Set<String>> filter) {
        return filterSiriPayload(siri, filter, true);
    }

    public static Siri filterSiriPayload(Siri siri, Map<Class, Set<String>> filter, boolean shouldPerformDeepCopy) {
        if (filter == null || filter.isEmpty()) {
            logger.debug("No filter to apply");
            return siri;
        }

        if (siri.getServiceDelivery() != null) {
            return filterSiriByCreatingNewObject(siri, filter, shouldPerformDeepCopy);
        }

        return siri;
    }

    private static Siri filterSiriByCreatingNewObject(Siri siri, Map<Class, Set<String>> filter, boolean shouldPerformDeepCopy) {

        Siri result = new Siri();
        result.setVersion(siri.getVersion());

        ServiceDelivery serviceDel = new ServiceDelivery();
        serviceDel.setResponseTimestamp(siri.getServiceDelivery().getResponseTimestamp());
        serviceDel.setProducerRef(siri.getServiceDelivery().getProducerRef());
        serviceDel.setStatus(siri.getServiceDelivery().isStatus());

        if (CollectionUtils.isNotEmpty(siri.getServiceDelivery().getStopMonitoringDeliveries())) {
            List<StopMonitoringDeliveryStructure> stopMonitoringDeliveries = getFilteredMonitoringRef(siri, filter.get(MonitoringRefStructure.class), filter.get(LineRef.class));
            serviceDel.getStopMonitoringDeliveries().addAll(stopMonitoringDeliveries);
        } else if (CollectionUtils.isNotEmpty(siri.getServiceDelivery().getEstimatedTimetableDeliveries())) {
            List<EstimatedTimetableDeliveryStructure> estimatedTimetableDeliveries = getFilteredEstimatedRef(siri, filter.get(LineRef.class), filter.get(VehicleRef.class));
            serviceDel.getEstimatedTimetableDeliveries().addAll(estimatedTimetableDeliveries);
        } else if (CollectionUtils.isNotEmpty(siri.getServiceDelivery().getVehicleMonitoringDeliveries())) {
            List<VehicleMonitoringDeliveryStructure> vehicleMonitoringDeliveries = getFilteredVehicleRef(siri, filter.get(LineRef.class), filter.get(VehicleRef.class));
            serviceDel.getVehicleMonitoringDeliveries().addAll(vehicleMonitoringDeliveries);
        } else if (CollectionUtils.isNotEmpty(siri.getServiceDelivery().getSituationExchangeDeliveries())) {
            List<SituationExchangeDeliveryStructure> situationExchangeDeliveries = getFilteredSituationRef(siri, filter.get(LineRef.class));
            serviceDel.getSituationExchangeDeliveries().addAll(situationExchangeDeliveries);
        } else if (CollectionUtils.isNotEmpty(siri.getServiceDelivery().getFacilityMonitoringDeliveries())) {
            List<FacilityMonitoringDeliveryStructure> facilityMonitoringDeliveries = getFilteredFaciliesRef(siri, filter.get(FacilityRef.class));
            serviceDel.getFacilityMonitoringDeliveries().addAll(facilityMonitoringDeliveries);
        } else if (CollectionUtils.isNotEmpty(siri.getServiceDelivery().getGeneralMessageDeliveries())) {
            List<GeneralMessageDeliveryStructure> generalMessageDeliveries = getFilteredGeneralRef(siri, filter.get(InfoChannel.class));
            serviceDel.getGeneralMessageDeliveries().addAll(generalMessageDeliveries);
        } else {
            return siri;
        }

        result.setServiceDelivery(serviceDel);
        return result;
    }

    private static List<FacilityMonitoringDeliveryStructure> getFilteredFaciliesRef(Siri siri, Set<String> facility) {
        if (facility == null || facility.isEmpty()) {
            return siri.getServiceDelivery().getFacilityMonitoringDeliveries();
        }

        //FM-deliveries
        List<FacilityMonitoringDeliveryStructure> facilityMonitoringDeliveries = siri.getServiceDelivery().getFacilityMonitoringDeliveries();
        List<FacilityMonitoringDeliveryStructure> results = new ArrayList<>();

        for (FacilityMonitoringDeliveryStructure delivery : facilityMonitoringDeliveries) {
            List<FacilityConditionStructure> facilityConditions = delivery.getFacilityConditions();
            List<FacilityConditionStructure> filteredFacilityCondition = new ArrayList<>();
            for (FacilityConditionStructure facilityCondition : facilityConditions) {

                if (facility.contains(facilityCondition.getFacilityRef().getValue())) {
                    filteredFacilityCondition.add(facilityCondition);
                }
            }
            if (!filteredFacilityCondition.isEmpty()) {
                FacilityMonitoringDeliveryStructure facilityMonitoringDelStruct = new FacilityMonitoringDeliveryStructure();
                facilityMonitoringDelStruct.setResponseTimestamp(delivery.getResponseTimestamp());
                facilityMonitoringDelStruct.setVersion(delivery.getVersion());

                facilityMonitoringDelStruct.getFacilityConditions().addAll(filteredFacilityCondition);
                results.add(facilityMonitoringDelStruct);
            }
        }
        return results;
    }

    private static List<EstimatedTimetableDeliveryStructure> getFilteredEstimatedRef(Siri siri, Set<String> lineRef, Set<String> vehicleRef) {

        List<EstimatedTimetableDeliveryStructure> results = new ArrayList<>();

        //ET-deliveries
        List<EstimatedTimetableDeliveryStructure> estimatedTimetableDeliveries = siri.getServiceDelivery().getEstimatedTimetableDeliveries();
        for (EstimatedTimetableDeliveryStructure delivery : estimatedTimetableDeliveries) {
            List<EstimatedVersionFrameStructure> etVersionFrames = delivery.getEstimatedJourneyVersionFrames();
            List<EstimatedVersionFrameStructure> filteredVersionFrames = new ArrayList<>();

            for (EstimatedVersionFrameStructure version : etVersionFrames) {
                List<EstimatedVehicleJourney> matches = new ArrayList<>();
                List<EstimatedVehicleJourney> estimatedVehicleJourneies = version.getEstimatedVehicleJourneies();
                for (EstimatedVehicleJourney estimatedVehicleJourney : estimatedVehicleJourneies) {

                    String lineRefValue = estimatedVehicleJourney.getLineRef() != null ? estimatedVehicleJourney.getLineRef().getValue() : null;
                    String vehicleRefValue = estimatedVehicleJourney.getVehicleRef() != null ? estimatedVehicleJourney.getVehicleRef().getValue() : null;

                    if (lineRef != null && !lineRef.isEmpty() && vehicleRef != null && !vehicleRef.isEmpty()) {
                        if (isLineRefMatch(lineRef, lineRefValue) && vehicleRef.contains(vehicleRefValue)) {
                            matches.add(estimatedVehicleJourney);
                        }
                    } else if (lineRef != null && !lineRef.isEmpty()) {
                        if (isLineRefMatch(lineRef, lineRefValue)) {
                            matches.add(estimatedVehicleJourney);
                        }
                    } else if (vehicleRef != null && !vehicleRef.isEmpty()) {
                        if (vehicleRef.contains(vehicleRefValue)) {
                            matches.add(estimatedVehicleJourney);
                        }
                    }
                }

                EstimatedVersionFrameStructure newVersion = new EstimatedVersionFrameStructure();
                newVersion.getEstimatedVehicleJourneies().addAll(matches);

                if (!matches.isEmpty()) {
                    filteredVersionFrames.add(newVersion);
                }
            }

            if (!filteredVersionFrames.isEmpty()) {
                EstimatedTimetableDeliveryStructure estimatedTimetableDelStruct = new EstimatedTimetableDeliveryStructure();
                estimatedTimetableDelStruct.setResponseTimestamp(delivery.getResponseTimestamp());
                estimatedTimetableDelStruct.setVersion(delivery.getVersion());

                estimatedTimetableDelStruct.getEstimatedJourneyVersionFrames().addAll(filteredVersionFrames);
                results.add(estimatedTimetableDelStruct);
            }
        }
        return results;
    }

    private static List<GeneralMessageDeliveryStructure> getFilteredGeneralRef(Siri siri, Set<String> channels) {
        if (channels == null || channels.isEmpty()) {
            return null;
        }
        List<GeneralMessageDeliveryStructure> results = new ArrayList<>();

        //GM-deliveries
        List<GeneralMessageDeliveryStructure> gmDeliveries = siri.getServiceDelivery().getGeneralMessageDeliveries();
        for (GeneralMessageDeliveryStructure delivery : gmDeliveries) {

            List<GeneralMessage> generalMessages = delivery.getGeneralMessages();
            List<GeneralMessage> filteredGeneralMessages = new ArrayList<>();
            for (GeneralMessage generalMessage : generalMessages) {

                if (channels.contains(generalMessage.getInfoChannelRef().getValue())) {
                    filteredGeneralMessages.add(generalMessage);
                }
            }


            List<GeneralMessageCancellation> cancellations = delivery.getGeneralMessageCancellations();
            List<GeneralMessageCancellation> filteredCancellations = new ArrayList<>();
            for (GeneralMessageCancellation cancellation : cancellations) {
                if (channels.contains(cancellation.getInfoChannelRef().getValue())) {
                    filteredCancellations.add(cancellation);
                }
            }


            if (CollectionUtils.isNotEmpty(filteredGeneralMessages) || CollectionUtils.isNotEmpty(filteredCancellations)) {
                GeneralMessageDeliveryStructure generalMessageDelStruct = new GeneralMessageDeliveryStructure();
                generalMessageDelStruct.setResponseTimestamp(delivery.getResponseTimestamp());
                generalMessageDelStruct.setVersion(delivery.getVersion());

                if (CollectionUtils.isNotEmpty(filteredGeneralMessages)) {
                    generalMessageDelStruct.getGeneralMessages().addAll(filteredGeneralMessages);
                }

                if (CollectionUtils.isNotEmpty(filteredCancellations)) {
                    generalMessageDelStruct.getGeneralMessageCancellations().addAll(filteredCancellations);
                }
                results.add(generalMessageDelStruct);
            }
        }
        return results;

    }

    private static List<SituationExchangeDeliveryStructure> getFilteredSituationRef(Siri siri, Set<String> linerefValues) {
        if (linerefValues == null || linerefValues.isEmpty()) {
            return getAllSituationExcahnges(siri);
        }

        List<SituationExchangeDeliveryStructure> results = new ArrayList<>();

        //SX-deliveries
        List<SituationExchangeDeliveryStructure> situationExchangeDeliveries = siri.getServiceDelivery().getSituationExchangeDeliveries();
        for (SituationExchangeDeliveryStructure delivery : situationExchangeDeliveries) {
            SituationExchangeDeliveryStructure.Situations situations = delivery.getSituations();
            List<PtSituationElement> ptSituationElements = situations.getPtSituationElements();

            List<PtSituationElement> filteredSituationElements = new ArrayList<>();

            for (PtSituationElement s : ptSituationElements) {
                if (s.getAffects() != null &&
                        s.getAffects().getNetworks() != null &&
                        s.getAffects().getNetworks().getAffectedNetworks() != null) {

                    List<AffectsScopeStructure.Networks.AffectedNetwork> affectedNetworks = s.getAffects().getNetworks().getAffectedNetworks();
                    for (AffectsScopeStructure.Networks.AffectedNetwork affectedNetwork : affectedNetworks) {
                        List<AffectedLineStructure> affectedLines = affectedNetwork.getAffectedLines();
                        if (affectedLines != null) {
                            for (AffectedLineStructure affectedLine : affectedLines) {
                                LineRef lineRef = affectedLine.getLineRef();
                                if (!filteredSituationElements.contains(s) && lineRef != null) {
                                    if (isLineRefMatch(linerefValues, lineRef.getValue())) {
                                        filteredSituationElements.add(s);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (!filteredSituationElements.isEmpty()) {
                SituationExchangeDeliveryStructure situationDelStruct = new SituationExchangeDeliveryStructure();
                situationDelStruct.setResponseTimestamp(delivery.getResponseTimestamp());
                situationDelStruct.setVersion(delivery.getVersion());
                SituationExchangeDeliveryStructure.Situations newSituations = new SituationExchangeDeliveryStructure.Situations();
                newSituations.getPtSituationElements().addAll(filteredSituationElements);
                situationDelStruct.setSituations(newSituations);
                results.add(situationDelStruct);
            }
        }
        return results;
    }

    private static List<SituationExchangeDeliveryStructure> getAllSituationExcahnges(Siri siri) {
        List<SituationExchangeDeliveryStructure> results = new ArrayList<>();

        //SX-deliveries
        List<SituationExchangeDeliveryStructure> situationExchangeDeliveries = siri.getServiceDelivery().getSituationExchangeDeliveries();
        for (SituationExchangeDeliveryStructure delivery : situationExchangeDeliveries) {
            SituationExchangeDeliveryStructure.Situations situations = delivery.getSituations();
            List<PtSituationElement> ptSituationElements = situations.getPtSituationElements();

            List<PtSituationElement> filteredSituationElements = new ArrayList<>();
            filteredSituationElements.addAll(ptSituationElements);

            if (!filteredSituationElements.isEmpty()) {
                SituationExchangeDeliveryStructure situationDelStruct = new SituationExchangeDeliveryStructure();
                situationDelStruct.setResponseTimestamp(delivery.getResponseTimestamp());
                situationDelStruct.setVersion(delivery.getVersion());
                SituationExchangeDeliveryStructure.Situations newSituations = new SituationExchangeDeliveryStructure.Situations();
                newSituations.getPtSituationElements().addAll(filteredSituationElements);
                situationDelStruct.setSituations(newSituations);
                results.add(situationDelStruct);
            }
        }
        return results;
    }

    private static List<VehicleMonitoringDeliveryStructure> getFilteredVehicleRef(Siri siri, Set<String> lineRef, Set<String> vehicleRef) {
        List<VehicleMonitoringDeliveryStructure> results = new ArrayList<>();

        //VM-deliveries
        List<VehicleMonitoringDeliveryStructure> vehicleMonitoringDeliveries = siri.getServiceDelivery().getVehicleMonitoringDeliveries();
        for (VehicleMonitoringDeliveryStructure delivery : vehicleMonitoringDeliveries) {
            List<VehicleActivityStructure> vehicleActivities = delivery.getVehicleActivities();
            List<VehicleActivityStructure> filteredActivities = new ArrayList<>();

            for (VehicleActivityStructure vehicleActivity : vehicleActivities) {
                VehicleActivityStructure.MonitoredVehicleJourney monitoredVehicleJourney = vehicleActivity.getMonitoredVehicleJourney();
                if (monitoredVehicleJourney != null) {

                    String lineRefValue = monitoredVehicleJourney.getLineRef() != null ? monitoredVehicleJourney.getLineRef().getValue() : null;
                    String vehicleRefValue = monitoredVehicleJourney.getVehicleRef() != null ? monitoredVehicleJourney.getVehicleRef().getValue() : null;

                    if (lineRef != null && !lineRef.isEmpty() && vehicleRef != null && !vehicleRef.isEmpty()) {
                        if (isLineRefMatch(lineRef, lineRefValue) && vehicleRef.contains(vehicleRefValue)) {
                            filteredActivities.add(vehicleActivity);
                        }
                    } else if (lineRef != null && !lineRef.isEmpty()) {
                        if (isLineRefMatch(lineRef, lineRefValue)) {
                            filteredActivities.add(vehicleActivity);
                        }
                    } else if (vehicleRef != null && !vehicleRef.isEmpty()) {
                        if (vehicleRef.contains(vehicleRefValue)) {
                            filteredActivities.add(vehicleActivity);
                        }
                    }
                }
            }
            if (!vehicleActivities.isEmpty()) {
                VehicleMonitoringDeliveryStructure vehicleMonitoringDelStruct = new VehicleMonitoringDeliveryStructure();
                vehicleMonitoringDelStruct.setVersion(delivery.getVersion());
                vehicleMonitoringDelStruct.setResponseTimestamp(delivery.getResponseTimestamp());

                vehicleMonitoringDelStruct.getVehicleActivities().addAll(filteredActivities);
                results.add(vehicleMonitoringDelStruct);
            }
        }
        return results;
    }

    private static List<StopMonitoringDeliveryStructure> getFilteredMonitoringRef(Siri siri, Set<String> monitoringRef, Set<String> lineRef) {
        if (monitoringRef == null || monitoringRef.isEmpty()) {
            return Collections.emptyList();
        }
        List<StopMonitoringDeliveryStructure> results = new ArrayList<>();

        //SM-deliveries
        List<StopMonitoringDeliveryStructure> stopMonitoringDeliveries = siri.getServiceDelivery().getStopMonitoringDeliveries();
        for (StopMonitoringDeliveryStructure delivery : stopMonitoringDeliveries) {

            // Stop visits
            List<MonitoredStopVisit> monitoredStopVisits = delivery.getMonitoredStopVisits();
            List<MonitoredStopVisit> filteredStopVisits = new ArrayList<>();
            for (MonitoredStopVisit monitoredStopVisit : monitoredStopVisits) {
                if (!monitoringRef.contains(monitoredStopVisit.getMonitoringRef().getValue())) {
                    continue;
                }
                if (lineRef != null && !lineRef.isEmpty()) {
                    LineRef visitLineRef = monitoredStopVisit.getMonitoredVehicleJourney() != null
                            ? monitoredStopVisit.getMonitoredVehicleJourney().getLineRef()
                            : null;
                    if (visitLineRef == null || !lineRef.contains(visitLineRef.getValue())) {
                        continue;
                    }
                }
                filteredStopVisits.add(monitoredStopVisit);
            }

            // Cancellations
            List<MonitoredStopVisitCancellation> filteredCancellations = new ArrayList<>();
            List<MonitoredStopVisitCancellation> cancellations = delivery.getMonitoredStopVisitCancellations();
            for (MonitoredStopVisitCancellation cancellation : cancellations) {
                if (!monitoringRef.contains(cancellation.getMonitoringRef().getValue())) {
                    continue;
                }
                if (lineRef != null && !lineRef.isEmpty()) {
                    LineRef cancellationLineRef = cancellation.getLineRef();
                    if (cancellationLineRef == null || !lineRef.contains(cancellationLineRef.getValue())) {
                        continue;
                    }
                }
                filteredCancellations.add(cancellation);
            }

            if (!filteredStopVisits.isEmpty() || !filteredCancellations.isEmpty()) {
                StopMonitoringDeliveryStructure monitoringDelStruct = new StopMonitoringDeliveryStructure();
                monitoringDelStruct.setResponseTimestamp(delivery.getResponseTimestamp());
                monitoringDelStruct.setVersion(delivery.getVersion());

                if (!filteredStopVisits.isEmpty()) {
                    monitoringDelStruct.getMonitoredStopVisits().addAll(filteredStopVisits);
                }

                if (!filteredCancellations.isEmpty()) {
                    monitoringDelStruct.getMonitoredStopVisitCancellations().addAll(filteredCancellations);
                }

                results.add(monitoringDelStruct);
            }
        }
        return results;
    }

    public static Set<String> extractMonitoringRefs(List visits) {
        Set<String> monitoringRefs = new HashSet<>();
        if (visits == null || visits.isEmpty()) {
            return new HashSet<>();
        }

        List<MonitoredStopVisit> stopMonitoringVisit = new ArrayList<>();
        List<MonitoredStopVisitCancellation> stopMonitoringVisitCancellations = new ArrayList<>();

        for (Object visit : visits) {
            if (visit instanceof MonitoredStopVisit) {
                stopMonitoringVisit.add((MonitoredStopVisit) visit);
            } else if (visit instanceof MonitoredStopVisitCancellation) {
                stopMonitoringVisitCancellations.add((MonitoredStopVisitCancellation) visit);
            }
        }

        if (!stopMonitoringVisit.isEmpty()) {
            for (MonitoredStopVisit monitoredStopVisit : stopMonitoringVisit) {
                if (monitoredStopVisit.getMonitoringRef() == null || StringUtils.isEmpty(monitoredStopVisit.getMonitoringRef().getValue())) {
                    continue;
                }
                monitoringRefs.add(monitoredStopVisit.getMonitoringRef().getValue());
            }
        }

        if (!stopMonitoringVisitCancellations.isEmpty()) {
            for (MonitoredStopVisitCancellation monitoredStopVisit : stopMonitoringVisitCancellations) {
                if (monitoredStopVisit.getMonitoringRef() == null || StringUtils.isEmpty(monitoredStopVisit.getMonitoringRef().getValue())) {
                    continue;
                }
                monitoringRefs.add(monitoredStopVisit.getMonitoringRef().getValue());
            }
        }
        return monitoringRefs;
    }

    private static boolean isLineRefMatch(Set<String> linerefValues, String completeValue) {
        if (completeValue == null) {
            return false;
        }

        if (linerefValues.isEmpty()) {
            // no specific line requested. Considered as a match : data must be kept
            return true;
        }

        if (completeValue.contains(SiriValueTransformer.SEPARATOR)) {
            String mappedId = OutboundIdAdapter.getMappedId(completeValue);
            String originalId = OutboundIdAdapter.getOriginalId(completeValue);
            return linerefValues.contains(mappedId) || linerefValues.contains(originalId);
        } else return linerefValues.contains(completeValue);
    }

    public static String resolveSiriVersionStr(SiriValidator.Version version) {
        switch (version) {
            case VERSION_1_0:
                return "1.0";
            case VERSION_1_3:
                return "1.3";
            case VERSION_1_4:
                return "1.4";
            case VERSION_2_0:
                return "2.0";
            case VERSION_2_1:
                return "2.1";
            default:
                return FALLBACK_SIRI_VERSION;
        }
    }


    public Siri getAllVM() {
        return siriObjectFactory.createVMServiceDelivery(vehicleActivities.getAll(), null, null);
    }

    public Siri getAllSX() {
        return siriObjectFactory.createSXServiceDelivery(situations.getAll(), null, null);
    }

    public Siri getAllET() {
        return siriObjectFactory.createETServiceDelivery(estimatedTimetables.getAll(), null, null);
    }

    public Siri getAllSM() {
        return siriObjectFactory.createSMServiceDelivery(monitoredStopVisits.getAll(), null, null);
    }
}
