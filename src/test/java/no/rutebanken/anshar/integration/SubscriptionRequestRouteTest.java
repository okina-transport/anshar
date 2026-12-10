package no.rutebanken.anshar.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import no.rutebanken.anshar.ishtar.model.CustomHeaderDto;
import no.rutebanken.anshar.ishtar.model.SubscriptionDto;
import no.rutebanken.anshar.ishtar.model.SubscriptionStopDto;
import no.rutebanken.anshar.ishtar.model.UrlMapDto;
import no.rutebanken.anshar.subscription.helpers.RequestType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests of POST /anshar/subscription-request : the route that describes the HTTP request(s) Anshar would send for a
 * given subscription, without sending anything.
 */
public class SubscriptionRequestRouteTest extends BaseHttpTest {

    private static final String PROVIDER_URL = "http://provider.example/siri";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    public void classicSubscription_returnsASingleSubscriptionRequest() throws Exception {
        SubscriptionDto dto = createDto(false, "STOP_MONITORING", "SOAP");
        SubscriptionStopDto stop = new SubscriptionStopDto();
        stop.setStopRef("REAL_STOP_REF");
        dto.setSubscriptionStops(List.of(stop));
        dto.setActive(true);

        JsonNode response = postSubscriptionRequest(dto);

        assertTrue(response.isObject(), "classic subscriptions must still return a single request object: " + response);
        assertEquals("POST", response.get("method").asText());
        assertEquals(PROVIDER_URL, response.get("url").asText());
        assertTrue(response.get("body").asText().contains("StopMonitoringSubscriptionRequest"));
        assertTrue(response.get("body").asText().contains("REAL_STOP_REF"));
    }

    @Test
    public void discoverySubscription_returnsDiscoveryRequestAndSampleSubscriptionRequest_soapStopMonitoring() throws Exception {
        SubscriptionDto dto = createDto(true, "STOP_MONITORING", "SOAP");
        // the sample must be available even when the subscription is not active
        dto.setActive(false);

        JsonNode response = postSubscriptionRequest(dto);

        assertTrue(response.isArray(), "discovery subscriptions return the discovery request and the sample subscription request: " + response);
        assertEquals(2, response.size());
        JsonNode discoveryRequest = response.get(0);
        JsonNode subscriptionRequest = response.get(1);

        // discovery request, as before
        assertEquals("POST", discoveryRequest.get("method").asText());
        assertEquals(PROVIDER_URL, discoveryRequest.get("url").asText());
        assertTrue(discoveryRequest.get("body").asText().contains("StopPointsDiscovery"));
        assertEquals("StopPointsDiscovery", discoveryRequest.get("headers").get("SOAPAction").asText());
        assertEquals("abc", discoveryRequest.get("headers").get("X-Test").asText());

        // sample subscription request
        String subscriptionBody = subscriptionRequest.get("body").asText();
        assertEquals("POST", subscriptionRequest.get("method").asText());
        assertEquals(PROVIDER_URL, subscriptionRequest.get("url").asText());
        assertTrue(subscriptionBody.contains("StopMonitoringSubscriptionRequest"), subscriptionBody);
        assertTrue(subscriptionBody.contains("EXEMPLE_STOP_REF"), subscriptionBody);
        assertTrue(subscriptionBody.contains("/2.0/ws/PARENT_VENDOR/PARENT-ID"), subscriptionBody);
        assertFalse(subscriptionBody.contains("null/2.0"), "consumer address must contain the inbound url: " + subscriptionBody);
        assertEquals("Subscribe", subscriptionRequest.get("headers").get("SOAPAction").asText());
        assertEquals("abc", subscriptionRequest.get("headers").get("X-Test").asText());

        // the two requests must not share or leak headers
        assertFalse(subscriptionRequest.get("headers").has("endpointUrl"));
        assertFalse(subscriptionRequest.get("headers").has("discoverySubscriptionSoapTransformation"));
        assertEquals("StopPointsDiscovery", discoveryRequest.get("headers").get("SOAPAction").asText(),
                "discovery headers must not be overwritten by the subscription request");
    }

    @Test
    public void discoverySubscription_returnsSampleSubscriptionRequestWithLineRef_restVehicleMonitoring() throws Exception {
        SubscriptionDto dto = createDto(true, "VEHICLE_MONITORING", "REST");

        JsonNode response = postSubscriptionRequest(dto);

        assertTrue(response.isArray(), response.toString());
        assertEquals(2, response.size());
        String subscriptionBody = response.get(1).get("body").asText();
        assertEquals(PROVIDER_URL, response.get(1).get("url").asText());
        assertTrue(subscriptionBody.contains("VehicleMonitoringSubscriptionRequest"), subscriptionBody);
        assertTrue(subscriptionBody.contains("EXEMPLE_LINE_REF"), subscriptionBody);
        assertFalse(subscriptionBody.contains("Envelope"), "REST requests have no SOAP envelope: " + subscriptionBody);
    }

    private JsonNode postSubscriptionRequest(SubscriptionDto dto) throws Exception {
        String response = given()
                .contentType("application/json")
                .body(MAPPER.writeValueAsString(dto))
                .when()
                .post("/anshar/subscription-request")
                .then()
                .statusCode(200)
                .extract().asString();
        return MAPPER.readTree(response);
    }

    private static SubscriptionDto createDto(boolean discovery, String subscriptionType, String serviceType) {
        UrlMapDto subscribeUrl = new UrlMapDto();
        subscribeUrl.setName(RequestType.SUBSCRIBE);
        subscribeUrl.setUrl(PROVIDER_URL);

        CustomHeaderDto customHeader = new CustomHeaderDto();
        customHeader.setName("X-Test");
        customHeader.setValue("abc");

        SubscriptionDto dto = new SubscriptionDto();
        dto.setDiscoverySubscription(discovery);
        dto.setActive(true);
        dto.setValidated(true);
        dto.setDatasetId("DAT1");
        dto.setSubscriptionId("PARENT-ID");
        dto.setVendor("PARENT_VENDOR");
        dto.setName("PARENT-NAME");
        dto.setRequestorRef("PARENT-REQ");
        dto.setSubscriptionType(subscriptionType);
        dto.setSubscriptionMode("SUBSCRIBE");
        dto.setServiceType(serviceType);
        dto.setVersion("2.0");
        dto.setContentType("text/xml;charset=UTF-8");
        dto.setOperatorNamespace("http://wsdl.siri.org.uk");
        dto.setHeartbeatIntervalSeconds(30);
        dto.setDurationOfSubscriptionHours(24);
        dto.setPreviewIntervalSeconds(10800);
        dto.setChangeBeforeUpdatesSeconds(30);
        dto.setUpdateIntervalSeconds(30);
        // Ishtar always sends these booleans; the classic converter unboxes some of them
        dto.setRevertIds(false);
        dto.setGenerateSX(false);
        dto.setSkipHeader(false);
        dto.setUseNamespaceForAnswerParsing(false);
        dto.setOverrideDestinationName(false);
        dto.setOverrideAimedDepartureTime(false);
        dto.setUrlMaps(List.of(subscribeUrl));
        dto.setCustomHeaders(List.of(customHeader));
        return dto;
    }
}
