package no.rutebanken.anshar.ishtar.converter;

import no.rutebanken.anshar.config.DiscoverySubscription;
import no.rutebanken.anshar.ishtar.model.SubscriptionDto;
import no.rutebanken.anshar.ishtar.model.UrlMapDto;
import no.rutebanken.anshar.subscription.helpers.RequestType;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SubscriptionDtoToDiscoverySubscriptionConverterTest {

    private final SubscriptionDtoToDiscoverySubscriptionConverter converter = new SubscriptionDtoToDiscoverySubscriptionConverter();

    private SubscriptionDto baseDto() {
        SubscriptionDto dto = new SubscriptionDto();
        dto.setSubscriptionId("disc-1");
        dto.setDatasetId("TST");
        dto.setActive(true);
        dto.setDiscoverySubscription(true);
        dto.setSubscriptionType("STOP_MONITORING");
        dto.setSubscriptionMode("SUBSCRIBE");
        dto.setServiceType("SOAP");
        dto.setDurationOfSubscriptionHours(1);
        dto.setHeartbeatIntervalSeconds(60);
        dto.setChangeBeforeUpdatesSeconds(0);
        dto.setUpdateIntervalSeconds(60);
        dto.setPreviewIntervalSeconds(0);
        UrlMapDto urlMap = new UrlMapDto();
        urlMap.setName(RequestType.SUBSCRIBE);
        urlMap.setUrl("http://discovery.url");
        dto.setUrlMaps(List.of(urlMap));
        return dto;
    }

    @Test
    void convert_mapsOverrideAimedDepartureTime() {
        SubscriptionDto dto = baseDto();
        dto.setOverrideAimedDepartureTime(true);

        DiscoverySubscription target = converter.convert(dto);

        assertNotNull(target);
        assertTrue(target.isOverrideAimedDepartureTime());
    }

    @Test
    void convert_withoutOverrideAimedDepartureTime_defaultsToFalse() {
        DiscoverySubscription target = converter.convert(baseDto());

        assertNotNull(target);
        assertFalse(target.isOverrideAimedDepartureTime());
    }

    @Test
    void convert_mapsFilterOnTheoreticalStops() {
        SubscriptionDto dto = baseDto();
        dto.setFilterOnTheoreticalStops(true);

        DiscoverySubscription target = converter.convert(dto);

        assertNotNull(target);
        assertTrue(target.isFilterOnTheoreticalStops());
    }

    @Test
    void convert_withoutFilterOnTheoreticalStops_defaultsToFalse() {
        DiscoverySubscription target = converter.convert(baseDto());

        assertNotNull(target);
        assertFalse(target.isFilterOnTheoreticalStops());
    }
}
