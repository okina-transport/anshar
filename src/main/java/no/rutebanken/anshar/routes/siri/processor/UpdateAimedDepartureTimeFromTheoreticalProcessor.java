package no.rutebanken.anshar.routes.siri.processor;

import lombok.extern.slf4j.Slf4j;
import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.routes.mapping.VehicleJourney.VehicleJourneyCache;
import no.rutebanken.anshar.routes.siri.transformer.ApplicationContextHolder;
import no.rutebanken.anshar.routes.siri.transformer.ValueAdapter;
import no.rutebanken.anshar.subscription.SubscriptionConfig;
import org.apache.commons.lang3.StringUtils;
import uk.org.siri.siri21.*;

import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Overrides AimedDepartureTime of incoming SIRI SM (MonitoredCall), VM (MonitoredCall) and
 * ET (RecordedCalls / EstimatedCalls) with the theoretical time found in the vehicle journey mapping file
 * (see {@link VehicleJourneyCache}) for the (vehicle journey, stop) of the call.
 * <p>
 * Matching:
 * <ul>
 *     <li>vehicle journey and stop ids are tried as received, then without the input prefix/suffix, then without
 *     the output prefix/suffix of the dataset IdProcessingParameters. The stop may match the stop or the parent stop</li>
 *     <li>when the call has a reference time (first non null of aimed departure, aimed arrival, expected departure,
 *     expected arrival, then actual arrival for SM/VM/ET recorded calls), the row whose theoretical time is the
 *     closest to it is chosen (several dates, stop served twice)</li>
 *     <li>otherwise the row matching vehicle journey and stop is used; if several remain (several dates),
 *     the one closest to now</li>
 * </ul>
 * When no theoretical time is found, the call is left untouched.
 */
@Slf4j
public class UpdateAimedDepartureTimeFromTheoreticalProcessor extends ValueAdapter implements PostProcessor {

    private static final DateTimeFormatter DF_YYYYMMDD = DateTimeFormatter.ofPattern("yyyyMMdd");

    private final String datasetId;

    private transient VehicleJourneyCache vjCache;

    private transient SubscriptionConfig subscriptionConfig;

    public UpdateAimedDepartureTimeFromTheoreticalProcessor(String datasetId) {
        this.datasetId = datasetId;
        this.vjCache = ApplicationContextHolder.getContext().getBean(VehicleJourneyCache.class);
        this.subscriptionConfig = ApplicationContextHolder.getContext().getBean(SubscriptionConfig.class);
    }

    public UpdateAimedDepartureTimeFromTheoreticalProcessor(String datasetId, VehicleJourneyCache vjCache,
                                                            SubscriptionConfig subscriptionConfig) {
        this.datasetId = datasetId;
        this.vjCache = vjCache;
        this.subscriptionConfig = subscriptionConfig;
    }

    @Override
    protected String apply(String text) {
        return null;
    }

    @Override
    public void process(Siri siri) {
        if (siri == null || siri.getServiceDelivery() == null) {
            return;
        }

        if (vjCache == null) {
            vjCache = ApplicationContextHolder.getContext().getBean(VehicleJourneyCache.class);
        }
        if (subscriptionConfig == null) {
            subscriptionConfig = ApplicationContextHolder.getContext().getBean(SubscriptionConfig.class);
        }

        IdCandidates idCandidates = new IdCandidates(
                subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.VEHICLE_JOURNEY).orElse(null),
                subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.STOP).orElse(null));

        ServiceDelivery serviceDelivery = siri.getServiceDelivery();
        processStopMonitoring(serviceDelivery.getStopMonitoringDeliveries(), idCandidates);
        processVehicleMonitoring(serviceDelivery.getVehicleMonitoringDeliveries(), idCandidates);
        processEstimatedTimetables(serviceDelivery.getEstimatedTimetableDeliveries(), idCandidates);
    }

    private void processStopMonitoring(List<StopMonitoringDeliveryStructure> deliveries, IdCandidates idCandidates) {
        if (deliveries == null) {
            return;
        }
        for (StopMonitoringDeliveryStructure delivery : deliveries) {
            if (delivery == null || delivery.getMonitoredStopVisits() == null) {
                continue;
            }
            for (MonitoredStopVisit visit : delivery.getMonitoredStopVisits()) {
                try {
                    String monitoringRef = visit.getMonitoringRef() != null ? visit.getMonitoringRef().getValue() : null;
                    processMonitoredVehicleJourney(visit.getMonitoredVehicleJourney(), monitoringRef, idCandidates);
                } catch (Exception e) {
                    log.debug("Error while updating AimedDepartureTime on SM item: {}", visit.getItemIdentifier(), e);
                }
            }
        }
    }

    private void processVehicleMonitoring(List<VehicleMonitoringDeliveryStructure> deliveries, IdCandidates idCandidates) {
        if (deliveries == null) {
            return;
        }
        for (VehicleMonitoringDeliveryStructure delivery : deliveries) {
            if (delivery == null || delivery.getVehicleActivities() == null) {
                continue;
            }
            for (VehicleActivityStructure activity : delivery.getVehicleActivities()) {
                try {
                    processMonitoredVehicleJourney(activity.getMonitoredVehicleJourney(),
                            stopPointRefValue(activity.getMonitoredVehicleJourney()), idCandidates);
                } catch (Exception e) {
                    log.debug("Error while updating AimedDepartureTime on VM item: {}", activity.getItemIdentifier(), e);
                }
            }
        }
    }

    private void processMonitoredVehicleJourney(MonitoredVehicleJourneyStructure journey, String stopId, IdCandidates idCandidates) {
        if (journey == null || journey.getMonitoredCall() == null || journey.getFramedVehicleJourneyRef() == null) {
            return;
        }
        MonitoredCallStructure call = journey.getMonitoredCall();

        updateAimedDepartureTime(
                journey.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef(),
                stopId,
                firstNonNull(call.getAimedDepartureTime(), call.getAimedArrivalTime(), call.getExpectedDepartureTime(), call.getExpectedArrivalTime(), call.getActualArrivalTime()),
                call::setAimedDepartureTime,
                idCandidates);
    }

    private static String stopPointRefValue(MonitoredVehicleJourneyStructure journey) {
        if (journey == null || journey.getMonitoredCall() == null || journey.getMonitoredCall().getStopPointRef() == null) {
            return null;
        }
        return journey.getMonitoredCall().getStopPointRef().getValue();
    }

    private void processEstimatedTimetables(List<EstimatedTimetableDeliveryStructure> deliveries, IdCandidates idCandidates) {
        if (deliveries == null) {
            return;
        }
        for (EstimatedTimetableDeliveryStructure delivery : deliveries) {
            if (delivery == null || delivery.getEstimatedJourneyVersionFrames() == null) {
                continue;
            }
            for (EstimatedVersionFrameStructure frame : delivery.getEstimatedJourneyVersionFrames()) {
                if (frame == null || frame.getEstimatedVehicleJourneies() == null) {
                    continue;
                }
                for (EstimatedVehicleJourney journey : frame.getEstimatedVehicleJourneies()) {
                    try {
                        processEstimatedVehicleJourney(journey, idCandidates);
                    } catch (Exception e) {
                        log.debug("Error while updating AimedDepartureTime on ET journey: {}", getVehicleJourneyRef(journey), e);
                    }
                }
            }
        }
    }

    private void processEstimatedVehicleJourney(EstimatedVehicleJourney journey, IdCandidates idCandidates) {
        String vehicleJourneyRef = getVehicleJourneyRef(journey);
        if (vehicleJourneyRef == null) {
            return;
        }

        if (journey.getRecordedCalls() != null && journey.getRecordedCalls().getRecordedCalls() != null) {
            for (RecordedCall call : journey.getRecordedCalls().getRecordedCalls()) {
                updateAimedDepartureTime(
                        vehicleJourneyRef,
                        call.getStopPointRef() != null ? call.getStopPointRef().getValue() : null,
                        firstNonNull(call.getAimedDepartureTime(), call.getAimedArrivalTime(), call.getExpectedDepartureTime(), call.getExpectedArrivalTime(), call.getActualArrivalTime()),
                        call::setAimedDepartureTime,
                        idCandidates);
            }
        }

        if (journey.getEstimatedCalls() != null && journey.getEstimatedCalls().getEstimatedCalls() != null) {
            for (EstimatedCall call : journey.getEstimatedCalls().getEstimatedCalls()) {
                updateAimedDepartureTime(
                        vehicleJourneyRef,
                        call.getStopPointRef() != null ? call.getStopPointRef().getValue() : null,
                        firstNonNull(call.getAimedDepartureTime(), call.getAimedArrivalTime(),
                                call.getExpectedDepartureTime(), call.getExpectedArrivalTime()),
                        call::setAimedDepartureTime,
                        idCandidates);
            }
        }
    }

    private static String getVehicleJourneyRef(EstimatedVehicleJourney journey) {
        if (journey.getFramedVehicleJourneyRef() != null
                && StringUtils.isNotBlank(journey.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef())) {
            return journey.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef();
        }
        if (journey.getDatedVehicleJourneyRef() != null && StringUtils.isNotBlank(journey.getDatedVehicleJourneyRef().getValue())) {
            return journey.getDatedVehicleJourneyRef().getValue();
        }
        return null;
    }

    private void updateAimedDepartureTime(String vehicleJourneyRef, String stopId, ZonedDateTime arrivalTime,
                                          Consumer<ZonedDateTime> setter, IdCandidates idCandidates) {
        if (StringUtils.isBlank(vehicleJourneyRef) || StringUtils.isBlank(stopId)) {
            return;
        }

        Optional<ZonedDateTime> theoreticalTime = findTheoreticalTime(vehicleJourneyRef, stopId, arrivalTime, idCandidates);
        if (theoreticalTime.isEmpty()) {
            log.debug("No theoretical time found: datasetId:{} - vehicleJourneyRef:{} - stopId:{} - arrivalTime:{}",
                    datasetId, vehicleJourneyRef, stopId, arrivalTime);
            return;
        }
        setter.accept(theoreticalTime.get());
    }

    private Optional<ZonedDateTime> findTheoreticalTime(String vehicleJourneyRef, String stopId, ZonedDateTime arrivalTime,
                                                        IdCandidates idCandidates) {
        Set<String> stopIds = idCandidates.stopIds(stopId);
        // without arrival time, "now" is only used to pick the date when the journey is known on several dates
        ZonedDateTime reference = arrivalTime != null ? arrivalTime : ZonedDateTime.now();
        for (String vehicleJourneyId : idCandidates.vehicleJourneyIds(vehicleJourneyRef)) {
            Optional<ZonedDateTime> closest = vjCache.findStopTimes(datasetId, vehicleJourneyId, stopIds).stream()
                    .map(stopTime -> toZonedDateTime(stopTime.getDateyyyyMMdd(), stopTime.getTimeHHmmss(), reference.getZone()))
                    .flatMap(Optional::stream)
                    .min(Comparator.comparing(candidate -> Duration.between(candidate, reference).abs()));
            if (closest.isPresent()) {
                return closest;
            }
        }
        return Optional.empty();
    }

    /**
     * Converts a theoretical date (yyyyMMdd) and time (HHmmss, hours may exceed 23 for trips after midnight)
     * to a date-time, in the application time zone, expressed in the given zone.
     */
    static Optional<ZonedDateTime> toZonedDateTime(String dateyyyyMMdd, String timeHHmmss, ZoneId outputZone) {
        if (StringUtils.isBlank(dateyyyyMMdd) || StringUtils.isBlank(timeHHmmss)) {
            return Optional.empty();
        }
        String time = timeHHmmss.trim();
        if (time.length() != 6 || !StringUtils.isNumeric(time)) {
            return Optional.empty();
        }
        try {
            LocalDate date = LocalDate.parse(dateyyyyMMdd.trim(), DF_YYYYMMDD);
            int seconds = Integer.parseInt(time.substring(0, 2)) * 3600
                    + Integer.parseInt(time.substring(2, 4)) * 60
                    + Integer.parseInt(time.substring(4, 6));
            return Optional.of(date.atStartOfDay(ZoneId.systemDefault()).plusSeconds(seconds).withZoneSameInstant(outputZone));
        } catch (DateTimeParseException | NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static ZonedDateTime firstNonNull(ZonedDateTime... times) {
        return Stream.of(times).filter(Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * Ids to try when looking up theoretical data: as received, without input prefix/suffix,
     * without output prefix/suffix.
     */
    private record IdCandidates(IdProcessingParameters vjIdParameters, IdProcessingParameters stopIdParameters) {

        Set<String> vehicleJourneyIds(String id) {
            return candidates(id, vjIdParameters);
        }

        Set<String> stopIds(String id) {
            return candidates(id, stopIdParameters);
        }

        private static Set<String> candidates(String id, IdProcessingParameters parameters) {
            Set<String> ids = new LinkedHashSet<>();
            ids.add(id);
            if (parameters != null) {
                ids.add(parameters.removeInputPrefixAndSuffix(id));
                ids.add(parameters.removeOutputPrefixAndSuffix(id));
            }
            ids.removeIf(StringUtils::isBlank);
            return ids;
        }
    }
}
