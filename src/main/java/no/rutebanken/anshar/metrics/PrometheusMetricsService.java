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

package no.rutebanken.anshar.metrics;

import com.google.common.collect.Sets;
import com.hazelcast.map.IMap;
import com.hazelcast.replicatedmap.ReplicatedMap;
import com.hazelcast.scheduledexecutor.IScheduledExecutorService;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.ImmutableTag;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import no.rutebanken.anshar.data.EstimatedTimetables;
import no.rutebanken.anshar.data.Situations;
import no.rutebanken.anshar.data.VehicleActivities;
import no.rutebanken.anshar.routes.outbound.ServerSubscriptionManager;
import no.rutebanken.anshar.routes.siri.transformer.ApplicationContextHolder;
import no.rutebanken.anshar.routes.siri.transformer.MappingNames;
import no.rutebanken.anshar.routes.validation.ValidationType;
import no.rutebanken.anshar.subscription.SiriDataType;
import no.rutebanken.anshar.subscription.SubscriptionManager;
import no.rutebanken.anshar.subscription.SubscriptionSetup;
import no.rutebanken.anshar.subscription.SubscriptionStatus;
import org.apache.camel.CamelContext;
import org.apache.camel.CamelContextAware;
import org.apache.camel.Endpoint;
import org.apache.camel.Exchange;
import org.apache.camel.component.seda.SedaEndpoint;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import uk.org.siri.siri21.*;

import javax.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

import static no.rutebanken.anshar.routes.HttpParameter.INTERNAL_SIRI_DATA_TYPE;
import static no.rutebanken.anshar.routes.validation.validators.Constants.DATASET_ID_HEADER_NAME;
import static no.rutebanken.anshar.routes.validation.validators.Constants.INBOUND_TIME_HEADER_NAME;

@Component
public class PrometheusMetricsService extends PrometheusMeterRegistry implements CamelContextAware {

    private static final Logger logger = LoggerFactory.getLogger(PrometheusMetricsService.class);

    private static final String DATATYPE_TAG_NAME = "dataType";
    private static final String TYPE_TAG_NAME = "type";
    private static final String DATASET_TAG_NAME = "dataset";
    private static final String HTTP_STATUS_TAG_NAME = "http_status";
    private static final String PRODUCER_URL_TAG_NAME = "producer_url";

    private static final String REQUESTOR_REF_TAG_NAME = "requestorRef";
    private static final String AGENCY_TAG_NAME = "agency";
    private static final String MAPPING_ID_TAG = "mappingId";
    private static final String MAPPING_NAME_TAG = "mappingName";

    private static final String STATUS_TAG_NAME = "status";

    private static final String KAFKA_STATUS_TAG = "kafkaStatus";
    private static final String KAFKA_TOPIC_NAME = "kafkaTopic";

    private static final String CODESPACE_TAG_NAME = "codespace";
    private static final String VALIDATION_TYPE_TAG_NAME = "validationType";
    private static final String VALIDATION_RULE_TAG_NAME = "category";
    private static final String SCHEMA_VALID_TAG_NAME = "schema";
    private static final String PROFILE_VALID_TAG_NAME = "profile";
    private static final String METRICS_PREFIX = "app.anshar.";
    private static final String STARTUP_TIME = METRICS_PREFIX + "startup.time";
    private static final String DATA_COUNTER_NAME = METRICS_PREFIX + "data.counter";
    private static final String DATA_TOTAL_COUNTER_NAME = METRICS_PREFIX + "data.total";
    private static final String DATA_EXTERNAL_SOURCE_TOTAL_COUNTER_NAME = METRICS_PREFIX + "data.external.source.total";
    private static final String DATA_SUCCESS_COUNTER_NAME = METRICS_PREFIX + "data.success";
    private static final String DATA_EXPIRED_COUNTER_NAME = METRICS_PREFIX + "data.expired";
    private static final String DATA_IGNORED_COUNTER_NAME = METRICS_PREFIX + "data.ignored";
    private static final String DATA_OUTBOUND_COUNTER_NAME = METRICS_PREFIX + "data.outbound";
    private static final String DATA_MAPPING_COUNTER_NAME = METRICS_PREFIX + "data.mapping";
    private static final String KAFKA_COUNTER_NAME = METRICS_PREFIX + "data.kafka";
    private static final String DATA_VALIDATION_COUNTER = METRICS_PREFIX + "data.validation";
    private static final String DATA_VALIDATION_RESULT_COUNTER = METRICS_PREFIX + "data.validation.result";
    private static final String EMPTY_RECORDED_AT_TIME = METRICS_PREFIX + "data.empty.recoreded.at.time";
    private static final String NEW_RECORDED_AFTER_OLD = METRICS_PREFIX + "data.new.recorded.before.old.recorded";
    private static final String NEGATIVE_EXPIRATION = METRICS_PREFIX + "data.negative.expiration";
    private static final String OUTBOUND_PUSH_TIME = METRICS_PREFIX + "data.outbound.push.time";
    private static final String DELTA_RECORDED_AT_TIME = METRICS_PREFIX + "data.delta.recorded.at.time";
    private static final String OUTBOUND_SUBSCRIPTIONS_COUNT = METRICS_PREFIX + "outbound.subscriptions.count";
    private static final String ASYNC_PROCESS_SEDA_CURRENT_QUEUE_SIZE = METRICS_PREFIX + "async.process.seda.current.queue.size";
    private static final String INCOMING_DATA_MONITORING = METRICS_PREFIX + "incoming.data.monitoring";
    private static final String ADAPT_ENSURE_INC_TIME_CANCELLED = METRICS_PREFIX + "data.adapter.ensure.increasing.times.cancelled.stops";
    private static final String ADAPT_EXTRA_JOURNEY_DEST_DISPLAY = METRICS_PREFIX + "data.adapter.extra.journey.dest.display";
    private static final String RECOMPUTE_VEHICLE_JOURNEY_ID_FROM_THEORETICAL = METRICS_PREFIX + "data.recompute.vehicle.journey.id.from.theoretical";
    private static final String INBOUND_TO_OUTBOUND_TIME_ERRORS = METRICS_PREFIX + "data.inbound.to.outbound.time.errors";
    private static final String INBOUND_TO_OUTBOUND_TIME = METRICS_PREFIX + "data.inbound.to.outbound.time";
    private static final String SEND_EXTERNAL_SUBSCRIPTION_THREADS = METRICS_PREFIX + "send.external.subscription.threads";
    private static final String EXTERNAL_SIRI_SM_THREADS = METRICS_PREFIX + "external.sm.threads";
    private static final String THREAD_COUNT = METRICS_PREFIX + "thread.count";
    private static final String HAZELCAST_SCHEDULED_FUTURES = METRICS_PREFIX + "hazelcast.scheduledFutures";
    private static final String SCHEDULED_ALREADY_SENT_SM_COUNT = METRICS_PREFIX + "scheduled.already.sent.sm.count";
    private static final String OUTBOUND_NOTIFICATIONS_SENT = METRICS_PREFIX + "outbound.notifications.sent";
    private static final String OUTBOUND_FULL_DELIVERY_REQUESTS_RECEIVED = METRICS_PREFIX + "outbound.full.delivery.requests.received";
    private static final String OUTBOUND_FULL_DELIVERY_RESPONSES_SENT = METRICS_PREFIX + "outbound.full.delivery.responses.sent";
    private static final String OUTBOUND_INITIAL_DELIVERIES_SENT = METRICS_PREFIX + "outbound.initial.deliveries.sent";
    private static final String INBOUND_TO_OUTBOUND_QUEUE_TIME = METRICS_PREFIX + "data.inbound.to.outbound.queue.time";
    private static final String SSP_TO_QUAY_LOOKUP = METRICS_PREFIX + "data.ssp.to.quay.lookup";

    final Map<String, Integer> nbOfOutboundPushByRequestor = new HashMap<>();
    final Map<String, Long> totalPushTimeByRequestor = new HashMap<>();
    final Map<String, Set<Long>> smDeltaTimesTmp = new ConcurrentHashMap<>();
    final Map<String, Double> smDeltaTimesResults = new HashMap<>();
    final Map<String, Double> outboundPushTimeResults = new HashMap<>();
    final Map<String, Set<Long>> smDeltaTimesTmpBeforePush = new ConcurrentHashMap<>();
    final Map<String, Double> smDeltaTimesResultsBeforePush = new HashMap<>();
    final Map<String, Integer> gaugeValues = new HashMap<>();
    private final Map<String, Long> threadCountByName = new ConcurrentHashMap<>();

    protected final SubscriptionManager manager;
    private final ServerSubscriptionManager serverSubscriptionManager;
    private final IScheduledExecutorService sharedScheduler;
    private final IMap<String, String> scheduledAlreadySentSM;
    private final AtomicLong scheduledAlreadySentSMCount = new AtomicLong();

    private CamelContext camelContext;
    // datasetId -> DistributionSummary
    private final Map<String, DistributionSummary> inboundToOutboudTimes = new HashMap<>();


    public PrometheusMetricsService(SubscriptionManager manager, ServerSubscriptionManager serverSubscriptionManager, @Qualifier("getSharedScheduler") IScheduledExecutorService sharedScheduler,
                                    @Qualifier("getScheduledAlreadySentSM") IMap<String, String> scheduledAlreadySentSM) {
        super(PrometheusConfig.DEFAULT);
        this.manager = manager;
        this.serverSubscriptionManager = serverSubscriptionManager;
        this.sharedScheduler = sharedScheduler;
        this.scheduledAlreadySentSM = scheduledAlreadySentSM;
        counter(STARTUP_TIME).increment((double) System.currentTimeMillis() / 1000);
        gauge(SCHEDULED_ALREADY_SENT_SM_COUNT, scheduledAlreadySentSMCount);
    }

    /**
     * Counts keys of the scheduled already-sent SM map asynchronously, to avoid querying Hazelcast on each scrape
     */
    @Scheduled(fixedRateString = "${anshar.metrics.scheduled.already.sent.sm.rate:PT15M}")
    public void updateScheduledAlreadySentSMCount() {
        try {
            scheduledAlreadySentSMCount.set(scheduledAlreadySentSM.size());
        } catch (Exception e) {
            logger.warn("Unable to count keys of scheduled already sent SM map", e);
        }
    }

    @PreDestroy
    public void shutdown() {
        this.close();
    }

    /**
     * Record delta times between recordedAtTime field and real time
     *
     * @param dataType   Siri type
     * @param datasetId  id of the dataset
     * @param deltaTimes set of delta times
     */
    public void recordDeltaTimes(SiriDataType dataType, String datasetId, Set<Long> deltaTimes) {
        if (SiriDataType.STOP_MONITORING.equals(dataType)) {

            if (smDeltaTimesTmp.containsKey(datasetId)) {
                smDeltaTimesTmp.get(datasetId).addAll(deltaTimes);
            } else {
                Set<Long> mySet = Sets.newConcurrentHashSet();
                mySet.addAll(deltaTimes);
                smDeltaTimesTmp.put(datasetId, mySet);
            }
        }
    }


    public void recordTotalIngestingTime(Exchange exchange) {
        String datasetId = exchange.getIn().getHeader(DATASET_ID_HEADER_NAME, String.class);
        String datatype = exchange.getIn().getHeader(INTERNAL_SIRI_DATA_TYPE, () -> "emptyDatatype", String.class);


        if (exchange.getIn().getHeader(INBOUND_TIME_HEADER_NAME) == null) {
            registerInboundToOutboundTimeError(datatype, datasetId);
            return;
        }

        long inboundTime = exchange.getIn().getHeader(INBOUND_TIME_HEADER_NAME, Long.class);
        long inboundToOutboundTime = System.currentTimeMillis() - inboundTime;

        if (StringUtils.isNotEmpty(datasetId)) {
            DistributionSummary currentDatasetSummary = null;
            if (inboundToOutboudTimes.containsKey(datasetId)) {
                currentDatasetSummary = inboundToOutboudTimes.get(datasetId);
            } else {
                currentDatasetSummary = DistributionSummary.builder(INBOUND_TO_OUTBOUND_TIME)
                        .description("Temps total entre entrée et sortie (ms)")
                        .tags("datasetId", datasetId)
                        .register(this);
                inboundToOutboudTimes.put(datasetId, currentDatasetSummary);
            }
            currentDatasetSummary.record(inboundToOutboundTime);
        }
    }

    public void recordPushTime(String requestorRef, long pushTime) {

        if (nbOfOutboundPushByRequestor.containsKey(requestorRef)) {
            Integer currentNbofPush = nbOfOutboundPushByRequestor.get(requestorRef);
            nbOfOutboundPushByRequestor.put(requestorRef, currentNbofPush + 1);
        } else {
            nbOfOutboundPushByRequestor.put(requestorRef, 1);
        }
        if (totalPushTimeByRequestor.containsKey(requestorRef)) {
            Long totalPushTime = totalPushTimeByRequestor.get(requestorRef);
            totalPushTimeByRequestor.put(requestorRef, totalPushTime + pushTime);
        } else {
            totalPushTimeByRequestor.put(requestorRef, pushTime);
        }
    }

    /**
     * Register success/failure for veicle journey id recomputering
     *
     * @param isSuccess true : vehicle journey id has been found in theoretical data
     *                  false : vehicle journey id has not been found in theoretical data
     */
    public void registerRecomputeVehicleJourneyIdFromTheoretical(boolean isSuccess) {
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(STATUS_TAG_NAME, isSuccess ? "success" : "failure"));
        counter(RECOMPUTE_VEHICLE_JOURNEY_ID_FROM_THEORETICAL, counterTags).increment(1);
    }

    public void registerNegativeExpiration(SiriDataType dataType, String datasetId) {

        if (StringUtils.isEmpty(datasetId)) {
            datasetId = "emptyDatasetId";
        }
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
        counterTags.add(new ImmutableTag(AGENCY_TAG_NAME, datasetId));
        counter(NEGATIVE_EXPIRATION, counterTags).increment(1);
    }

    public void registerInboundToOutboundTimeError(String dataType, String datasetId) {

        if (StringUtils.isEmpty(datasetId)) {
            datasetId = "emptyDatasetId";
        }
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType));
        counterTags.add(new ImmutableTag(DATASET_TAG_NAME, datasetId));
        counter(INBOUND_TO_OUTBOUND_TIME_ERRORS, counterTags).increment(1);
    }

    public void registerOutboundNotificationSent(SiriDataType dataType, String datasetId) {
        registerOutboundQueueMessage(OUTBOUND_NOTIFICATIONS_SENT, dataType, datasetId);
    }

    /**
     * Record elapsed time between data reception (inboundTime) and its push to the outbound notifications queue
     *
     * @param dataType    Siri type
     * @param datasetId   id of the dataset
     * @param inboundTime reception timestamp (ms)
     */
    public void recordInboundToOutboundQueueTime(SiriDataType dataType, String datasetId, long inboundTime) {
        DistributionSummary.builder(INBOUND_TO_OUTBOUND_QUEUE_TIME)
                .description("Temps entre entrée et envoi dans la file outbound (ms)")
                .tags(DATATYPE_TAG_NAME, dataType != null ? dataType.name() : "emptyDataType",
                        DATASET_TAG_NAME, StringUtils.isEmpty(datasetId) ? "emptyDatasetId" : datasetId)
                .register(this)
                .record(System.currentTimeMillis() - inboundTime);
    }

    public void registerOutboundFullDeliveryRequestReceived(SiriDataType dataType, String datasetId) {
        registerOutboundQueueMessage(OUTBOUND_FULL_DELIVERY_REQUESTS_RECEIVED, dataType, datasetId);
    }

    public void registerOutboundFullDeliveryResponseSent(SiriDataType dataType, String datasetId) {
        registerOutboundQueueMessage(OUTBOUND_FULL_DELIVERY_RESPONSES_SENT, dataType, datasetId);
    }

    public void registerOutboundInitialDeliverySent(SiriDataType dataType, String datasetId) {
        registerOutboundQueueMessage(OUTBOUND_INITIAL_DELIVERIES_SENT, dataType, datasetId);
    }

    private void registerOutboundQueueMessage(String metricName, SiriDataType dataType, String datasetId) {
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType != null ? dataType.name() : "emptyDataType"));
        counterTags.add(new ImmutableTag(DATASET_TAG_NAME, StringUtils.isEmpty(datasetId) ? "emptyDatasetId" : datasetId));
        counter(metricName, counterTags).increment(1);
    }

    /**
     * Comptabilise les recherches de ScheduledStopPoint dans le cache SSP -> Quay
     *
     * @param datasetId    id du dataset
     * @param foundCount   nombre de ScheduledStopPoint pour lesquels un Quay a été trouvé
     * @param unknownCount nombre de ScheduledStopPoint inconnus du cache
     */
    public void registerScheduledStopPointLookup(String datasetId, int foundCount, int unknownCount) {
        String dataset = StringUtils.isEmpty(datasetId) ? "emptyDatasetId" : datasetId;
        if (foundCount > 0) {
            counter(SSP_TO_QUAY_LOOKUP, List.of(new ImmutableTag(DATASET_TAG_NAME, dataset), new ImmutableTag(STATUS_TAG_NAME, "found"))).increment(foundCount);
        }
        if (unknownCount > 0) {
            counter(SSP_TO_QUAY_LOOKUP, List.of(new ImmutableTag(DATASET_TAG_NAME, dataset), new ImmutableTag(STATUS_TAG_NAME, "unknown"))).increment(unknownCount);
        }
    }

    public void registerAdaptIncreaseTime() {
        List<Tag> counterTags = new ArrayList<>();
        counter(ADAPT_ENSURE_INC_TIME_CANCELLED, counterTags).increment(1);
    }

    public void registerExtraJourneyDestinationDisplay() {
        List<Tag> counterTags = new ArrayList<>();
        counter(ADAPT_EXTRA_JOURNEY_DEST_DISPLAY, counterTags).increment(1);
    }


    public void registerNewRecordedAfterOld(SiriDataType dataType) {
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
        counter(NEW_RECORDED_AFTER_OLD, counterTags).increment(1);
    }

    public void registerEmptyRecordedAtTime(SiriDataType dataType) {
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
        counter(EMPTY_RECORDED_AT_TIME, counterTags).increment(1);
    }

    public void registerIncomingDataMonitoring(String type, String datasetId, String httpStatus, String producerUrl) {
        if (StringUtils.isEmpty(type)) {
            type = "emptyType";
        }

        if (StringUtils.isEmpty(datasetId)) {
            datasetId = "emptyDatasetId";
        }

        if (StringUtils.isEmpty(httpStatus)) {
            httpStatus = "emptyHttpStatus";
        }

        if (StringUtils.isEmpty(producerUrl)) {
            producerUrl = "emptyProducerUrl";
        }


        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(TYPE_TAG_NAME, type));
        counterTags.add(new ImmutableTag(DATASET_TAG_NAME, datasetId));
        counterTags.add(new ImmutableTag(HTTP_STATUS_TAG_NAME, httpStatus));
        counterTags.add(new ImmutableTag(PRODUCER_URL_TAG_NAME, producerUrl));
        counter(INCOMING_DATA_MONITORING, counterTags).increment(1);

    }

    public void registerIncomingData(SiriDataType dataType, String agencyId, long total, long updated, long expired, long ignored) {

        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
        counterTags.add(new ImmutableTag(AGENCY_TAG_NAME, agencyId));

        counter(DATA_TOTAL_COUNTER_NAME, counterTags).increment(total);
        counter(DATA_SUCCESS_COUNTER_NAME, counterTags).increment(updated);
        counter(DATA_EXPIRED_COUNTER_NAME, counterTags).increment(expired);
        counter(DATA_IGNORED_COUNTER_NAME, counterTags).increment(ignored);
    }

    public void registerIncomingDataFromExternalSource(SiriDataType dataType, String agencyId, long total) {
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
        counterTags.add(new ImmutableTag(AGENCY_TAG_NAME, agencyId));

        counter(DATA_EXTERNAL_SOURCE_TOTAL_COUNTER_NAME, counterTags).increment(total);
    }

    public void registerDataMapping(SiriDataType dataType, String agencyId, MappingNames mappingName, int mappedCount) {

        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
        counterTags.add(new ImmutableTag(AGENCY_TAG_NAME, agencyId));
        counterTags.add(new ImmutableTag(MAPPING_NAME_TAG, mappingName.toString()));
        counterTags.add(new ImmutableTag(MAPPING_ID_TAG, mappingName.name()));

        counter(DATA_MAPPING_COUNTER_NAME, counterTags).increment(mappedCount);
    }

    @Override
    public CamelContext getCamelContext() {
        return camelContext;
    }

    @Override
    public void setCamelContext(CamelContext camelContext) {
        this.camelContext = camelContext;
        logger.info("ShutdownStrategy: {}", camelContext.getShutdownStrategy());
    }

    public void registerAckedKafkaRecord(String topic) {
        registerKafkaRecord(topic, KafkaStatus.ACKED);
    }

    public void registerKafkaRecord(String topic, KafkaStatus status) {
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(KAFKA_TOPIC_NAME, topic));
        counterTags.add(new ImmutableTag(KAFKA_STATUS_TAG, status.name()));

        counter(KAFKA_COUNTER_NAME, counterTags).increment();
    }

    public void countOutgoingData(Siri siri, SubscriptionSetup.SubscriptionMode mode) {
        countOutgoingData(siri, null, mode);
    }

    public void countOutgoingData(Siri siri, String requestorRef, SubscriptionSetup.SubscriptionMode mode) {
        SiriDataType dataType = null;
        int count = 0;
        if (siri != null && siri.getServiceDelivery() != null) {
            if (siri.getServiceDelivery().getEstimatedTimetableDeliveries() != null &&
                    !siri.getServiceDelivery().getEstimatedTimetableDeliveries().isEmpty()) {
                EstimatedTimetableDeliveryStructure timetableDeliveryStructure = siri.getServiceDelivery().getEstimatedTimetableDeliveries().getFirst();
                if (timetableDeliveryStructure != null && timetableDeliveryStructure.getEstimatedJourneyVersionFrames() != null &&
                        !timetableDeliveryStructure.getEstimatedJourneyVersionFrames().isEmpty()) {
                    EstimatedVersionFrameStructure estimatedVersionFrameStructure = timetableDeliveryStructure.getEstimatedJourneyVersionFrames().getFirst();
                    if (estimatedVersionFrameStructure != null && estimatedVersionFrameStructure.getEstimatedVehicleJourneies() != null) {

                        dataType = SiriDataType.ESTIMATED_TIMETABLE;
                        count = estimatedVersionFrameStructure.getEstimatedVehicleJourneies().size();
                    }
                }
            } else if (siri.getServiceDelivery().getVehicleMonitoringDeliveries() != null &&
                    !siri.getServiceDelivery().getVehicleMonitoringDeliveries().isEmpty()) {
                VehicleMonitoringDeliveryStructure deliveryStructure = siri.getServiceDelivery().getVehicleMonitoringDeliveries().getFirst();
                if (deliveryStructure != null) {
                    dataType = SiriDataType.VEHICLE_MONITORING;
                    count = deliveryStructure.getVehicleActivities().size();
                }
            } else if (siri.getServiceDelivery().getSituationExchangeDeliveries() != null &&
                    !siri.getServiceDelivery().getSituationExchangeDeliveries().isEmpty()) {
                SituationExchangeDeliveryStructure deliveryStructure = siri.getServiceDelivery().getSituationExchangeDeliveries().getFirst();
                if (deliveryStructure != null && deliveryStructure.getSituations() != null) {
                    dataType = SiriDataType.SITUATION_EXCHANGE;
                    count = deliveryStructure.getSituations().getPtSituationElements().size();
                }
            } else if (siri.getServiceDelivery().getStopMonitoringDeliveries() != null &&
                    !siri.getServiceDelivery().getStopMonitoringDeliveries().isEmpty()) {
                StopMonitoringDeliveryStructure deliveryStructure = siri.getServiceDelivery().getStopMonitoringDeliveries().getFirst();
                if (deliveryStructure != null) {
                    dataType = SiriDataType.STOP_MONITORING;
                    count = deliveryStructure.getMonitoredStopVisits().size();
                }
            } else if (siri.getServiceDelivery().getFacilityMonitoringDeliveries() != null &&
                    !siri.getServiceDelivery().getFacilityMonitoringDeliveries().isEmpty()) {
                FacilityMonitoringDeliveryStructure deliveryStruct = siri.getServiceDelivery().getFacilityMonitoringDeliveries().getFirst();
                if (deliveryStruct != null) {
                    dataType = SiriDataType.FACILITY_MONITORING;
                    count = deliveryStruct.getFacilityConditions().size();
                }
            } else if (siri.getServiceDelivery().getGeneralMessageDeliveries() != null &&
                    !siri.getServiceDelivery().getGeneralMessageDeliveries().isEmpty()) {
                GeneralMessageDeliveryStructure generalMessageDeliveryStructure = siri.getServiceDelivery().getGeneralMessageDeliveries().getFirst();
                if (generalMessageDeliveryStructure != null) {
                    dataType = SiriDataType.GENERAL_MESSAGE;
                    count = generalMessageDeliveryStructure.getGeneralMessages().size();
                }
            }


            logger.debug("countOutgoingData - count:" + count + ", reqRef:" + requestorRef + ", dataType:" + dataType + ", mode:" + mode);
            countOutgoingData(requestorRef, dataType, mode, count);
        }

    }

    public void addValidationMetrics(
            SiriDataType dataType, String codespaceId, ValidationType validationType, String message, Integer count
    ) {
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
        counterTags.add(new ImmutableTag(CODESPACE_TAG_NAME, codespaceId));
        counterTags.add(new ImmutableTag(VALIDATION_TYPE_TAG_NAME, validationType.name()));
        counterTags.add(new ImmutableTag(VALIDATION_RULE_TAG_NAME, message));

        counter(DATA_VALIDATION_COUNTER, counterTags).increment(count);
    }

    public void addValidationResult(
            SiriDataType dataType, String codespaceId, boolean schemaValid, boolean profileValid
    ) {
        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
        counterTags.add(new ImmutableTag(CODESPACE_TAG_NAME, codespaceId));
        counterTags.add(new ImmutableTag(SCHEMA_VALID_TAG_NAME, "" + schemaValid));
        counterTags.add(new ImmutableTag(PROFILE_VALID_TAG_NAME, "" + profileValid));

        counter(DATA_VALIDATION_RESULT_COUNTER, counterTags).increment();
    }

    private void countOutgoingData(String requestorRef, SiriDataType dataType, SubscriptionSetup.SubscriptionMode mode, long objectCount) {
        if (dataType != null && objectCount > 0) {
            List<Tag> counterTags = new ArrayList<>();
            counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, dataType.name()));
            counterTags.add(new ImmutableTag("mode", mode.name()));

            if (StringUtils.isEmpty(requestorRef)) {
                requestorRef = "emptyRequestorRef";
            }
            counterTags.add(new ImmutableTag(REQUESTOR_REF_TAG_NAME, requestorRef));


            counter(DATA_OUTBOUND_COUNTER_NAME, counterTags).increment(objectCount);
        }
    }

    public void gaugeDataset(SiriDataType subscriptionType, String agencyId, Integer count) {

        List<Tag> counterTags = new ArrayList<>();
        counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, subscriptionType.name()));
        counterTags.add(new ImmutableTag(AGENCY_TAG_NAME, agencyId));

        String key = subscriptionType + agencyId;
        gaugeValues.put(key, count);

        gauge(DATA_COUNTER_NAME, counterTags, key, value -> gaugeValues.get(key));
    }

    @Override
    public String scrape() {
        smDeltaTimesResults.clear();
        update();
        return super.scrape();
    }


    private void calculateThreadCount() {
        Map<String, Long> threadsByName = Thread.getAllStackTraces()
                .keySet()
                .stream()
                .collect(Collectors.groupingBy(
                        t -> t.getName().replaceAll("\\d+", "#"),
                        Collectors.counting()
                ));


        threadCountByName.clear();
        threadCountByName.putAll(threadsByName);

        for (Map.Entry<String, Long> entry : threadCountByName.entrySet()) {
            List<Tag> counterTags = new ArrayList<>();
            counterTags.add(new ImmutableTag("ThreadName", entry.getKey()));
            gauge(THREAD_COUNT, counterTags, threadCountByName, map -> map.getOrDefault(entry.getKey(), 0L).doubleValue());
        }
    }

    private void updateDeltaTimes() {
        for (Map.Entry<String, Set<Long>> smDeltaTimeEntry : smDeltaTimesTmp.entrySet()) {
            String requestorRef = smDeltaTimeEntry.getKey();

            List<Tag> counterTags = new ArrayList<>();
            counterTags.add(new ImmutableTag(REQUESTOR_REF_TAG_NAME, requestorRef));


            Set<Long> deltaTimes = new HashSet<>(smDeltaTimeEntry.getValue());
            double sum = 0;
            for (Long deltaTime : deltaTimes) {
                sum = sum + deltaTime;
            }


            smDeltaTimesResults.put(requestorRef, sum / deltaTimes.size());
            gauge(DELTA_RECORDED_AT_TIME, counterTags, requestorRef, value -> smDeltaTimesResults.containsKey(requestorRef) ? smDeltaTimesResults.get(requestorRef) : 0);

        }
        smDeltaTimesTmp.clear();
    }

    public void update() {


        calculateThreadCount();

        updateScheduledFuturesMetric();

        gauge(SEND_EXTERNAL_SUBSCRIPTION_THREADS, "sendExternalSubscriptionThreads", value -> getThreadsInRoute("send.to.external.subscription"));

        gauge(EXTERNAL_SIRI_SM_THREADS, "externalSMThreads", value -> getThreadsInRoute("external.sm.queue"));

        gauge(OUTBOUND_SUBSCRIPTIONS_COUNT, "outboundSubscriptionsCount", value -> serverSubscriptionManager.getOutboundSubscriptionCount());

        gauge(ASYNC_PROCESS_SEDA_CURRENT_QUEUE_SIZE, "asyncProcessSedaQueueSize", value -> getAsyncProcessSedacurrentQueueSize());


        if (!smDeltaTimesTmp.isEmpty()) {
            updateDeltaTimes();
        }

        if (!smDeltaTimesTmpBeforePush.isEmpty()) {
            updateDeltaTimesBeforePush();
        }

        if (!nbOfOutboundPushByRequestor.isEmpty()) {

            for (Map.Entry<String, Integer> nbOfOutboundPushEntry : nbOfOutboundPushByRequestor.entrySet()) {
                String requestorRef = nbOfOutboundPushEntry.getKey();
                List<Tag> counterTags = new ArrayList<>();
                counterTags.add(new ImmutableTag(REQUESTOR_REF_TAG_NAME, requestorRef));

                Long totalTime = totalPushTimeByRequestor.get(requestorRef);
                Integer nbOfPush = nbOfOutboundPushEntry.getValue();
                outboundPushTimeResults.put(requestorRef, (double) totalTime / nbOfPush);
                gauge(OUTBOUND_PUSH_TIME, counterTags, requestorRef, value -> outboundPushTimeResults.get(requestorRef));
            }
            totalPushTimeByRequestor.clear();
            nbOfOutboundPushByRequestor.clear();
        }

        for (Meter meter : getMeters()) {
            if (DATA_COUNTER_NAME.equals(meter.getId().getName())) {
                this.remove(meter);
            }
        }

        EstimatedTimetables estimatedTimetables = ApplicationContextHolder.getContext().getBean(EstimatedTimetables.class);
        Map<String, Integer> datasetSize = estimatedTimetables.getLocalDatasetSize();
        for (Map.Entry<String, Integer> entry : datasetSize.entrySet()) {
            gaugeDataset(SiriDataType.ESTIMATED_TIMETABLE, entry.getKey(), entry.getValue());
        }

        Situations situations = ApplicationContextHolder.getContext().getBean(Situations.class);
        datasetSize = situations.getLocalDatasetSize();
        for (Map.Entry<String, Integer> entry : datasetSize.entrySet()) {
            gaugeDataset(SiriDataType.SITUATION_EXCHANGE, entry.getKey(), entry.getValue());
        }

        VehicleActivities vehicleActivities = ApplicationContextHolder.getContext().getBean(VehicleActivities.class);
        datasetSize = vehicleActivities.getLocalDatasetSize();
        for (Map.Entry<String, Integer> entry : datasetSize.entrySet()) {
            gaugeDataset(SiriDataType.VEHICLE_MONITORING, entry.getKey(), entry.getValue());
        }

        // TODO MHI : add SM to prometheus

        ReplicatedMap<String, SubscriptionSetup> subscriptions = manager.getSubscriptions();
        for (SubscriptionSetup subscription : subscriptions.values()) {

            SiriDataType subscriptionType = subscription.getSubscriptionType();

            String gauge_baseName = METRICS_PREFIX + "subscription";

            String gauge_failing = gauge_baseName + ".failing";
            String gauge_data_failing = gauge_baseName + ".data_failing";


            List<Tag> counterTags = new ArrayList<>();
            counterTags.add(new ImmutableTag(DATATYPE_TAG_NAME, subscriptionType.name()));
            counterTags.add(new ImmutableTag(AGENCY_TAG_NAME, subscription.getDatasetId()));
            counterTags.add(new ImmutableTag("vendor", subscription.getVendor()));


            //Set flag as data failing when ACTIVE, and NOT receiving data

            gauge(gauge_data_failing, getTagsWithTimeLimit(counterTags, "5min"), subscription.getSubscriptionId(), value ->
                    isSubscriptionFailing(manager, subscription, 5 * 60));

            gauge(gauge_data_failing, getTagsWithTimeLimit(counterTags, "15min"), subscription.getSubscriptionId(), value ->
                    isSubscriptionFailing(manager, subscription, 15 * 60));

            gauge(gauge_data_failing, getTagsWithTimeLimit(counterTags, "30min"), subscription.getSubscriptionId(), value ->
                    isSubscriptionFailing(manager, subscription, 30 * 60));
        }
    }

    private void updateExecutorMetric(String name, ThreadPoolExecutor outboundExecutors) {
        List<Tag> outputPushTags = new ArrayList<>();
        outputPushTags.add(new ImmutableTag(STATUS_TAG_NAME, "waiting"));
        gauge(name, outputPushTags, outboundExecutors, value -> outboundExecutors.getQueue().size());

        outputPushTags = new ArrayList<>();
        outputPushTags.add(new ImmutableTag(STATUS_TAG_NAME, "working"));
        gauge(name, outputPushTags, outboundExecutors, value -> outboundExecutors.getActiveCount());
    }

    private void updateDeltaTimesBeforePush() {

        for (Map.Entry<String, Set<Long>> smDeltaTimeEntry : smDeltaTimesTmpBeforePush.entrySet()) {
            String requestorRef = smDeltaTimeEntry.getKey();
            List<Tag> counterTags = new ArrayList<>();
            counterTags.add(new ImmutableTag(REQUESTOR_REF_TAG_NAME, requestorRef));


            Set<Long> deltaTimes = new HashSet<>(smDeltaTimeEntry.getValue());
            double sum = 0;
            for (Long deltaTime : deltaTimes) {
                sum = sum + deltaTime;
            }


            smDeltaTimesResultsBeforePush.put(requestorRef, sum / deltaTimes.size());
            gauge(DELTA_RECORDED_AT_TIME + "_BEFORE_PUSH", counterTags, requestorRef, value -> smDeltaTimesResultsBeforePush.get(requestorRef));

        }
        smDeltaTimesTmp.clear();


    }

    private void updateScheduledFuturesMetric() {

        gauge(HAZELCAST_SCHEDULED_FUTURES, sharedScheduler, scheduler ->
                scheduler.getAllScheduledFutures()
                        .values()
                        .stream()
                        .mapToInt(List::size)
                        .sum()
        );
    }

    private int getThreadsInRoute(String routeId) {
        return camelContext.getInflightRepository().size(routeId);
    }

    private int getAsyncProcessSedacurrentQueueSize() {
        Endpoint sedaEndpoint = camelContext.getEndpoint("seda:async.process.request");
        return sedaEndpoint == null ? 0 : ((SedaEndpoint) sedaEndpoint).getCurrentQueueSize();
    }

    private List<Tag> getTagsWithTimeLimit(List<Tag> counterTags, String timeLimit) {
        List<Tag> counterTagsClone = new ArrayList<>(counterTags);
        counterTagsClone.add(new ImmutableTag("timelimit", timeLimit));
        return counterTagsClone;
    }

    private double isSubscriptionFailing(SubscriptionManager manager, SubscriptionSetup subscription, int allowedSeconds) {
        if (SubscriptionStatus.RUNNING.equals(subscription.getStatus()) &&
                !manager.isSubscriptionReceivingData(subscription.getSubscriptionId(), allowedSeconds)) {
            return 1;
        }
        return 0;
    }

    public enum KafkaStatus {SENT, ACKED, FAILED, DISCARDED}
}
