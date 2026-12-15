package no.rutebanken.anshar.routes.siri.theoretical;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.map.IMap;
import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.data.SmDataOrigin;
import no.rutebanken.anshar.data.collections.ExtendedHazelcastService;
import no.rutebanken.anshar.subscription.SubscriptionConfig;
import org.apache.camel.Endpoint;
import org.apache.camel.ProducerTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests of {@link TheoreticalSiriSmConsumer#integrate} and of the cron run.
 */
class TheoreticalSiriSmIntegrateTest {

    private static final String HEADER = "dateyyyyMMdd,monitoringRef,stopPointName,monitoredVehicleJourneyRef,lineRef,publishedLineName,directionName,aimedDepartureTime,aimedArrivalTime,originRef,originName,destinationRef,destinationName";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path directory;

    private SubscriptionConfig subscriptionConfig;
    private TaskScheduler taskScheduler;
    private IMap<String, Object> lockMap;
    private ProducerTemplate smProducer;
    private ProducerTemplate jobEventProducer;
    private TheoreticalSiriSmConsumer consumer;

    @BeforeEach
    void setUp() throws Exception {
        subscriptionConfig = mock(SubscriptionConfig.class);
        taskScheduler = mock(TaskScheduler.class);

        ExtendedHazelcastService hazelcastService = mock(ExtendedHazelcastService.class);
        HazelcastInstance hazelcastInstance = mock(HazelcastInstance.class);
        lockMap = mock(IMap.class);
        when(hazelcastService.getHazelcastInstance()).thenReturn(hazelcastInstance);
        when(hazelcastInstance.getMap(TheoreticalSiriSmConsumer.LOCK_MAP)).thenReturn((IMap) lockMap);
        when(lockMap.tryLock(anyString(), anyLong(), any(TimeUnit.class), anyLong(), any(TimeUnit.class))).thenReturn(true);

        consumer = new TheoreticalSiriSmConsumer(new CsvDataToSiriConverter(), subscriptionConfig, taskScheduler, hazelcastService);
        smProducer = mock(ProducerTemplate.class);
        jobEventProducer = mock(ProducerTemplate.class);
        ReflectionTestUtils.setField(consumer, "smFromTheoreticalDataProducer", smProducer);
        ReflectionTestUtils.setField(consumer, "jobEventProducer", jobEventProducer);
        ReflectionTestUtils.setField(consumer, "dataDirectoryPath", directory.toString());
        ReflectionTestUtils.setField(consumer, "fileSuffix", "_th_sm.csv");
        ReflectionTestUtils.setField(consumer, "siriFromThDatasets", List.of("ALLOWED"));
    }

    @Test
    void manualCallIntegratesDatasetOutsideAllowListAndSendsOneMessagePerMonitoringRef() throws Exception {
        withStopParameters("MANUAL");
        writeFile("manual",
                row(today(), "S1", "VJ1", "080000"),
                row(today(), "S2", "VJ1", "081000"),
                row(today(), "S1", "VJ2", "090000"),
                row("20000101", "S3", "VJ3", "090000"));

        IntegrationReport report = consumer.integrate("MaNuAl", ThSmTrigger.ISHTAR, true);

        assertThat(report.getStatus()).isEqualTo(IntegrationReport.STATUS_OK);
        assertThat(report.getDataset()).isEqualTo("manual");
        assertThat(report.getRowsRead()).isEqualTo(3);
        assertThat(report.getMessagesSent()).isEqualTo(2);
        assertThat(report.getHttpStatus()).isEqualTo(200);
        verify(smProducer, times(2)).asyncRequestBodyAndHeaders((Endpoint) any(), any(), anyMap());
        verify(lockMap).unlock("th-sm-manual");
    }

    @Test
    void cronSkipsDatasetOutsideAllowList() throws Exception {
        withStopParameters("MANUAL");
        writeFile("manual", row(today(), "S1", "VJ1", "080000"));

        consumer.ingestSiriSmData(ThSmTrigger.CRON);

        verify(smProducer, never()).asyncRequestBodyAndHeaders((Endpoint) any(), any(), anyMap());
        verify(jobEventProducer, never()).sendBody(any());
    }

    @Test
    void cronIntegratesDatasetOfAllowList() throws Exception {
        withStopParameters("ALLOWED");
        writeFile("allowed", row(today(), "S1", "VJ1", "080000"));

        consumer.ingestSiriSmData(ThSmTrigger.CRON);

        verify(smProducer).asyncRequestBodyAndHeaders((Endpoint) any(), any(), anyMap());
        assertThat(sentJobEvent().get("triggerOrigin").asText()).isEqualTo("CRON");
    }

    @Test
    void missingStopParametersWithFailFastFailsWithoutRetry() throws Exception {
        when(subscriptionConfig.getIdParametersForDataset(any(), any())).thenReturn(Optional.empty());
        writeFile("manual", row(today(), "S1", "VJ1", "080000"));

        IntegrationReport report = consumer.integrate("manual", ThSmTrigger.ISHTAR, true);

        assertThat(report.getStatus()).isEqualTo(IntegrationReport.STATUS_FAILED);
        assertThat(report.getError()).isEqualTo(IntegrationReport.Error.MISSING_STOP_ID_PROCESSING);
        assertThat(report.getHttpStatus()).isEqualTo(422);
        verify(taskScheduler, never()).schedule(any(Runnable.class), any(Instant.class));
        assertThat(sentJobEvent().get("state").asText()).isEqualTo("FAILED");
    }

    @Test
    void missingStopParametersWithoutFailFastSchedulesRetryWithoutJobEvent() throws Exception {
        when(subscriptionConfig.getIdParametersForDataset(any(), any())).thenReturn(Optional.empty());
        writeFile("allowed", row(today(), "S1", "VJ1", "080000"));

        consumer.ingestSiriSmData(ThSmTrigger.STARTUP);

        verify(taskScheduler).schedule(any(Runnable.class), any(Instant.class));
        verify(jobEventProducer, never()).sendBody(any());
        verify(smProducer, never()).asyncRequestBodyAndHeaders((Endpoint) any(), any(), anyMap());
        verify(lockMap).unlock("th-sm-allowed");
    }

    @Test
    void missingFileGivesNoFile() {
        IntegrationReport report = consumer.integrate("absent", ThSmTrigger.ISHTAR, true);

        assertThat(report.getError()).isEqualTo(IntegrationReport.Error.NO_FILE);
        assertThat(report.getHttpStatus()).isEqualTo(404);
    }

    @Test
    void noRowForTodayGivesNoData() throws Exception {
        withStopParameters("MANUAL");
        writeFile("manual", row("20000101", "S1", "VJ1", "080000"));

        IntegrationReport report = consumer.integrate("manual", ThSmTrigger.ISHTAR, true);

        assertThat(report.getError()).isEqualTo(IntegrationReport.Error.NO_DATA);
        assertThat(report.getHttpStatus()).isEqualTo(404);
    }

    @Test
    void runAlreadyInProgressGivesBusyWithoutJobEvent() throws Exception {
        when(lockMap.tryLock(anyString(), anyLong(), any(TimeUnit.class), anyLong(), any(TimeUnit.class))).thenReturn(false);
        withStopParameters("MANUAL");
        writeFile("manual", row(today(), "S1", "VJ1", "080000"));

        IntegrationReport report = consumer.integrate("manual", ThSmTrigger.ISHTAR, true);

        assertThat(report.getError()).isEqualTo(IntegrationReport.Error.BUSY);
        assertThat(report.getHttpStatus()).isEqualTo(409);
        verify(jobEventProducer, never()).sendBody(any());
        verify(lockMap, never()).unlock(any());
    }

    @Test
    void jobEventIsSentAtTheEndOfTheRun() throws Exception {
        withStopParameters("MANUAL");
        writeFile("manual",
                row(today(), "S1", "VJ1", "080000"),
                row(today(), "S2", "VJ1", "081000"));

        consumer.integrate("MANUAL", ThSmTrigger.ISHTAR, true);

        JsonNode event = sentJobEvent();
        assertThat(event.get("domain").asText()).isEqualTo("TIMETABLE");
        assertThat(event.get("action").asText()).isEqualTo("TH_SM_INTEGRATION");
        assertThat(event.get("state").asText()).isEqualTo("OK");
        assertThat(event.get("referential").asText()).isEqualTo("manual");
        assertThat(event.get("triggerOrigin").asText()).isEqualTo("ISHTAR");
        assertThat(event.get("correlationId").asText()).isNotBlank();
        assertThat(event.get("eventTime")).isNotNull();
        assertThat(event.has("providerId")).isFalse();
        assertThat(event.has("externalId")).isFalse();
        assertThat(event.has("description")).isFalse();
        assertThat(MAPPER.readTree(event.get("metrics").asText()))
                .isEqualTo(MAPPER.readTree("{\"rowsRead\":2,\"messagesSent\":2}"));
    }

    @Test
    void failedRunJobEventCarriesErrorInDescription() throws Exception {
        withStopParameters("MANUAL");
        writeFile("manual", row("20000101", "S1", "VJ1", "080000"));

        consumer.integrate("manual", ThSmTrigger.ISHTAR, true);

        JsonNode event = sentJobEvent();
        assertThat(event.get("state").asText()).isEqualTo("FAILED");
        assertThat(event.get("description").asText()).startsWith("NO_DATA: ");
    }

    @Test
    void originAndDestinationRefValuesHaveOutputPrefixRemoved() throws Exception {
        IdProcessingParameters stopParameters = new IdProcessingParameters();
        stopParameters.setDatasetId("MANUAL");
        stopParameters.setObjectType(ObjectType.STOP);
        stopParameters.setOutputPrefixToAdd("OUT:Quay:");
        when(subscriptionConfig.getIdParametersForDataset(any(), any())).thenReturn(Optional.empty());
        when(subscriptionConfig.getIdParametersForDataset("MANUAL", ObjectType.STOP)).thenReturn(Optional.of(stopParameters));
        Files.writeString(directory.resolve("manual_th_sm.csv"), HEADER + "\n"
                + today() + ",OUT:Quay:S1,Stop,VJ1,L1,Line,A,080000,080000,OUT:Quay:S0,Origin,OUT:Quay:S9,Destination\n");

        consumer.integrate("manual", ThSmTrigger.ISHTAR, true);

        ArgumentCaptor<Object> siri = ArgumentCaptor.forClass(Object.class);
        verify(smProducer).asyncRequestBodyAndHeaders((Endpoint) any(), siri.capture(), anyMap());
        uk.org.siri.siri20.MonitoredStopVisit visit = ((uk.org.siri.siri20.Siri) siri.getValue())
                .getServiceDelivery().getStopMonitoringDeliveries().getFirst().getMonitoredStopVisits().getFirst();
        assertThat(visit.getMonitoredVehicleJourney().getOriginRef().getValue()).isEqualTo("S0");
        assertThat(visit.getMonitoredVehicleJourney().getDestinationRef().getValue()).isEqualTo("S9");
    }

    @Test
    void messagesAreMarkedWithTheoreticalOrigin() throws Exception {
        withStopParameters("MANUAL");
        writeFile("manual", row(today(), "S1", "VJ1", "080000"));

        consumer.integrate("manual", ThSmTrigger.ISHTAR, true);

        ArgumentCaptor<Map<String, Object>> headers = ArgumentCaptor.forClass(Map.class);
        verify(smProducer).asyncRequestBodyAndHeaders((Endpoint) any(), any(), headers.capture());
        assertThat(headers.getValue()).containsEntry(SmDataOrigin.HEADER_NAME, "THEORETICAL");
    }

    @Test
    void expiredLockLeaseDoesNotFailTheRun() throws Exception {
        doThrow(new IllegalMonitorStateException("not owner")).when(lockMap).unlock(anyString());
        withStopParameters("MANUAL");
        writeFile("manual", row(today(), "S1", "VJ1", "080000"));

        IntegrationReport report = consumer.integrate("manual", ThSmTrigger.ISHTAR, true);

        assertThat(report.getStatus()).isEqualTo(IntegrationReport.STATUS_OK);
        assertThat(sentJobEvent().get("state").asText()).isEqualTo("OK");
    }

    private void withStopParameters(String datasetId) {
        IdProcessingParameters stopParameters = new IdProcessingParameters();
        stopParameters.setDatasetId(datasetId);
        stopParameters.setObjectType(ObjectType.STOP);
        when(subscriptionConfig.getIdParametersForDataset(any(), any())).thenReturn(Optional.empty());
        when(subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.STOP)).thenReturn(Optional.of(stopParameters));
    }

    private void writeFile(String datasetId, String... rows) throws Exception {
        StringBuilder content = new StringBuilder(HEADER).append("\n");
        for (String row : rows) {
            content.append(row).append("\n");
        }
        Files.writeString(directory.resolve(datasetId + "_th_sm.csv"), content.toString());
    }

    private static String row(String date, String stop, String vehicleJourney, String time) {
        return date + "," + stop + ",Stop " + stop + "," + vehicleJourney + ",L1,Line 1,A," + time + "," + time + ",S1,Origin,S9,Destination";
    }

    private static String today() {
        return LocalDate.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
    }

    private JsonNode sentJobEvent() throws Exception {
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(jobEventProducer).sendBody(body.capture());
        return MAPPER.readTree((String) body.getValue());
    }
}
