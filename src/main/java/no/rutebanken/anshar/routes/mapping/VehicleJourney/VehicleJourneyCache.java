package no.rutebanken.anshar.routes.mapping.VehicleJourney;

import lombok.extern.slf4j.Slf4j;
import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.data.util.CustomStringUtils;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Component
@Slf4j
public class VehicleJourneyCache {

    private static final Map<String, VehicleJourney> VJ_CACHE = new HashMap<>();
    // datasetId -> vehicle journey id (Chouette transformed) -> stop or parent stop id -> rows (same instances as VJ_CACHE)
    private static final Map<String, Map<String, Map<String, List<VehicleJourney>>>> STOP_TIMES = new HashMap<>();
    private final VJMappingFileParser parser;
    private final AnsharConfiguration configuration;

    public VehicleJourneyCache(VJMappingFileParser parser, AnsharConfiguration configuration) {
        this.parser = parser;
        this.configuration = configuration;
    }

    public Map<String, VehicleJourney> getVjCache() {
        synchronized (this) {
            return VJ_CACHE;
        }
    }


    public Optional<VehicleJourney> findVehicleJourney(String vjCacheKey) {
        synchronized (this) {
            return Optional.ofNullable(VJ_CACHE.get(vjCacheKey));
        }
    }

    /**
     * Theoretical stop times of a vehicle journey at given stops (all dates) for a dataset.
     *
     * @param datasetId        the dataset
     * @param vehicleJourneyId the vehicle journey id, as in the mapping file or after Chouette id transformation
     * @param stopIds          stop or parent stop ids (original ids)
     * @return the stop times, empty if unknown
     */
    public List<VehicleJourney> findStopTimes(String datasetId, String vehicleJourneyId, Collection<String> stopIds) {
        synchronized (this) {
            Map<String, List<VehicleJourney>> stopTimesByStop = STOP_TIMES
                    .getOrDefault(datasetId, Map.of())
                    .getOrDefault(CustomStringUtils.applyChouetteIdTransformation(vehicleJourneyId), Map.of());
            // distinct: a row is indexed under both its stop and parent stop
            return stopIds.stream()
                    .flatMap(stopId -> stopTimesByStop.getOrDefault(stopId, List.of()).stream())
                    .distinct()
                    .toList();
        }
    }

    public void refill() {
        synchronized (this) {
            log.info("Refilling VJ cache");
            VJ_CACHE.clear();
            STOP_TIMES.clear();
            try {
                VJMapping vjMapping = parser.parseVjMappingCsv();
                VJ_CACHE.putAll(vjMapping.byIneoKey());
                STOP_TIMES.putAll(vjMapping.stopTimesByVehicleJourney());
            } catch (IOException e) {
                log.error("Error parsing VJ mapping file", e);
            }
        }
        if (VJ_CACHE.isEmpty()) {
            log.warn("VJ cache is empty");
        } else {
            log.info("{} entries in VJ cache", VJ_CACHE.size());
        }
        configuration.setVJCacheLoaded(true);
    }
}
