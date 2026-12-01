package no.rutebanken.anshar.routes.mapping.VehicleJourney;

import java.util.List;
import java.util.Map;

/**
 * Content of the vehicle journey mapping file. Each row is a single {@link VehicleJourney} instance,
 * referenced (not copied) by both indexes.
 *
 * @param byIneoKey       Ineo key (see MappingUtils#buildIneoVJKey) -> row, one key for the stop and one for the parent stop
 * @param stopTimesByVehicleJourney datasetId -> vehicle journey id (Chouette transformed) -> stop or parent stop id -> rows
 *                        (one per date, several if the stop is served twice)
 */
public record VJMapping(Map<String, VehicleJourney> byIneoKey,
                        Map<String, Map<String, Map<String, List<VehicleJourney>>>> stopTimesByVehicleJourney) {

    public static VJMapping empty() {
        return new VJMapping(Map.of(), Map.of());
    }
}
