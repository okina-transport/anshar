package no.rutebanken.anshar.mapping;

import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VJMapping;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VJMappingFileParser;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VehicleJourney;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VehicleJourneyCache;
import org.apache.commons.collections.MapUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
public class VJMappingTests {

    @Mock
    VJMappingFileParser csvFileParser;

    @InjectMocks
    private VehicleJourneyCache tested;

    @Mock
    AnsharConfiguration config;


    @BeforeEach
    void setUp() {
        tested = new VehicleJourneyCache(csvFileParser, config);
        // clear all caches
        tested.getVjCache().clear();
    }

    @Test
    void test_findVehicleJourney_whenCacheIsEmpty_returnsNothing() {
        assertTrue(tested.getVjCache().isEmpty(), "cache should be empty");

        var output = tested.findVehicleJourney("KEY");

        assertTrue(output.isEmpty(), "should return nothing");
    }

    @Test
    void test_findVehicleJourney_whenKeyNotInCache_returnsNothing() {
        VehicleJourney expectedVj = new VehicleJourney(null, null, null, 1);
        tested.getVjCache().put("KEY", expectedVj);

        var output = tested.findVehicleJourney("KEY2");

        assertTrue(output.isEmpty(), "should return nothing");
    }

    @Test
    void test_findVehicleJourney_whenKeyInCache_returnsValue() {
        VehicleJourney expectedVj = new VehicleJourney(null, null, null, 1);
        tested.getVjCache().put("KEY", expectedVj);

        var output = tested.findVehicleJourney("KEY");

        assertTrue(output.isPresent(), "should return vj");
        assertEquals(expectedVj, output.get(), "should return vj");
    }

    @Test
    void test_refill_whenParsingVjMappingCsvFails_thenVjMappingCacheIsEmpty() throws IOException {
        when(csvFileParser.parseVjMappingCsv()).thenThrow(new IOException("Error"));

        tested.refill();

        assertTrue(tested.getVjCache().isEmpty(), "vj cache should be empty");
    }

    @Test
    void test_refill_whenParsingVjMappingCsvIsSuccessful_thenVjMappingCacheIsFilled() throws IOException {
        var expected = Map.of("KEY", new VehicleJourney(null, null, null, 1));
        when(csvFileParser.parseVjMappingCsv()).thenReturn(new VJMapping(expected, Map.of()));

        tested.refill();

        assertEquals(expected, tested.getVjCache(), "vj cache should be filled");
    }

    @Test
    void test_refill_whenCacheIsEmpty_thenRefillIt() throws IOException {
        VehicleJourney expectedVj = new VehicleJourney(null, null, null, 1);
        Map<String, VehicleJourney> expectedVjCache = Map.of("KEY", expectedVj);
        when(csvFileParser.parseVjMappingCsv()).thenReturn(new VJMapping(expectedVjCache, Map.of()));
        doNothing().when(config).setVJCacheLoaded(true);

        assertTrue(MapUtils.isEmpty(tested.getVjCache()), "ineo VJ cache should not be filled");

        // Act
        tested.refill();

        // Assert
        assertEquals(expectedVjCache, tested.getVjCache(), "vj cache should be filled");
    }

    @Test
    void test_refill_whenCacheIsNotEmpty_thenClearAndRefillIt() throws IOException {
        // Arrange
        Map<String, VehicleJourney> expectedVjCache = Map.of("KEY", new VehicleJourney(null, null, null, 1));
        when(csvFileParser.parseVjMappingCsv()).thenReturn(new VJMapping(expectedVjCache, Map.of()));
        // Make sure caches are not empty
        tested.getVjCache().put("@@@", new VehicleJourney(null, null, null, 1));

        assertTrue(MapUtils.isNotEmpty(tested.getVjCache()), "ineo VJ cache should be filled");

        // Act
        tested.refill();

        // Assert
        assertNull(tested.getVjCache().get("@@@"), "should clear ineo VJ cache before refilling");

        assertEquals(expectedVjCache, tested.getVjCache(), "vj cache should be filled");
    }


    @Test
    void test_findStopTimes_returnsRowsOfVehicleJourneyAtStopOrParentStop() throws IOException {
        VehicleJourney atStop = new VehicleJourney("DS:VehicleJourney:1", "20261130", "080000", 1);
        VehicleJourney otherStop = new VehicleJourney("DS:VehicleJourney:1", "20261130", "081000", 2);
        Map<String, List<VehicleJourney>> byStop = Map.of(
                "STOP1", List.of(atStop),
                "PARENT1", List.of(atStop),
                "STOP2", List.of(otherStop));
        when(csvFileParser.parseVjMappingCsv()).thenReturn(new VJMapping(Map.of(),
                Map.of("DS", Map.of("DS##3A##VehicleJourney##3A##1", byStop))));

        tested.refill();

        assertEquals(List.of(atStop), tested.findStopTimes("DS", "DS:VehicleJourney:1", List.of("STOP1", "PARENT1")),
                "row indexed under stop and parent stop should be returned once, raw id should be normalized");
        assertEquals(List.of(atStop), tested.findStopTimes("DS", "DS##3A##VehicleJourney##3A##1", List.of("PARENT1")));
        assertTrue(tested.findStopTimes("OTHER", "DS:VehicleJourney:1", List.of("STOP1")).isEmpty());
        assertTrue(tested.findStopTimes("DS", "DS:VehicleJourney:1", List.of("UNKNOWN")).isEmpty());
    }
}
