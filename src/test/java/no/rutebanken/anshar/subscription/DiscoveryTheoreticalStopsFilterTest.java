package no.rutebanken.anshar.subscription;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.config.DiscoverySubscription;
import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.routes.mapping.StopPlaceUpdaterService;
import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

import static no.rutebanken.anshar.subscription.SubscriptionConstants.DISCOVERY_SUBSCRIPTION_SERVICE_TYPE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DiscoveryTheoreticalStopsFilterTest {

    private static final String DATASET = "DAT1";
    private static final String URL = "http://discovery.example";

    @Mock
    private SubscriptionConfig subscriptionConfig;
    @Mock
    private SubscriptionInitializer subscriptionInitializer;
    @Mock
    private StopPlaceUpdaterService stopPlaceUpdaterService;
    @Mock
    private AnsharConfiguration ansharConfiguration;
    @Captor
    private ArgumentCaptor<List<SubscriptionSetup>> subscriptionsCaptor;

    private final Logger creatorLogger = (Logger) LoggerFactory.getLogger(DiscoverySubscriptionCreator.class);
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Level initialLevel;

    private DiscoverySubscriptionCreator creator;
    private DiscoverySubscription discovery;

    @BeforeEach
    void setUp() {
        initialLevel = creatorLogger.getLevel();
        creatorLogger.setLevel(Level.DEBUG);
        logs.start();
        creatorLogger.addAppender(logs);

        discovery = new DiscoverySubscription();
        discovery.setDatasetId(DATASET);
        discovery.setUrl(URL);
        discovery.setDiscoveryType(SiriDataType.STOP_MONITORING);
        discovery.setSubscriptionIdBase("PARENT-ID");
        discovery.setVendorBaseName("PARENT_VENDOR");
        discovery.setServiceType(SubscriptionSetup.ServiceType.REST);
        discovery.setRequestorRef("PARENT-REQ");
        discovery.setFilterOnTheoreticalStops(true);

        when(subscriptionConfig.getDiscoverySubscriptions()).thenReturn(List.of(discovery));
        when(subscriptionConfig.getIdParametersForDataset(any(), any())).thenReturn(Optional.empty());
        when(ansharConfiguration.isInitialized()).thenReturn(true);
        when(stopPlaceUpdaterService.isDatasetKnown(DATASET)).thenReturn(true);

        creator = new DiscoverySubscriptionCreator(subscriptionConfig, subscriptionInitializer, null,
                stopPlaceUpdaterService, ansharConfiguration, "http://anshar.example");
    }

    @AfterEach
    void tearDown() {
        creatorLogger.detachAppender(logs);
        creatorLogger.setLevel(initialLevel);
    }

    @Test
    void filter_disabled_keeps_all_stops() throws Exception {
        discovery.setFilterOnTheoreticalStops(false);

        receiveStops("A", "B");

        assertEquals(List.of("A", "B"), subscribedStops());
        verifyNoInteractions(stopPlaceUpdaterService);
        assertSummary(2, 2, 0);
    }

    @Test
    void filter_enabled_discards_unknown_stops() throws Exception {
        knownIds("DAT1:Quay:A", "DAT1:Quay:C");

        receiveStops("A", "B", "C", "D");

        assertEquals(List.of("A", "C"), subscribedStops());
        assertSummary(4, 2, 2);
        List<String> debugLogs = messages(Level.DEBUG);
        assertEquals(1, debugLogs.size());
        assertTrue(debugLogs.getFirst().contains("[B, D]"));
        assertTrue(messages(Level.WARN).isEmpty());
        assertTrue(messages(Level.ERROR).isEmpty());
    }

    @Test
    void filter_enabled_all_stops_known_keeps_all_stops() throws Exception {
        knownIds("DAT1:Quay:A", "DAT1:Quay:B");

        receiveStops("A", "B");

        assertEquals(List.of("A", "B"), subscribedStops());
        assertSummary(2, 2, 0);
        assertTrue(messages(Level.DEBUG).isEmpty());
    }

    @Test
    void stop_known_as_stop_place_is_kept() throws Exception {
        knownIds("DAT1:StopPlace:A");

        receiveStops("A", "B");

        assertEquals(List.of("A"), subscribedStops());
    }

    @Test
    void stop_known_only_on_another_dataset_is_discarded() throws Exception {
        knownIds("DAT1:Quay:A", "DAT2:Quay:B");

        receiveStops("A", "B", "DAT2:Quay:B");

        assertEquals(List.of("A"), subscribedStops());
    }

    @Test
    void ref_already_in_referential_format_is_kept() throws Exception {
        knownIds("DAT1:Quay:A");

        receiveStops("DAT1:Quay:A", "DAT1:Quay:B");

        assertEquals(List.of("DAT1:Quay:A"), subscribedStops());
    }

    @Test
    void ref_with_colon_is_matched_with_chouette_format() throws Exception {
        knownIds("DAT1:Quay:0##3A##A");

        receiveStops("0:A", "0:B");

        assertEquals(List.of("0:A"), subscribedStops());
    }

    @Test
    void id_processing_parameters_are_applied_only_for_lookup() throws Exception {
        IdProcessingParameters parameters = new IdProcessingParameters();
        parameters.setDatasetId(DATASET);
        parameters.setObjectType(ObjectType.STOP);
        parameters.setInputPrefixToRemove("PROD:SP:");
        parameters.setInputSuffixToRemove(":LOC");
        parameters.setOutputPrefixToAdd("DAT1:Quay:");
        when(subscriptionConfig.getIdParametersForDataset(DATASET, ObjectType.STOP)).thenReturn(Optional.of(parameters));
        knownIds("DAT1:Quay:A");

        receiveStops("PROD:SP:A:LOC", "PROD:SP:B:LOC");

        // the subscription must be sent with the producer id, as received
        assertEquals(List.of("PROD:SP:A:LOC"), subscribedStops());
    }

    @Test
    void referential_not_loaded_logs_warning_and_keeps_all_stops() throws Exception {
        when(ansharConfiguration.isInitialized()).thenReturn(false);

        receiveStops("A", "B");

        assertEquals(List.of("A", "B"), subscribedStops());
        assertEquals(1, messages(Level.WARN).size());
        assertTrue(messages(Level.WARN).getFirst().contains("referential not loaded"));
        assertSummary(2, 2, 0);
    }

    @Test
    void unknown_dataset_logs_warning_and_keeps_all_stops() throws Exception {
        when(stopPlaceUpdaterService.isDatasetKnown(DATASET)).thenReturn(false);

        receiveStops("A", "B");

        assertEquals(List.of("A", "B"), subscribedStops());
        assertEquals(1, messages(Level.WARN).size());
        assertTrue(messages(Level.WARN).getFirst().contains("dataset unknown"));
        assertSummary(2, 2, 0);
    }

    @Test
    void all_stops_discarded_logs_error_and_creates_no_discovery_subscription() throws Exception {
        receiveStops("A", "B");

        verify(subscriptionInitializer, never()).addSubscriptionsAndCreate(any());
        verify(subscriptionInitializer).createSubscriptions();
        assertEquals(1, messages(Level.ERROR).size());
        assertTrue(messages(Level.ERROR).getFirst().contains("all stops were discarded"));
        assertSummary(2, 0, 2);
    }

    @Test
    void empty_response_keeps_existing_error() throws Exception {
        receiveStops();

        verify(subscriptionInitializer, never()).addSubscriptionsAndCreate(any());
        verify(subscriptionInitializer).createSubscriptions();
        assertEquals(1, messages(Level.ERROR).size());
        assertTrue(messages(Level.ERROR).getFirst().contains("no points found in response"));
    }

    @Test
    void vehicle_monitoring_is_never_filtered() throws Exception {
        discovery.setDiscoveryType(SiriDataType.VEHICLE_MONITORING);

        receive("<LinesDelivery version=\"2.0\"><AnnotatedLineRef><LineRef>L1</LineRef></AnnotatedLineRef></LinesDelivery>");

        verify(subscriptionInitializer).addSubscriptionsAndCreate(subscriptionsCaptor.capture());
        assertEquals(List.of("L1"), subscriptionsCaptor.getValue().getFirst().getLineRefValues());
        verifyNoInteractions(stopPlaceUpdaterService);
        assertTrue(messages(Level.INFO).isEmpty());
    }

    private void knownIds(String... ids) {
        List<String> knownIds = Arrays.asList(ids);
        when(stopPlaceUpdaterService.isKnownId(any())).thenAnswer(invocation -> knownIds.contains(invocation.<String>getArgument(0)));
    }

    private void receiveStops(String... stopRefs) throws Exception {
        receive(Arrays.stream(stopRefs)
                .map(ref -> "<AnnotatedStopPointRef><StopPointRef>" + ref + "</StopPointRef></AnnotatedStopPointRef>")
                .collect(Collectors.joining("", "<StopPointsDelivery version=\"2.0\">", "</StopPointsDelivery>")));
    }

    private void receive(String delivery) throws Exception {
        String xml = "<Siri xmlns=\"http://www.siri.org.uk/siri\" version=\"2.0\">" + delivery + "</Siri>";
        Exchange exchange = new DefaultExchange(new DefaultCamelContext());
        exchange.getIn().setBody(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        exchange.getIn().setHeader(DiscoverySubscriptionCreator.ENDPOINT_URL_HEADER, URL);
        exchange.getIn().setHeader(DISCOVERY_SUBSCRIPTION_SERVICE_TYPE, discovery.getDiscoveryType().name());
        creator.createSubscriptionsFromProviderResponse(exchange);
    }

    private List<String> subscribedStops() {
        verify(subscriptionInitializer).addSubscriptionsAndCreate(subscriptionsCaptor.capture());
        return subscriptionsCaptor.getValue().stream()
                .flatMap(subscription -> subscription.getStopMonitoringRefValues().stream())
                .toList();
    }

    private void assertSummary(int received, int kept, int discarded) {
        assertEquals(List.of("Discovery SM - dataset: DAT1, id: PARENT-ID, received refs: " + received
                + ", kept stops: " + kept + ", discarded stops: " + discarded), messages(Level.INFO));
    }

    private List<String> messages(Level level) {
        return logs.list.stream()
                .filter(event -> level.equals(event.getLevel()))
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }
}
