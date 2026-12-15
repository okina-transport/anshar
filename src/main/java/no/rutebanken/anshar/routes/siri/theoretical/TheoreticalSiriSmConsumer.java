package no.rutebanken.anshar.routes.siri.theoretical;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.hazelcast.map.IMap;
import lombok.extern.slf4j.Slf4j;
import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.data.SmDataOrigin;
import no.rutebanken.anshar.data.collections.ExtendedHazelcastService;
import no.rutebanken.anshar.subscription.SubscriptionConfig;
import org.apache.camel.Produce;
import org.apache.camel.ProducerTemplate;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import uk.org.siri.siri20.MonitoredStopVisit;
import uk.org.siri.siri20.ServiceDelivery;
import uk.org.siri.siri20.Siri;
import uk.org.siri.siri20.StopMonitoringDeliveryStructure;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
@Slf4j
public class TheoreticalSiriSmConsumer {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter HOUR_FORMATTER = DateTimeFormatter.ofPattern("HHmmss");
    private static final ZoneId PARIS_ZONE_ID = ZoneId.of("Europe/Paris");
    private static final String DATASET_ID_HEADER_NAME = "datasetId";
    private static final String URL_HEADER_NAME = "URL";
    static final String LOCK_MAP = "ansharRouteLockMap";
    private static final long LOCK_LEASE_MINUTES = 30;

    private final CsvDataToSiriConverter csvDataToSiriConverter;

    private final SubscriptionConfig subscriptionConfig;

    private final TaskScheduler taskScheduler;

    private final ExtendedHazelcastService hazelcastService;

    @Value("${anshar.generate-siri-from-th.directory}")
    private String dataDirectoryPath;

    @Value("${anshar.generate-siri-from-th.file-suffix}")
    private String fileSuffix;


    @Value("${anshar.generate-siri-from-th.datasets:}")
    private List<String> siriFromThDatasets;

    @Produce("direct:send.sm.from.th.to.realtime.server")
    protected ProducerTemplate smFromTheoreticalDataProducer;

    @Produce(ThSmJobEvent.SEND_JOB_EVENT_ROUTE)
    protected ProducerTemplate jobEventProducer;

    public TheoreticalSiriSmConsumer(CsvDataToSiriConverter csvDataToSiriConverter, SubscriptionConfig subscriptionConfig,
                                     TaskScheduler taskScheduler, ExtendedHazelcastService hazelcastService) {
        this.csvDataToSiriConverter = csvDataToSiriConverter;
        this.subscriptionConfig = subscriptionConfig;
        this.taskScheduler = taskScheduler;
        this.hazelcastService = hazelcastService;
    }

    /**
     * Cron and startup: integrates every file of the directory, restricted by the anshar.generate-siri-from-th.datasets
     * allow-list. Missing STOP idProcessing parameters are retried every 30 s.
     */
    public void ingestSiriSmData(ThSmTrigger trigger) {
        log.info("starting ingest siri sm TH data ({})", trigger);
        if (StringUtils.isBlank(dataDirectoryPath)) {
            log.error("No directory specified");
            return;
        }
        Path directoryPath = Paths.get(dataDirectoryPath);
        try (Stream<Path> paths = Files.list(directoryPath)) {
            paths.filter(path -> Strings.CS.endsWith(path.getFileName().toString(), fileSuffix))
                    .forEach(path -> {
                        String datasetId = Strings.CS.removeEnd(path.getFileName().toString(), fileSuffix);
                        if (isAllowedToBuildSmFromTH(datasetId)) {
                            run(new IntegrationRun(datasetId, path, trigger, false));
                        }
                    });
        } catch (IOException e) {
            log.error("Error parsing siri sm data csv files", e);
        }
    }

    /**
     * Integrates the file of one dataset: {@code <directory>/<datasetId lower case><suffix>}. Used by the manual call
     * (Ishtar), which ignores the allow-list.
     */
    public IntegrationReport integrate(String datasetId, ThSmTrigger trigger, boolean failFast) {
        Path path = Paths.get(StringUtils.defaultString(dataDirectoryPath), datasetId.toLowerCase(Locale.ROOT) + fileSuffix);
        return run(new IntegrationRun(datasetId, path, trigger, failFast));
    }

    IntegrationReport run(IntegrationRun run) {
        String dataset = run.datasetId().toLowerCase(Locale.ROOT);
        IntegrationReport report = new IntegrationReport(dataset, run.trigger());

        IMap<String, Object> lockMap = hazelcastService.getHazelcastInstance().getMap(LOCK_MAP);
        String lockKey = "th-sm-" + dataset;
        boolean locked;
        try {
            locked = lockMap.tryLock(lockKey, 0, TimeUnit.SECONDS, LOCK_LEASE_MINUTES, TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            locked = false;
        }
        if (!locked) {
            log.info("TH SM integration already running for {}, {} run skipped", dataset, run.trigger());
            return report.failed(IntegrationReport.Error.BUSY, "An integration is already running for " + dataset);
        }

        try {
            doRun(run, report);
        } catch (Exception e) {
            log.error("Error while integrating theoretical siri sm data of {}", dataset, e);
            report.failed(IntegrationReport.Error.INTERNAL_ERROR, "Integration failed, see Anshar logs");
        } finally {
            unlock(lockMap, lockKey);
        }

        if (report.isRetryScheduled()) {
            IntegrationRun retry = new IntegrationRun(run.datasetId(), run.path(), run.trigger(), false);
            taskScheduler.schedule(() -> run(retry), Instant.now().plusSeconds(30));
        } else {
            sendJobEvent(report);
        }
        return report;
    }

    private static void unlock(IMap<String, Object> lockMap, String lockKey) {
        try {
            lockMap.unlock(lockKey);
        } catch (IllegalMonitorStateException e) {
            // lease expired during the run: the lock is no longer held by this thread
            log.warn("TH SM lock {} already released (lease of {} min expired)", lockKey, LOCK_LEASE_MINUTES);
        }
    }

    private void doRun(IntegrationRun run, IntegrationReport report) throws IOException {
        String datasetId = run.datasetId().toUpperCase(Locale.ROOT);
        Path path = run.path();
        if (!Files.isRegularFile(path)) {
            report.failed(IntegrationReport.Error.NO_FILE, "File not found: " + path.getFileName());
            return;
        }

        List<CSVRecord> todayRecords = readTodayRecords(path);
        if (todayRecords.isEmpty()) {
            report.failed(IntegrationReport.Error.NO_DATA, "No row for " + LocalDate.now(PARIS_ZONE_ID) + " in " + path.getFileName());
            return;
        }
        report.rowsRead(todayRecords.size());

        if (subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.STOP).isEmpty()) {
            if (run.failFast()) {
                report.failed(IntegrationReport.Error.MISSING_STOP_ID_PROCESSING, "STOP idProcessing parameters missing for " + datasetId);
            } else {
                log.info("idProcessing not existing for datasetId :{}. Trying again in 30s", datasetId);
                report.retryScheduled();
            }
            return;
        }

        // a visit that already has real time (same item identifier, monitored) is not replaced by the store
        List<MonitoredStopVisit> monitoredStopVisits = toStopMonitoringInfos(datasetId, todayRecords)
                .stream()
                .map(csvDataToSiriConverter::mapToStopVisit)
                .collect(Collectors.toList());
        List<Siri> siriMessages = splitByMonitoringRef(monitoredStopVisits);
        for (Siri siri : siriMessages) {
            sendSMToRealTimeServer(siri, datasetId);
        }
        report.ok(todayRecords.size(), siriMessages.size());
    }

    private List<CSVRecord> readTodayRecords(Path path) throws IOException {
        List<CSVRecord> todayRecords = new ArrayList<>();
        LocalDate today = LocalDate.now(PARIS_ZONE_ID);
        try (BufferedReader reader = Files.newBufferedReader(path);
             CSVParser csvParser = CSVParser.parse(reader,
                     CSVFormat.DEFAULT.builder()
                             .setDelimiter(',')
                             .setHeader()
                             .setSkipHeaderRecord(true)
                             .get())) {
            for (CSVRecord csvRecord : csvParser) {
                if (today.equals(LocalDate.parse(csvRecord.get("dateyyyyMMdd"), DATE_FORMATTER))) {
                    todayRecords.add(csvRecord);
                }
            }
        }
        return todayRecords;
    }

    private List<TheoreticalStopMonitoringInfo> toStopMonitoringInfos(String datasetId, List<CSVRecord> records) {
        IdProcessingParameters emptyIdProcessing = new IdProcessingParameters();
        IdProcessingParameters lineIdProcessingParameters = subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.LINE).orElse(emptyIdProcessing);
        IdProcessingParameters stopIdProcessingParameters = subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.STOP).orElse(emptyIdProcessing);
        IdProcessingParameters vehicleJourneyIdProcessingParameters = subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.VEHICLE_JOURNEY).orElse(emptyIdProcessing);

        if (StringUtils.isNotEmpty(vehicleJourneyIdProcessingParameters.getOutputPrefixToAdd())) {
            IdProcessingParameters replacedIdProcessing = new IdProcessingParameters();
            replacedIdProcessing.setObjectType(ObjectType.VEHICLE_JOURNEY);
            replacedIdProcessing.setDatasetId(vehicleJourneyIdProcessingParameters.getDatasetId());
            replacedIdProcessing.setInputPrefixToRemove(vehicleJourneyIdProcessingParameters.getInputPrefixToRemove());
            replacedIdProcessing.setInputSuffixToRemove(vehicleJourneyIdProcessingParameters.getInputSuffixToRemove());
            replacedIdProcessing.setOutputPrefixToAdd(vehicleJourneyIdProcessingParameters.getOutputPrefixToAdd().replace(":ServiceJourney:", ":VehicleJourney:"));
            replacedIdProcessing.setOutputSuffixToAdd(vehicleJourneyIdProcessingParameters.getOutputSuffixToAdd());
            vehicleJourneyIdProcessingParameters = replacedIdProcessing;
        }

        List<TheoreticalStopMonitoringInfo> infos = new ArrayList<>();
        for (CSVRecord csvRecord : records) {
            infos.add(TheoreticalStopMonitoringInfo.builder()
                    .date(LocalDate.parse(csvRecord.get("dateyyyyMMdd"), DATE_FORMATTER))
                    .monitoringRef(stopIdProcessingParameters.revertTransformationToString(csvRecord.get("monitoringRef")))
                    .stopPointName(csvRecord.get("stopPointName"))
                    .monitoredVehicleJourneyRef(vehicleJourneyIdProcessingParameters.removeOutputPrefixAndSuffix(csvRecord.get("monitoredVehicleJourneyRef")))
                    .lineRef(lineIdProcessingParameters.revertTransformationToString(csvRecord.get("lineRef")))
                    .publishedLineName(csvRecord.get("publishedLineName"))
                    .directionName(csvRecord.get("directionName"))
                    .aimedDepartureTime(LocalTime.parse(csvRecord.get("aimedDepartureTime"), HOUR_FORMATTER))
                    .aimedArrivalTime(LocalTime.parse(csvRecord.get("aimedArrivalTime"), HOUR_FORMATTER))
                    .originRef(stopIdProcessingParameters.removeOutputPrefixAndSuffix(csvRecord.get("originRef")))
                    .originName(csvRecord.get("originName"))
                    .destinationRef(stopIdProcessingParameters.removeOutputPrefixAndSuffix(csvRecord.get("destinationRef")))
                    .destinationName(csvRecord.get("destinationName"))
                    .build());
        }
        return infos;
    }

    private boolean isAllowedToBuildSmFromTH(String datasetId) {
        return CollectionUtils.isEmpty(siriFromThDatasets) || siriFromThDatasets.stream()
                .anyMatch(current -> Strings.CI.equals(current, datasetId));
    }

    private List<Siri> splitByMonitoringRef(List<MonitoredStopVisit> visitsToSort) {

        Map<String, List<MonitoredStopVisit>> stopVisitsByRef = new HashMap<>();
        List<Siri> results = new ArrayList<>();

        for (MonitoredStopVisit monitoredStopVisit : visitsToSort) {
            String monitoringRef = monitoredStopVisit.getMonitoringRef().getValue();

            if (stopVisitsByRef.containsKey(monitoringRef)) {
                stopVisitsByRef.get(monitoringRef).add(monitoredStopVisit);
            } else {
                List<MonitoredStopVisit> monitoredStopVisits = new ArrayList<>();
                monitoredStopVisits.add(monitoredStopVisit);
                stopVisitsByRef.put(monitoringRef, monitoredStopVisits);
            }
        }

        for (List<MonitoredStopVisit> visits : stopVisitsByRef.values()) {
            Siri siri = new Siri();
            ServiceDelivery delivery = new ServiceDelivery();
            StopMonitoringDeliveryStructure smDeliveryStruct = new StopMonitoringDeliveryStructure();
            smDeliveryStruct.getMonitoredStopVisits().addAll(visits);
            delivery.getStopMonitoringDeliveries().add(smDeliveryStruct);
            siri.setServiceDelivery(delivery);
            results.add(siri);
        }
        return results;
    }


    private void sendSMToRealTimeServer(Siri siriToSend, String datasetId) {
        Map<String, Object> headers = new HashMap<>();
        headers.put(DATASET_ID_HEADER_NAME, datasetId);
        headers.put(URL_HEADER_NAME, datasetId);
        headers.put(SmDataOrigin.HEADER_NAME, SmDataOrigin.THEORETICAL.name());
        smFromTheoreticalDataProducer.asyncRequestBodyAndHeaders(smFromTheoreticalDataProducer.getDefaultEndpoint(), siriToSend, headers);
    }

    private void sendJobEvent(IntegrationReport report) {
        try {
            jobEventProducer.sendBody(ThSmJobEvent.from(report).toJson());
        } catch (JsonProcessingException | RuntimeException e) {
            log.warn("Unable to send TH SM integration JobEvent for {}: {}", report.getDataset(), e.getMessage());
        }
    }

    /**
     * One integration run of a dataset file. failFast: report a missing STOP idProcessing instead of retrying in 30 s.
     */
    record IntegrationRun(String datasetId, Path path, ThSmTrigger trigger, boolean failFast) {
    }
}
