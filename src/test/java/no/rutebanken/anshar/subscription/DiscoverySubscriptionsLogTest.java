package no.rutebanken.anshar.subscription;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpServer;
import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.config.DiscoverySubscription;
import no.rutebanken.anshar.routes.DiscoverySubscriptionsRouteBuilder;
import no.rutebanken.anshar.routes.siri.helpers.SiriStreamResultHandlerFactory;
import org.apache.camel.CamelExecutionException;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.model.RouteDefinition;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DiscoverySubscriptionsLogTest {

    private static final String SOAP_RESPONSE = """
            <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body>\
            <ns:%1$sDiscoveryResponse xmlns:ns="http://wsdl.siri.org.uk" xmlns:siri="http://www.siri.org.uk/siri"><Answer version="2.0:FR-IDF-2.4">\
            <siri:ResponseTimestamp>2026-12-23T14:09:32.054+01:00</siri:ResponseTimestamp>%2$s</Answer></ns:%1$sDiscoveryResponse></soap:Body></soap:Envelope>""";

    private static final String REJECTION = "<siri:Status>false</siri:Status><siri:ErrorCondition><siri:AccessNotAllowedError/>"
            + "<siri:Description>Le système externe est inconnu : TEST-REQ</siri:Description></siri:ErrorCondition>";

    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger routeLogger = (Logger) LoggerFactory.getLogger(DiscoverySubscriptionsRouteBuilder.class);
    private final Logger creatorLogger = (Logger) LoggerFactory.getLogger(DiscoverySubscriptionCreator.class);
    private final SubscriptionInitializer initializer = mock(SubscriptionInitializer.class);
    private final DiscoverySubscription discovery = new DiscoverySubscription();
    private Level initialRouteLevel;
    private HttpServer server;
    private DefaultCamelContext context;
    private volatile String response;

    @BeforeEach
    void setUp() throws Exception {
        initialRouteLevel = routeLogger.getLevel();
        routeLogger.setLevel(Level.INFO);
        appender.start();
        routeLogger.addAppender(appender);
        creatorLogger.addAppender(appender);

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/siri", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/xml;charset=UTF-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        discovery.setUrl("http://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort() + "/siri");
        discovery.setDiscoveryType(SiriDataType.STOP_MONITORING);
        discovery.setServiceType(SubscriptionSetup.ServiceType.SOAP);
        discovery.setSubscriptionIdBase("DISCOVERY-ID");
        discovery.setRequestorRef("TEST-REQ");
        discovery.setDatasetId("DAT1");
        discovery.setVersion("2.0");
        discovery.setVendorBaseName("VENDOR");

        SubscriptionConfig subscriptionConfig = mock(SubscriptionConfig.class);
        when(subscriptionConfig.getDiscoverySubscriptions()).thenReturn(List.of(discovery));
        AnsharConfiguration configuration = mock(AnsharConfiguration.class);
        when(configuration.processSM()).thenReturn(true);
        when(configuration.isCurrentInstanceLeader()).thenReturn(true);

        context = new DefaultCamelContext();
        context.getRegistry().bind("streamResultHandlerFactory", new SiriStreamResultHandlerFactory());
        context.getRegistry().bind("discoverySubscriptionCreator", new DiscoverySubscriptionCreator(subscriptionConfig, initializer, null, null, configuration, "http://localhost/inbound"));
        context.addRoutes(new DiscoverySubscriptionsRouteBuilder(configuration, null, configuration) {
            @Override
            protected RouteDefinition singletonFrom(String uri, String routeId) {
                return from("direct:" + routeId); // no scheduling in this test
            }
        });
        context.start();
    }

    @AfterEach
    void tearDown() {
        routeLogger.detachAppender(appender);
        creatorLogger.detachAppender(appender);
        routeLogger.setLevel(initialRouteLevel);
        context.stop();
        server.stop(0);
    }

    @Test
    void soapResponseWithoutStops_logsRequestAndOriginalResponse() {
        response = SOAP_RESPONSE.formatted("StopPoints", REJECTION);

        sendDiscovery();

        String requestLog = findLog("Sending discovery request to " + discovery.getUrl());
        assertTrue(requestLog.contains("StopPointsDiscovery") && requestLog.contains("TEST-REQ"), requestLog);

        String errorLog = findLog("no points found in response");
        assertTrue(errorLog.contains("DISCOVERY-ID"), errorLog);
        assertTrue(errorLog.contains("TEST-REQ"), errorLog);
        assertTrue(errorLog.contains(response), errorLog);
        assertRejectionLogged();
        verify(initializer).createSubscriptions();
    }

    @Test
    void soapLinesResponseRejected_logsProviderError() {
        discovery.setDiscoveryType(SiriDataType.VEHICLE_MONITORING);
        response = SOAP_RESPONSE.formatted("Lines", REJECTION);

        sendDiscovery();

        assertRejectionLogged();
        verify(initializer).createSubscriptions();
    }

    @Test
    void responseWithoutDelivery_logsOriginalResponse() {
        discovery.setServiceType(SubscriptionSetup.ServiceType.REST);
        response = "<Siri xmlns=\"http://www.siri.org.uk/siri\" version=\"2.0\"/>";

        sendDiscovery();

        assertTrue(findLog("no points found in response").contains(response));
    }

    @Test
    void soapResponseWithStops_isStillConverted() {
        response = SOAP_RESPONSE.formatted("StopPoints", "<siri:Status>true</siri:Status><siri:AnnotatedStopPointRef><siri:StopPointRef>STOP1</siri:StopPointRef></siri:AnnotatedStopPointRef>");

        sendDiscovery();

        verify(initializer).addSubscriptionsAndCreate(argThat(subs ->
                subs.size() == 1 && subs.getFirst().getStopMonitoringRefValues().contains("STOP1")));
        assertTrue(appender.list.stream().noneMatch(event -> Level.ERROR.equals(event.getLevel())));
    }

    @Test
    void soapFaultWithHttp200_logsRequestAndOriginalResponse() {
        response = """
                <soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body><soap:Fault>\
                <faultcode>soap:Server</faultcode><faultstring>Service indisponible</faultstring>\
                </soap:Fault></soap:Body></soap:Envelope>""";

        assertUnprocessableResponseLogged();
    }

    @Test
    void htmlPageInRestMode_logsRequestAndOriginalResponse() {
        discovery.setServiceType(SubscriptionSetup.ServiceType.REST);
        response = "<!DOCTYPE html><html><body><p>Maintenance en cours<br></p></body></html>";

        assertUnprocessableResponseLogged();
    }

    private void assertUnprocessableResponseLogged() {
        assertThrows(CamelExecutionException.class, this::sendDiscovery);

        String errorLog = findLog("Unable to process discovery response from " + discovery.getUrl());
        assertTrue(errorLog.contains("TEST-REQ"), errorLog);
        assertTrue(errorLog.contains(response), errorLog);
        assertEquals(1, appender.list.stream().filter(event -> Level.ERROR.equals(event.getLevel())).count());
        verifyNoInteractions(initializer);
    }

    private void assertRejectionLogged() {
        String log = findLog("Discovery request rejected by provider");
        assertTrue(log.contains("DISCOVERY-ID") && log.contains("Le système externe est inconnu : TEST-REQ"), log);
    }

    private void sendDiscovery() {
        context.createProducerTemplate().requestBody(DiscoverySubscriptionsRouteBuilder.SEND_DISCOVERY_REQUEST_ROUTE, discovery);
    }

    private String findLog(String text) {
        List<String> logs = appender.list.stream().map(ILoggingEvent::getFormattedMessage).filter(m -> m.contains(text)).toList();
        assertEquals(1, logs.size(), "Expected exactly one log containing: " + text);
        return logs.getFirst();
    }
}
