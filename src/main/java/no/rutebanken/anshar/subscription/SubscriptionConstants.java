package no.rutebanken.anshar.subscription;

public class SubscriptionConstants {

    private SubscriptionConstants() {
        throw new IllegalStateException("Utility class");
    }

    public static final String DISCOVERY_SUBSCRIPTION_SOAP_TRANSFORMATION = "discoverySubscriptionSoapTransformation";
    public static final String DISCOVERY_SUBSCRIPTION_SERVICE_TYPE = "discoverySubscriptionServiceType";
    public static final String DISCOVERY_REQUEST_BODY_PROPERTY = "discoveryRequestBody";
    public static final String DISCOVERY_RAW_RESPONSE_PROPERTY = "discoveryRawResponse";
}
