package no.rutebanken.anshar.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hazelcast.map.IMap;
import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.data.collections.ExtendedHazelcastService;
import no.rutebanken.anshar.subscription.SubscriptionConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests of POST /anshar/th-sm/datasets/{datasetId}/integrations (manual TH SM integration from Ishtar).
 */
class ThSmIntegrateRouteTest extends BaseHttpTest {

    private static final Path DIRECTORY = Paths.get("src/test/resources/theoretical-data");
    private static final Path FILE = DIRECTORY.resolve("httpds_th_sm.csv");
    private static final Path FILE_WITHOUT_PARAMETERS = DIRECTORY.resolve("noparams_th_sm.csv");
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private SubscriptionConfig subscriptionConfig;

    @Autowired
    private ExtendedHazelcastService hazelcastService;

    @BeforeAll
    static void writeFiles() throws Exception {
        List<String> lines = new ArrayList<>();
        List<String> templateLines = Files.readAllLines(DIRECTORY.resolve("TEST_th_sm_template.csv"));
        lines.add(templateLines.getFirst());
        for (String line : templateLines.subList(1, templateLines.size())) {
            String[] parts = line.split(",");
            parts[0] = LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
            lines.add(String.join(",", parts));
        }
        Files.write(FILE, lines);
        Files.write(FILE_WITHOUT_PARAMETERS, lines);
    }

    @AfterAll
    static void removeFiles() throws Exception {
        Files.deleteIfExists(FILE);
        Files.deleteIfExists(FILE_WITHOUT_PARAMETERS);
    }

    @BeforeEach
    void setUpParameters() {
        subscriptionConfig.getIdProcessingParameters().clear();
        subscriptionConfig.getIdProcessingParameters().add(idParameters(ObjectType.STOP, "TEST:Quay:"));
        subscriptionConfig.getIdProcessingParameters().add(idParameters(ObjectType.VEHICLE_JOURNEY, "TEST:VehicleJourney:"));
    }

    @Test
    void integratesDatasetAndReturnsReport() throws Exception {
        JsonNode report = integrate("HttpDs", 200);

        assertThat(report.get("dataset").asText()).isEqualTo("httpds");
        assertThat(report.get("trigger").asText()).isEqualTo("ISHTAR");
        assertThat(report.get("status").asText()).isEqualTo("OK");
        assertThat(report.get("rowsRead").asInt()).isEqualTo(20);
        assertThat(report.get("messagesSent").asInt()).isEqualTo(20);
        assertThat(report.get("error").isNull()).isTrue();
        assertThat(report.has("message")).isTrue();
    }

    @Test
    void missingFileGives404() throws Exception {
        JsonNode report = integrate("UNKNOWN_DS", 404);

        assertThat(report.get("status").asText()).isEqualTo("FAILED");
        assertThat(report.get("error").asText()).isEqualTo("NO_FILE");
        assertThat(report.get("dataset").asText()).isEqualTo("unknown_ds");
    }

    @Test
    void invalidDatasetIdGives400WithoutReadingFile() throws Exception {
        JsonNode report = integrate("..httpds", 400);

        assertThat(report.get("status").asText()).isEqualTo("FAILED");
        assertThat(report.get("error").asText()).isEqualTo("INVALID_DATASET_ID");
        assertThat(report.get("message").asText()).isEqualTo("Invalid dataset id");
    }

    @Test
    void missingStopParametersGives422() throws Exception {
        JsonNode report = integrate("noparams", 422);

        assertThat(report.get("error").asText()).isEqualTo("MISSING_STOP_ID_PROCESSING");
    }

    @Test
    void runningIntegrationGives409() throws Exception {
        IMap<Object, Object> lockMap = hazelcastService.getHazelcastInstance().getMap("ansharRouteLockMap");
        lockMap.lock("th-sm-httpds");
        try {
            JsonNode report = integrate("HTTPDS", 409);

            assertThat(report.get("error").asText()).isEqualTo("BUSY");
        } finally {
            lockMap.unlock("th-sm-httpds");
        }
    }

    private static IdProcessingParameters idParameters(ObjectType objectType, String inputPrefix) {
        IdProcessingParameters parameters = new IdProcessingParameters();
        parameters.setDatasetId("HTTPDS");
        parameters.setObjectType(objectType);
        parameters.setInputPrefixToRemove(inputPrefix);
        return parameters;
    }

    private JsonNode integrate(String datasetId, int expectedStatus) throws Exception {
        String body = given()
                .when()
                .post("/anshar/th-sm/datasets/" + datasetId + "/integrations")
                .then()
                .statusCode(expectedStatus)
                .contentType("application/json")
                .extract().asString();
        return MAPPER.readTree(body);
    }

}
