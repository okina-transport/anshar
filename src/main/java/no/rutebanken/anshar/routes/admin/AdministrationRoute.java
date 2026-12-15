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

package no.rutebanken.anshar.routes.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.google.common.net.HttpHeaders;
import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.consistency.ConsistencyForAllDatasetsProcessor;
import no.rutebanken.anshar.consistency.ConsistencyService;
import no.rutebanken.anshar.consistency.exception.DatasetNotFoundException;
import no.rutebanken.anshar.data.collections.ExtendedHazelcastService;
import no.rutebanken.anshar.logging.ActionOutcome;
import no.rutebanken.anshar.logging.UserActionLoggingService;
import no.rutebanken.anshar.routes.RestRouteBuilder;
import no.rutebanken.anshar.routes.health.HealthManager;
import no.rutebanken.anshar.routes.kafka.KafkaRouteBuilder;
import no.rutebanken.anshar.routes.mapping.StopPlaceUpdaterService;
import no.rutebanken.anshar.routes.outbound.OutboundErrorHandler;
import no.rutebanken.anshar.routes.outbound.OutboundSubscriptionSetup;
import no.rutebanken.anshar.routes.outbound.ServerSubscriptionManager;
import no.rutebanken.anshar.routes.outbound.model.ConsumerErrorDTO;
import no.rutebanken.anshar.routes.siri.Siri20RequestHandlerRoute;
import no.rutebanken.anshar.routes.siri.helpers.SiriObjectFactory;
import no.rutebanken.anshar.routes.siri.theoretical.IntegrationReport;
import no.rutebanken.anshar.routes.siri.theoretical.TheoreticalSiriSmConsumer;
import no.rutebanken.anshar.routes.siri.theoretical.ThSmTrigger;
import no.rutebanken.anshar.routes.validation.SiriXmlValidator;
import no.rutebanken.anshar.subscription.SiriDataType;
import no.rutebanken.anshar.subscription.SubscriptionInfo;
import no.rutebanken.anshar.subscription.SubscriptionManager;
import no.rutebanken.anshar.subscription.SubscriptionSetup;
import org.apache.camel.Exchange;
import org.apache.camel.LoggingLevel;
import org.apache.commons.lang3.StringUtils;
import org.entur.siri21.util.SiriXml;
import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Service;
import uk.org.siri.siri21.RequestorRef;
import uk.org.siri.siri21.Siri;

import javax.ws.rs.core.MediaType;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static javax.ws.rs.core.MediaType.APPLICATION_JSON;
import static javax.ws.rs.core.MediaType.TEXT_HTML;
import static no.rutebanken.anshar.routes.admin.AdminRouteHelper.mergeJsonStats;
import static no.rutebanken.anshar.routes.policy.SingletonRoutePolicyFactory.DEFAULT_LOCK_VALUE;
import static no.rutebanken.anshar.routes.validation.validators.Constants.DATASET_ID_HEADER_NAME;

@SuppressWarnings("unchecked")
@Service
@Configuration
public class AdministrationRoute extends RestRouteBuilder {

    public static final String ISHTAR_SYNCHRONIZE_DATA_ROUTE = "direct:isthar.synchronize.data";
    public static final String ISHTAR_GET_SIRI_API_REQUEST_ROUTE = "direct:ishtar.get.siri-api.request";
    public static final String ISHTAR_GET_SUBSCRIPTION_REQUEST_ROUTE = "direct:ishtar.get.subscription.request";
    public static final String ISHTAR_CLEAR_CACHE_BY_DATASET_ID = "direct:ishtar.clear.cache.by.datasetId";
    public static final String GET_CONSISTENCY_REPORT_BY_DATASET_ID = "direct:get.consistency.report.by.datasetId";
    public static final String TH_SM_INTEGRATE_ROUTE = "direct:th.sm.integrate";
    private static final Pattern TH_SM_DATASET_PATTERN = Pattern.compile("[A-Za-z0-9_-]+");
    private static final String GET_QUAY_MAPPINGS_ROUTE = "direct:get.quay.mappings";
    private static final String GET_STOP_PLACE_MAPPINGS_ROUTE = "direct:get.stop.place.mappings";
    public static final String TERMINATE_SUBSCRIPTION_ROUTE = "direct:terminate.subscription";
    public static final String REMOVE_HEADERS_ROUTE = "direct:removeHeaders";
    private static final String STATS_ROUTE = "direct:stats";
    private static final String SUBSCRIPTION_STATUSES = "direct:subscriptions.statuses";
    private static final String SUBSCRIPTION_LAST_REQUEST_RESPONSE = "direct:subscription.last.request.response";
    private static final String LAUNCH_SUBSCRIPTION_LIFECYCLE_CHECK = "direct:launch.subscriptions.lifecycle.check";
    private static final String INTERNAL_STATS_ROUTE = "direct:internal.stats";
    private static final String OUTBOUND_STATS_ROUTE = "direct:outbound.stats";
    private static final String OUTBOUND_DATA_ROUTE = "direct:outbound.data";
    private static final String OUTBOUND_UNSUBSCRIBE_BY_SIRI_DATA_TYPE_ROUTE = "direct:outbound.siri.unsubscribe";
    private static final String OUTBOUND_GET_REQUESTOR_REF_LIST_ROUTE_BY_TYPE = "direct:outbound.siri.requestor.list.by.type";
    private static final String OUTBOUND_UNSUBSCRIBE_BY_SIRI_DATA_TYPE_AND_REQUESTOR_ROUTE = "direct:outbound.siri.unsubscribe.by.requestor";
    private static final String OPERATION_ROUTE = "direct:operation";
    private static final String CLUSTERSTATS_ROUTE = "direct:clusterstats";
    private static final String UNMAPPED_ROUTE = "direct:unmapped";
    private static final String SITUATIONS_ROUTE = "direct:situations";
    private static final String SYNTHESIS_ROUTE = "direct:synthesis";
    private static final String INTERNAL_SYNTHESIS_ROUTE = "direct:internal.synthesis";
    public static final String SIRI_DATA_TYPE = "SiriDataType";
    public static final String ADMIN_SITUATIONS_ROUTE_ID = "admin.situations";
    public static final String ANSHAR_INTERNALSTATS_BRIDGE_ENDPOINT_TRUE = "/anshar/internalstats?bridgeEndpoint=true";
    public static final String DIRECT_INTERNAL_DELETE_SUBSCRIPTION_ROUTE = "direct:internal.delete.subscription";
    public static final String DIRECT_TERMINATE_OUTBOUND_SUBSCRIPTION_ROUTE = "direct:terminate.outbound.subscription";
    public static final String SUBSCRIPTION_ID = "subscriptionId";

    private final ExtendedHazelcastService extendedHazelcastService;
    private final SubscriptionManager subscriptionManager;
    private final ServerSubscriptionManager serverSubscriptionManager;
    private final HealthManager healthManager;
    private final AdminRouteHelper helper;
    private final AnsharConfiguration configuration;
    private final SiriXmlValidator siriXmlValidator;
    private final ConsistencyService consistencyService;
    private final ConsistencyForAllDatasetsProcessor cfadp;
    private final OutboundErrorHandler outboundErrorHandler;
    private final UserActionLoggingService userActionLoggingService;
    private final StopPlaceUpdaterService stopPlaceUpdaterService;
    private final TheoreticalSiriSmConsumer theoreticalSiriSmConsumer;
    private final boolean situationsDebugEndpoint;
    private final int maximumOutboundErrorsAllowed;
    private final boolean autoLockVerificationEnabled;

    public AdministrationRoute(@Value("${maximum.outbound.errors.allowed.by.url:2}") int maximumOutboundErrorsAllowed, ExtendedHazelcastService extendedHazelcastService, SubscriptionManager subscriptionManager, ServerSubscriptionManager serverSubscriptionManager, HealthManager healthManager, AdminRouteHelper helper, AnsharConfiguration configuration, SiriXmlValidator siriXmlValidator, ConsistencyService consistencyService, ConsistencyForAllDatasetsProcessor cfadp, @Value("${anshar.route.singleton.policy.automatic.verification:false}") boolean autoLockVerificationEnabled, @Value("${anshar.situations.debug.endpoint.enabled:false}")
    boolean situationsDebugEndpoint, OutboundErrorHandler outboundErrorHandler, UserActionLoggingService userActionLoggingService, StopPlaceUpdaterService stopPlaceUpdaterService, TheoreticalSiriSmConsumer theoreticalSiriSmConsumer) {
        this.maximumOutboundErrorsAllowed = maximumOutboundErrorsAllowed;
        this.extendedHazelcastService = extendedHazelcastService;
        this.subscriptionManager = subscriptionManager;
        this.serverSubscriptionManager = serverSubscriptionManager;
        this.healthManager = healthManager;
        this.helper = helper;
        this.configuration = configuration;
        this.siriXmlValidator = siriXmlValidator;
        this.consistencyService = consistencyService;
        this.cfadp = cfadp;
        this.autoLockVerificationEnabled = autoLockVerificationEnabled;
        this.situationsDebugEndpoint = situationsDebugEndpoint;
        this.outboundErrorHandler = outboundErrorHandler;
        this.userActionLoggingService = userActionLoggingService;
        this.stopPlaceUpdaterService = stopPlaceUpdaterService;
        this.theoreticalSiriSmConsumer = theoreticalSiriSmConsumer;
    }

    @Override
    public void configure() throws Exception {
        super.configure();


        rest("/")
                .apiDocs(false)
                .get("").produces(TEXT_HTML).to(STATS_ROUTE)
                .put("").to(OPERATION_ROUTE)
                .get("/locks").to("direct:locks")
                .get("/prepare-shutdown").to("direct:prepare-shutdown")
                .delete("/unmapped/{datasetId}").to("direct:clear-unmapped")
        ;

        rest("/anshar")
                .apiDocs(false)
                .get("/stats").produces(TEXT_HTML).to(STATS_ROUTE)
                .get("/internalstats").produces(APPLICATION_JSON).to(INTERNAL_STATS_ROUTE)
                .get("/outbounderrormapcount").to("direct:outbound.errormap.count")
                .get("/dailyStatuses").produces(APPLICATION_JSON).to("direct:incoming.data.daily.statuses")
                .get("/outbound/stats").produces(APPLICATION_JSON).to(OUTBOUND_STATS_ROUTE)
                .get("/outbound").produces(APPLICATION_JSON).to(OUTBOUND_DATA_ROUTE)
                .get("/outbound/{siriDataType}").produces(APPLICATION_JSON).to(OUTBOUND_GET_REQUESTOR_REF_LIST_ROUTE_BY_TYPE)
                .delete("/outbound/{siriDataType}").produces(APPLICATION_JSON).to(OUTBOUND_UNSUBSCRIBE_BY_SIRI_DATA_TYPE_ROUTE)
                .delete("/outbound/{siriDataType}/{requestorRef}").produces(APPLICATION_JSON).to(OUTBOUND_UNSUBSCRIBE_BY_SIRI_DATA_TYPE_AND_REQUESTOR_ROUTE)
                .get("/clusterstats").produces(APPLICATION_JSON).to(CLUSTERSTATS_ROUTE)
                .put("/stats").to(OPERATION_ROUTE)
                .get("/unmapped").produces(TEXT_HTML).to(UNMAPPED_ROUTE)
                .get("/unmapped/{datasetId}").produces(TEXT_HTML).to(UNMAPPED_ROUTE)
                .get("/situations/{datasetId}").produces(TEXT_HTML).to(SITUATIONS_ROUTE)
                .get("/synthesis").produces(TEXT_HTML).to(SYNTHESIS_ROUTE)
                .get("/synchronize/data").to(ISHTAR_SYNCHRONIZE_DATA_ROUTE)
                .get("/subscriptions-statuses").produces(APPLICATION_JSON).to(SUBSCRIPTION_STATUSES)
                .get("/launch-subscriptions-lifecycle-check").produces(APPLICATION_JSON).to(LAUNCH_SUBSCRIPTION_LIFECYCLE_CHECK)
                .get("/last-request-response/{subscriptionId}").produces(APPLICATION_JSON).to(SUBSCRIPTION_LAST_REQUEST_RESPONSE)
                .post("/siri-request").produces(APPLICATION_JSON).to(ISHTAR_GET_SIRI_API_REQUEST_ROUTE)
                .post("/subscription-request").produces(APPLICATION_JSON).to(ISHTAR_GET_SUBSCRIPTION_REQUEST_ROUTE)
                .post("/unbanurl").produces(APPLICATION_JSON).to("direct:unbanurl")
                .delete("/dataset/{datasetId}").to(ISHTAR_CLEAR_CACHE_BY_DATASET_ID)
                .get("/consistency-reports/{datasetId}").produces(APPLICATION_JSON).to(GET_CONSISTENCY_REPORT_BY_DATASET_ID)
                .post("/th-sm/datasets/{datasetId}/integrations").produces(APPLICATION_JSON).to(TH_SM_INTEGRATE_ROUTE)
                .get("/stop-mappings/quays").produces(APPLICATION_JSON).to(GET_QUAY_MAPPINGS_ROUTE)
                .get("/stop-mappings/stop-places").produces(APPLICATION_JSON).to(GET_STOP_PLACE_MAPPINGS_ROUTE)
        ;

        if (autoLockVerificationEnabled) {
            long verificationIntervalMillis = 10 * 60 * 1000L;
            // repeatInterval : Use repeat interval to check every 10 minutes after startup - not every 10 minutes on clock
            from("quartz://anshar.verify.locks?trigger.repeatInterval=" + verificationIntervalMillis)
                    .log("Verifying locks - start")
                    .process(p -> {
                        final Map<String, String> locksMap = helper.getAllLocks();
                        for (Map.Entry<String, String> lockEntries : locksMap.entrySet()) {
                            final String hostName = lockEntries.getValue();
                            boolean unlock = false;
                            if (!hostName.equals(DEFAULT_LOCK_VALUE)) {
                                try {
                                    final InetAddress host = InetAddress.getByName(hostName);
                                    if (!host.isReachable(5000)) {
                                        unlock = true;
                                        log.info("Host [{}] unreachable.", hostName);
                                    }
                                } catch (UnknownHostException e) {
                                    unlock = true;
                                    log.info("Unknown host [{}]", hostName);
                                }
                            }
                            if (unlock) {
                                log.info("Releasing lock {}", lockEntries.getKey());
                                helper.forceUnlock(lockEntries.getKey());
                            }
                        }
                    })
                    .log("Verifying locks - done")
                    .routeId("anshar.admin.periodic.lock.verification");
        }

        from("direct:unbanurl")
                .process(exchange -> {
                    JsonNode node = exchange.getIn().getBody(JsonNode.class);
                    String urlToUnban = node.get("url").asText();
                    log.info("Manually unbanning URL :{}", urlToUnban);
                    outboundErrorHandler.resetCount(urlToUnban);
                })
                .routeId("unbannurl")
        ;


        from("direct:outbound.errormap.count")
                .process(p -> {
                    Map<String, Object> errorData = new HashMap<>();
                    errorData.put("limit", maximumOutboundErrorsAllowed);
                    errorData.put("data", getConsumerErrorCount());
                    p.getIn().setBody(errorData);
                })
                .marshal().json()
                .setHeader(Exchange.CONTENT_TYPE, constant(MediaType.APPLICATION_JSON))
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant("200"))
                .routeId("outbound.errormap.count")
        ;

        from("direct:locks")
                .choice()
                .when().header("unlock")
                .process(p -> helper.forceUnlock((String) p.getIn().getHeader("unlock")))
                .end()
                .process(p -> {
                    // Fetch all locks - sorted by keys
                    final TreeMap<String, String> locksMap = new TreeMap<>(helper.getAllLocks());
                    int maxlength = 0;
                    // Find max length for prettifying output
                    for (String s : locksMap.keySet()) {
                        maxlength = Math.max(maxlength, s.length());
                    }

                    StringBuilder body = new StringBuilder().append(StringUtils.rightPad("key", maxlength)).append(" | value\n");

                    // Now, sort by values to group hosts
                    final List<Map.Entry<String, String>> sortedEntries = locksMap
                            .entrySet()
                            .stream()
                            .sorted(Map.Entry.comparingByValue())
                            .toList();

                    for (Map.Entry<String, String> e : sortedEntries) {
                        body.append(StringUtils.rightPad(e.getKey(), maxlength)).append(" | ").append(e.getValue()).append("\n");
                    }
                    p.getIn().setBody(body);
                })
                .routeId("admin")
        ;

        from(SYNTHESIS_ROUTE)
                //.process(basicAuthProcessor)
                .setHeader(HttpHeaders.CONTENT_TYPE, simple(APPLICATION_JSON))
                .to(INTERNAL_SYNTHESIS_ROUTE)
                .to(REMOVE_HEADERS_ROUTE)
                .setHeader(HttpHeaders.CONTENT_TYPE, simple(TEXT_HTML))
                .to("freemarker:templates/synthesis.ftl")
                .routeId("admin.synthesis")
        ;

        from(GET_CONSISTENCY_REPORT_BY_DATASET_ID)
                .onException(DatasetNotFoundException.class)
                .handled(true)
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(404))
                .setBody(exceptionMessage())
                .end()
                .onException(Exception.class)
                .handled(true)
                .setHeader(Exchange.HTTP_RESPONSE_CODE, constant(500))
                .end()
                .process(e -> e.getIn().setBody(consistencyService.buildReportForDataset(e.getIn().getHeader(DATASET_ID_HEADER_NAME, String.class))))
                .wireTap(KafkaRouteBuilder.SEND_TH_TR_CONSISTENCY_REPORT_TO_KAFKA) // send to KAFKA async
                .marshal()
                .json();

        // synchronous TH SM integration of one dataset (Ishtar), ignores the anshar.generate-siri-from-th.datasets allow-list
        from(TH_SM_INTEGRATE_ROUTE)
                .process(e -> {
                    String datasetId = e.getIn().getHeader(DATASET_ID_HEADER_NAME, String.class);
                    // the dataset id builds a file path, a lock key and a map name: same rule as Chouette dataset names
                    IntegrationReport report = datasetId == null || !TH_SM_DATASET_PATTERN.matcher(datasetId).matches()
                            ? new IntegrationReport(String.valueOf(datasetId), ThSmTrigger.ISHTAR)
                                    .failed(IntegrationReport.Error.INVALID_DATASET_ID, "Invalid dataset id")
                            : configuration.processSM()
                            ? theoreticalSiriSmConsumer.integrate(datasetId, ThSmTrigger.ISHTAR, true)
                            : new IntegrationReport(datasetId.toLowerCase(Locale.ROOT), ThSmTrigger.ISHTAR)
                                    .failed(IntegrationReport.Error.SM_DISABLED, "This instance does not process SM data");
                    e.getMessage().setBody(new ObjectMapper().writeValueAsString(report));
                    e.getMessage().setHeader(Exchange.HTTP_RESPONSE_CODE, report.getHttpStatus());
                    e.getMessage().setHeader(Exchange.CONTENT_TYPE, APPLICATION_JSON);
                })
                .routeId("admin.th.sm.integrate");

        from(GET_QUAY_MAPPINGS_ROUTE)
                .process(e -> e.getIn().setBody(stopPlaceUpdaterService.getQuayMappings()))
                .marshal().json()
                .setHeader(Exchange.CONTENT_TYPE, constant(MediaType.APPLICATION_JSON))
                .routeId("admin.stop.mappings.quays");

        from(GET_STOP_PLACE_MAPPINGS_ROUTE)
                .process(e -> e.getIn().setBody(stopPlaceUpdaterService.getStopPlaceMappings()))
                .marshal().json()
                .setHeader(Exchange.CONTENT_TYPE, constant(MediaType.APPLICATION_JSON))
                .routeId("admin.stop.mappings.stop.places");

        if (configuration.isAutomaticConsistencyReportsEnabled()) {
            from("quartz://anshar/automatic_consistency_reports?trigger.timeZone=Europe/Paris&cron=" + configuration.getAutomaticConsistencyReportsCron())
                    .process(cfadp)
                    .end();
        }

        if (configuration.processAdmin() && !configuration.processData()) {
            from(STATS_ROUTE)
                    //        .process(basicAuthProcessor)
                    .setHeader(HttpHeaders.CONTENT_TYPE, simple(APPLICATION_JSON))
                    .to(INTERNAL_STATS_ROUTE)
                    .removeHeader(HttpHeaders.CONTENT_TYPE)
                    .setProperty("proxy-stats", body())
                    .toD(vmHandlerBaseUrl + ANSHAR_INTERNALSTATS_BRIDGE_ENDPOINT_TRUE)
                    .setProperty("vm-stats", body().convertTo(String.class))
                    .toD(etHandlerBaseUrl + ANSHAR_INTERNALSTATS_BRIDGE_ENDPOINT_TRUE)
                    .setProperty("et-stats", body().convertTo(String.class))
                    .toD(sxHandlerBaseUrl + ANSHAR_INTERNALSTATS_BRIDGE_ENDPOINT_TRUE)
                    .setProperty("sx-stats", body().convertTo(String.class))
                    .process(p -> {
                        JSONObject body = mergeJsonStats(
                                p.getProperty("proxy-stats", String.class),
                                p.getProperty("vm-stats", String.class),
                                p.getProperty("et-stats", String.class),
                                p.getProperty("sx-stats", String.class)
                        );
                        p.getMessage().setBody(body);
                    })
                    .to(REMOVE_HEADERS_ROUTE)
                    .setHeader(HttpHeaders.CONTENT_TYPE, simple(TEXT_HTML))
                    .to("freemarker:templates/stats.ftl")
                    .routeId("admin.stats")
            ;
        } else {
            from(SUBSCRIPTION_STATUSES)
                    .setHeader(HttpHeaders.CONTENT_TYPE, simple(APPLICATION_JSON))
                    .process(p -> {
                        List<SubscriptionInfo> statuses = subscriptionManager.getSubscriptionStatuses();
                        String json = new ObjectMapper().registerModule(new JavaTimeModule())
                                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS).writeValueAsString(statuses);
                        p.getMessage().setBody(json);
                        p.getIn().setHeader("Content-type", "application/json");
                    });

            from(LAUNCH_SUBSCRIPTION_LIFECYCLE_CHECK)
                    .process(p -> subscriptionManager.launchSubscriptionsLifeCycleCheck());

            //either proxy or data-handler
            from(STATS_ROUTE)
                    //.process(basicAuthProcessor)
                    .setHeader(HttpHeaders.CONTENT_TYPE, simple(APPLICATION_JSON))
                    .to(INTERNAL_STATS_ROUTE)
                    .to(REMOVE_HEADERS_ROUTE)
                    .setHeader(HttpHeaders.CONTENT_TYPE, simple(TEXT_HTML))
                    .to("freemarker:templates/stats.ftl")
                    .routeId("admin.stats")
            ;
        }
        from(REMOVE_HEADERS_ROUTE)
                .removeHeaders("*")
                .routeId("admin.remove.headers");

        from(INTERNAL_STATS_ROUTE)
                .process(p -> {
                    JSONObject stats = subscriptionManager.buildStats();
                    stats.put("outbound", serverSubscriptionManager.getSubscriptionsAsJson());

                    if (APPLICATION_JSON.equals(p.getIn().getHeader(HttpHeaders.CONTENT_TYPE, String.class))) {
                        p.getMessage().setBody(stats);
                    } else {
                        p.getMessage().setBody(stats.toJSONString());
                    }
                })
        ;

        from(OUTBOUND_STATS_ROUTE)
                .process(p -> {
                    JSONArray outboundStats = serverSubscriptionManager.getSubscriptionsCountAsJson();

                    if (APPLICATION_JSON.equals(p.getIn().getHeader(HttpHeaders.CONTENT_TYPE, String.class))) {
                        p.getMessage().setBody(outboundStats);
                    } else {
                        p.getMessage().setBody(outboundStats.toJSONString());
                    }
                })
        ;

        from(OUTBOUND_DATA_ROUTE)
                .process(p -> {
                    try {
                        String siriDataTypeInput = p.getIn().getHeader("type", String.class);
                        Integer page = p.getIn().getHeader("page", Integer.class);
                        Integer pageSize = p.getIn().getHeader("pageSize", Integer.class);
                        String filtersJson = p.getIn().getHeader("filters", String.class);

                        SiriDataType type = SiriDataType.valueOf(siriDataTypeInput);

                        if (page == null || page <= 0) page = 0;
                        if (pageSize == null || pageSize < 0) pageSize = 50;

                        JSONObject outboundDataWithPagination = serverSubscriptionManager.getSubscriptionsWithPagination(
                                type,
                                page,
                                pageSize,
                                filtersJson
                        );

                        p.getMessage().setBody(APPLICATION_JSON.equals(p.getIn().getHeader(HttpHeaders.CONTENT_TYPE, String.class))
                                ? outboundDataWithPagination
                                : outboundDataWithPagination.toJSONString());

                    } catch (IllegalArgumentException e) {
                        p.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 400);
                    }
                });

        from(SUBSCRIPTION_LAST_REQUEST_RESPONSE)
                .process(p -> {
                    String subscriptionId = p.getIn().getHeader(SUBSCRIPTION_ID, String.class);
                    JSONObject lastRequestResponse = subscriptionManager.getSubscriptionLastRequestResponse(subscriptionId);
                    p.getIn().setBody(lastRequestResponse.toJSONString());
                })
        ;

        from(OUTBOUND_UNSUBSCRIBE_BY_SIRI_DATA_TYPE_ROUTE)
                .process(p -> {
                    String siriDataTypeInput = p.getIn().getHeader("siriDataType", String.class);
                    try {
                        SiriDataType siriDataType = SiriDataType.valueOf(siriDataTypeInput);
                        List<OutboundSubscriptionSetup> targeted = serverSubscriptionManager.getAllSubscriptions(siriDataType);
                        ActionOutcome outcome = ActionOutcome.success();
                        try {
                            serverSubscriptionManager.terminateAllSubscriptionsByType(siriDataType, false);
                        } catch (Exception e) {
                            outcome = ActionOutcome.failure(e);
                            p.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 500);
                        } finally {
                            userActionLoggingService.logOutboundUnsubscribeByType(targeted, userActionLoggingService.extractUser(p), outcome);
                        }
                    } catch (IllegalArgumentException e) {
                        p.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 400);
                    }
                })
        ;

        from(OUTBOUND_GET_REQUESTOR_REF_LIST_ROUTE_BY_TYPE)
                .process(p -> {
                    try {
                        String siriDataTypeInput = p.getIn().getHeader("siriDataType", String.class);
                        SiriDataType siriDataType = SiriDataType.valueOf(siriDataTypeInput.toUpperCase());

                        List<String> requestorRefs = serverSubscriptionManager.getSubscriptionRequestorRefs(siriDataType);

                        if (APPLICATION_JSON.equals(p.getIn().getHeader(HttpHeaders.CONTENT_TYPE, String.class))) {
                            p.getMessage().setBody(requestorRefs);
                        } else {
                            ObjectMapper mapper = new ObjectMapper();
                            String json = mapper.writeValueAsString(requestorRefs);
                            p.getMessage().setBody(json);
                        }
                    } catch (IllegalArgumentException e) {
                        p.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 400);
                    }
                })
        ;

        from(OUTBOUND_UNSUBSCRIBE_BY_SIRI_DATA_TYPE_AND_REQUESTOR_ROUTE)
                .process(p -> {
                    String siriDataTypeInput = p.getIn().getHeader("siriDataType", String.class);
                    String requestorRef = p.getIn().getHeader("requestorRef", String.class);
                    log.info("Deleting subscriptions for dataType: {} and requestorRef: {}", siriDataTypeInput, requestorRef);
                    try {
                        SiriDataType siriDataType = SiriDataType.valueOf(siriDataTypeInput);
                        List<OutboundSubscriptionSetup> targeted = serverSubscriptionManager.getAllSubscriptions(siriDataType)
                                .stream()
                                .filter(s -> requestorRef.equals(s.getRequestorRef()))
                                .collect(Collectors.toList());
                        ActionOutcome outcome = ActionOutcome.success();
                        try {
                            serverSubscriptionManager.terminateAllsubscriptionsForTypeAndRequestor(siriDataType, requestorRef, false);
                        } catch (Exception e) {
                            outcome = ActionOutcome.failure(e);
                            p.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 500);
                        } finally {
                            userActionLoggingService.logOutboundUnsubscribeByTypeAndRequestor(targeted, userActionLoggingService.extractUser(p), outcome);
                        }
                    } catch (IllegalArgumentException e) {
                        p.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 400);
                    }
                })
        ;

        from(INTERNAL_SYNTHESIS_ROUTE)
                .process(p -> {
                    JSONObject stats = helper.buildSynthesisData();
                    if (APPLICATION_JSON.equals(p.getIn().getHeader(HttpHeaders.CONTENT_TYPE, String.class))) {
                        p.getMessage().setBody(stats);
                    } else {
                        p.getMessage().setBody(stats.toJSONString());
                    }
                })
        ;

        final String operationHeaderName = "operation";

        //Stop subscription
        from(OPERATION_ROUTE)
                // .process(basicAuthProcessor)
                .choice()
                .when(header(operationHeaderName).isEqualTo("stop"))
                .to("direct:stop")
                .endChoice()
                .when(header(operationHeaderName).isEqualTo("start"))
                .to("direct:start")
                .endChoice()
                .when(header(operationHeaderName).isEqualTo("terminate"))
                .to(DIRECT_TERMINATE_OUTBOUND_SUBSCRIPTION_ROUTE)
                .endChoice()
                .when(header(operationHeaderName).isEqualTo("terminateAll"))
                .to("direct:terminate.all.subscriptions")
                .endChoice()
                .when(header(operationHeaderName).isEqualTo("startAll"))
                .to("direct:restart.all.subscriptions")
                .endChoice()
                .when(header(operationHeaderName).isEqualTo("flush"))
                .to("direct:flush.data.from.subscription")
                .endChoice()
                .when(header(operationHeaderName).isEqualTo("delete"))
                .to("direct:delete.subscription")
                .endChoice()
                .when(header(operationHeaderName).isEqualTo("validateAll"))
                .to("direct:validate.all.subscriptions")
                .endChoice()
                .end()
        ;


        if (!configuration.processData()) {
            //Return subscription status
            from(DIRECT_TERMINATE_OUTBOUND_SUBSCRIPTION_ROUTE)
                    //  .process(basicAuthProcessor)
                    .to("direct:redirect.request.et")
                    .to("direct:redirect.request.vm")
                    .to("direct:redirect.request.sx")
                    .routeId("admin.terminate.subscription")
            ;
        } else {
            //Return subscription status
            from(DIRECT_TERMINATE_OUTBOUND_SUBSCRIPTION_ROUTE)
                    .process(p -> {
                        String subscriptionId = p.getIn().getHeader(SUBSCRIPTION_ID, String.class);
                        OutboundSubscriptionSetup setup = serverSubscriptionManager.findSubscriptionById(subscriptionId);
                        ActionOutcome outcome = ActionOutcome.success();
                        try {
                            serverSubscriptionManager.terminateSubscription(subscriptionId, false);
                        } catch (Exception e) {
                            outcome = ActionOutcome.failure(e);
                            p.getIn().setHeader(Exchange.HTTP_RESPONSE_CODE, 500);
                        } finally {
                            userActionLoggingService.logOutboundTerminate(subscriptionId, setup, userActionLoggingService.extractUser(p), outcome);
                        }
                    })
                    .routeId("admin.terminate.subscription")
            ;
        }


        //Return subscription status
        from("direct:flush.data.from.subscription")
                //  .process(basicAuthProcessor)
                .process(p -> {
                    String subscriptionId = p.getIn().getHeader(SUBSCRIPTION_ID, String.class);
                    SubscriptionSetup subscriptionSetup = subscriptionManager.get(subscriptionId);

                    String dataType = subscriptionSetup.getSubscriptionType().toString();

                    p.getMessage().setHeaders(p.getIn().getHeaders());
                    p.getMessage().setHeader(SIRI_DATA_TYPE, dataType);
                })
                .to("direct:internal.flush.data.from.subscription")
        ;

        //Return subscription status
        from("direct:validate.all.subscriptions")
                //    .process(basicAuthProcessor)
                .process(p -> {
                    Set<String> ids = subscriptionManager.getSubscriptions().keySet();
                    log.info("Enabling validation for {} subscriptions", ids.size());
                    for (String subscriptionId : ids) {
                        SubscriptionSetup subscriptionSetup = subscriptionManager.get(subscriptionId);
                        if (subscriptionSetup != null) {
                            subscriptionSetup.setValidation(true);
                            siriXmlValidator.clearValidationResults(subscriptionId);
                            subscriptionManager.updateSubscription(subscriptionSetup);
                            log.info("Enabling validation for {}", subscriptionSetup);
                        }
                    }
                })
                .routeId("anshar.validate.all.subscriptions")
        ;

        from("direct:internal.flush.data.from.subscription")
                .choice()
                .when(p -> !configuration.processET() && p.getIn().getHeader(SIRI_DATA_TYPE).equals(SiriDataType.ESTIMATED_TIMETABLE.name()))
                .toD(etHandlerBaseUrl + "/anshar/stats?bridgeEndpoint=true&httpMethod=PUT&subscriptionId=${header.subscriptionId}")
                .when(p -> !configuration.processVM() && p.getIn().getHeader(SIRI_DATA_TYPE).equals(SiriDataType.VEHICLE_MONITORING.name()))
                .toD(vmHandlerBaseUrl + "/anshar/stats?bridgeEndpoint=true&httpMethod=PUT&subscriptionId=${header.subscriptionId}")
                .when(p -> !configuration.processSX() && p.getIn().getHeader(SIRI_DATA_TYPE).equals(SiriDataType.SITUATION_EXCHANGE.name()))
                .toD(sxHandlerBaseUrl + "/anshar/stats?bridgeEndpoint=true&httpMethod=PUT&subscriptionId=${header.subscriptionId}")
                .when(p -> !configuration.processSM() && p.getIn().getHeader(SIRI_DATA_TYPE).equals(SiriDataType.STOP_MONITORING.name()))
                .toD(smHandlerBaseUrl + "/anshar/stats?bridgeEndpoint=true&httpMethod=PUT&subscriptionId=${header.subscriptionId}")
                .otherwise()
                .bean(helper, "flushDataFromSubscription(${header.subscriptionId})")
                .endChoice()
                .routeId("admin.internal.flush.data")
        ;


        //Return subscription status
        from("direct:delete.subscription")
                // .process(basicAuthProcessor)
                .bean(helper, "deleteSubscription(${header.subscriptionId})")
                .to(DIRECT_INTERNAL_DELETE_SUBSCRIPTION_ROUTE)
        ;

        if (configuration.processAdmin() && !configuration.processData()) {
            from(DIRECT_INTERNAL_DELETE_SUBSCRIPTION_ROUTE)
                    .choice()
                    .when(p -> !configuration.processET())
                    .toD(etHandlerBaseUrl + "/anshar/stats?bridgeEndpoint=true&httpMethod=PUT&subscriptionId=${header.subscriptionId}")
                    .end()
                    .choice()
                    .when(p -> !configuration.processVM())
                    .toD(vmHandlerBaseUrl + "/anshar/stats?bridgeEndpoint=true&httpMethod=PUT&subscriptionId=${header.subscriptionId}")
                    .end()
                    .choice()
                    .when(p -> !configuration.processSX())
                    .toD(sxHandlerBaseUrl + "/anshar/stats?bridgeEndpoint=true&httpMethod=PUT&subscriptionId=${header.subscriptionId}")
                    .end()
                    .choice()
                    .when(p -> !configuration.processSM())
                    .toD(smHandlerBaseUrl + "/anshar/stats?bridgeEndpoint=true&httpMethod=PUT&subscriptionId=${header.subscriptionId}")
                    .end()
                    .routeId("admin.internal.delete.subscription")
            ;
        } else {
            from(DIRECT_INTERNAL_DELETE_SUBSCRIPTION_ROUTE)
                    .log("Subscription deleted.")
                    .routeId("admin.internal.delete.subscription")
            ;
        }

        //Return subscription status
        from("direct:clear-unmapped")
                .bean(healthManager, "clearUnmappedIds(${header.datasetId})")
                .routeId("admin.clear.unmapped")
        ;


        //Prepare Camel shutdown
        from("direct:prepare-shutdown")
                .log("Triggered to prepare for shutdown")
                .process(p -> {
                    helper.shutdownTriggered = true;

                    final ScheduledExecutorService executorService = Executors.newSingleThreadScheduledExecutor();

                    executorService.schedule(() -> getContext().shutdown(), 5, TimeUnit.SECONDS);
                    executorService.schedule(extendedHazelcastService::shutdown, 10, TimeUnit.SECONDS);

                })
                .routeId("admin.prepare.shutdown")
        ;

        //Return unmapped ids
        from(UNMAPPED_ROUTE)
                .filter(header(DATASET_ID_HEADER_NAME).isNotNull())
                .bean(healthManager, "getUnmappedIdsAsJson(${header.datasetId})")
                .to(REMOVE_HEADERS_ROUTE)
                .to("freemarker:templates/unmapped.ftl")
                .routeId("admin.unmapped")
        ;

        if (situationsDebugEndpoint) {
            if (configuration.processSX()) {
                //Return unmapped ids
                from(SITUATIONS_ROUTE)
                        .filter(header(DATASET_ID_HEADER_NAME).isNotNull())
                        .bean(helper, "getSituationMetadataAsJson(${header.datasetId})")
                        .to(REMOVE_HEADERS_ROUTE)
                        .to("freemarker:templates/situations.ftl")
                        .routeId(ADMIN_SITUATIONS_ROUTE_ID)
                ;
            } else {
                from(SITUATIONS_ROUTE)
                        .toD(sxHandlerBaseUrl + "${header.CamelHttpUri}?bridgeEndpoint=true")
                        .routeId(ADMIN_SITUATIONS_ROUTE_ID)
                ;
            }
        } else {
            from(SITUATIONS_ROUTE)
                    .setHeader(Exchange.HTTP_RESPONSE_CODE, simple("404"))
                    .routeId(ADMIN_SITUATIONS_ROUTE_ID)
            ;
        }

        from(CLUSTERSTATS_ROUTE)
                .bean(helper, "listClusterStats")
                .routeId("admin.clusterstats")
        ;


        from(TERMINATE_SUBSCRIPTION_ROUTE)
                .log("Launching terminate subscription request ${header.subscriptionId}")
                .process(e -> {
                    String subscriptionId = (String) e.getIn().getHeader(SUBSCRIPTION_ID);
                    RequestorRef requestorRef = new RequestorRef();
                    requestorRef.setValue((String) e.getIn().getHeader("requestorRef"));
                    Siri terminateRequest = SiriObjectFactory.createTerminateSubscriptionRequestWithParams(subscriptionId, requestorRef, "2.1");
                    e.getIn().setBody(SiriXml.toXml(terminateRequest));
                })
                .choice()
                .when(header(Siri20RequestHandlerRoute.TRANSFORM_SOAP).isEqualTo(simple(Siri20RequestHandlerRoute.TRANSFORM_SOAP)))
                .log(LoggingLevel.DEBUG, "Transforming SOAP")
                .to("xslt-saxon:xsl/siri_raw_soap.xsl")
                .end()
                .toD("${header.url}")
                .routeId("terminate.subcription");
    }

    private Set<ConsumerErrorDTO> getConsumerErrorCount() {

        if (outboundErrorHandler.getOutboundErrorCount().isEmpty()) {
            return new HashSet<>();
        }

        return outboundErrorHandler.getOutboundErrorCount().entrySet().stream()
                .map(entry -> new ConsumerErrorDTO(entry.getKey(), entry.getValue()))
                .collect(Collectors.toSet());

    }


}
