package no.rutebanken.anshar.routes.mapping.VehicleJourney;


import lombok.extern.slf4j.Slf4j;
import no.rutebanken.anshar.data.util.CustomStringUtils;
import no.rutebanken.anshar.util.MappingUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.csv.CSVRecord;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static no.rutebanken.anshar.util.CSVUtils.parseCsv;

/**
 * Parse CSV files to map SIRI LineRef, RouteRef and StopRef with SIC Line & Stop recipients.
 */
@Component
@Slf4j
public class VJMappingFileParser {

    private final File vjMappingCsv;


    public VJMappingFileParser(
            @Value("${vj.mapping.csv}") File vjMappingCsv

    ) {
        this.vjMappingCsv = vjMappingCsv;
    }

    /**
     * @return rows of the mapping file, indexed by Ineo key and by dataset/vehicle journey/stop
     * @throws IOException when CSV parsing fails
     */
    public VJMapping parseVjMappingCsv() throws IOException {
        List<CSVRecord> records = parseCsv(vjMappingCsv, VJMappingHeaders.class, true);
        if (CollectionUtils.isEmpty(records)) {
            log.error("{} is empty, abort", vjMappingCsv.getName());
            return VJMapping.empty();
        }
        Map<String, VehicleJourney> byIneoKey = new HashMap<>();
        Map<String, Map<String, Map<String, List<VehicleJourney>>>> stopTimes = new HashMap<>();
        for (CSVRecord r : records) {
            String vehicleJourneyId = r.get(VJMappingHeaders.VEHICLE_JOURNEY_ID);
            String directionName = r.get(VJMappingHeaders.ROUTE_DIRECTION);
            String dateyyyyMMdd = r.get(VJMappingHeaders.DATE_YYYYMMDD);
            String timeHHmmss = r.get(VJMappingHeaders.TIME_HHMMSS);
            String datasetId = r.get(VJMappingHeaders.DATASET_ID);
            String lineNumber = r.get(VJMappingHeaders.LINE_NUMBER);
            VehicleJourney vj = new VehicleJourney(vehicleJourneyId, dateyyyyMMdd, timeHHmmss, Integer.parseInt(r.get(VJMappingHeaders.POSITION)));

            Map<String, List<VehicleJourney>> vjStopTimes = stopTimes
                    .computeIfAbsent(datasetId, k -> new HashMap<>())
                    .computeIfAbsent(CustomStringUtils.applyChouetteIdTransformation(vehicleJourneyId), k -> new HashMap<>());

            // stop and parent stop may be equal: a row is indexed once per distinct stop id
            Set<String> stopIds = new LinkedHashSet<>(List.of(r.get(VJMappingHeaders.ORIGINAL_STOP_ID), r.get(VJMappingHeaders.ORIGINAL_PARENT_STOP_ID)));
            for (String stopId : stopIds) {
                byIneoKey.put(MappingUtils.buildIneoVJKey(dateyyyyMMdd, timeHHmmss, lineNumber, directionName, stopId, datasetId), vj);
                if (!stopId.isEmpty()) {
                    vjStopTimes.computeIfAbsent(stopId, k -> new ArrayList<>()).add(vj);
                }
            }
        }
        return new VJMapping(byIneoKey, stopTimes);
    }


    public enum VJMappingHeaders {
        DATE_YYYYMMDD,
        TIME_HHMMSS,
        LINE_NUMBER,
        ROUTE_DIRECTION,
        ORIGINAL_STOP_ID,
        ORIGINAL_PARENT_STOP_ID,
        VEHICLE_JOURNEY_ID,
        POSITION,
        DATASET_ID

    }

}
