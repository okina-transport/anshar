/*
 * Licensed under the EUPL, Version 1.2 or – as soon they will be approved by
 * the European Commission - subsequent versions of the EUPL (the "Licence");
 * You may not use this work except in compliance with the Licence.
 * You may obtain a copy of the Licence at:
 *
 *   https://joinup.ec.europa.eu/software/page/eupl
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the Licence is distributed on an "AS IS" basis,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the Licence for the specific language governing permissions and
 * limitations under the Licence.
 */

package no.rutebanken.anshar.data;

import com.hazelcast.collection.ISet;
import com.hazelcast.map.IMap;
import com.hazelcast.query.Predicate;
import com.hazelcast.query.Predicates;
import com.hazelcast.replicatedmap.ReplicatedMap;
import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.config.IdProcessingParameters;
import no.rutebanken.anshar.config.ObjectType;
import no.rutebanken.anshar.data.collections.ExtendedHazelcastService;
import no.rutebanken.anshar.data.util.CustomStringUtils;
import no.rutebanken.anshar.data.util.SiriObjectStorageKeyUtil;
import no.rutebanken.anshar.routes.mapping.VehicleJourneyService;
import no.rutebanken.anshar.routes.siri.helpers.SiriObjectFactory;
import no.rutebanken.anshar.subscription.SiriDataType;
import no.rutebanken.anshar.subscription.SubscriptionConfig;
import no.rutebanken.anshar.translation.SiriEntityTranslator;
import no.rutebanken.anshar.util.SiriUtils;
import no.rutebanken.anshar.util.StopMonitoringUtils;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.quartz.utils.counter.Counter;
import org.quartz.utils.counter.CounterImpl;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import uk.org.siri.siri21.*;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

@Repository
public class MonitoredStopVisits extends SiriRepository<MonitoredStopVisit> {

    public static final String EMPTY_DESTINATION = "EmptyDestination";
    private static final Logger logger = LoggerFactory.getLogger(MonitoredStopVisits.class);
    private final Set<String> localSMDatasetList = new HashSet<>();
    private final ExtendedHazelcastService hazelcastService;
    private final Map<String, Integer> smTheoricalCount = new HashMap<>();
    private final Map<String, Integer> smRealtimeCount = new HashMap<>();
    private final ReplicatedMap<SiriObjectStorageKey, String> checksumCache;
    private final IMap<SiriObjectStorageKey, String> idForPatternChanges;
    private final IMap<String, Set<SiriObjectStorageKey>> changesMap;
    private final IMap<String, Instant> lastUpdateRequested;
    private final IMap<SiriObjectStorageKey, Long> imminentDepartureWatch;
    private static final long IMMINENT_DEPARTURE_LOCK_WAIT_MILLIS = 100;
    private static final long IMMINENT_DEPARTURE_LOCK_LEASE_MILLIS = 10_000;
    private final AnsharConfiguration configuration;
    private final SiriObjectFactory siriObjectFactory;
    private final SubscriptionConfig subscriptionConfig;
    private final VehicleJourneyService vehicleJourneyService;
    @Value("${replace.colons.by.dashes.datasets:}")
    private List<String> replaceColonsInLineDatasets;
    private final SiriEntityTranslator<MonitoredStopVisit> siriEntityTranslator;

    protected MonitoredStopVisits(SubscriptionConfig subscriptionConfig, ExtendedHazelcastService hazelcastService, @Qualifier("getSmChecksumMap") ReplicatedMap<SiriObjectStorageKey, String> checksumCache, @Qualifier("getIdForPatternChangesMap") IMap<SiriObjectStorageKey, String> idForPatternChanges, @Qualifier("getMonitoredStopVisitChangesMap") IMap<String, Set<SiriObjectStorageKey>> changesMap, @Qualifier("getLastSmUpdateRequest") IMap<String, Instant> lastUpdateRequested, @Qualifier("getSmImminentDepartureWatchMap") IMap<SiriObjectStorageKey, Long> imminentDepartureWatch, AnsharConfiguration configuration, SiriObjectFactory siriObjectFactory, VehicleJourneyService vehicleJourneyService, SiriEntityTranslator<MonitoredStopVisit> siriEntityTranslator) {
        super(SiriDataType.STOP_MONITORING);
        this.subscriptionConfig = subscriptionConfig;
        this.hazelcastService = hazelcastService;
        this.checksumCache = checksumCache;
        this.idForPatternChanges = idForPatternChanges;
        this.changesMap = changesMap;
        this.lastUpdateRequested = lastUpdateRequested;
        this.imminentDepartureWatch = imminentDepartureWatch;
        this.configuration = configuration;
        this.siriObjectFactory = siriObjectFactory;
        this.vehicleJourneyService = vehicleJourneyService;
        this.siriEntityTranslator = siriEntityTranslator;
    }


    @Override
    public Collection<MonitoredStopVisit> getAll() {

        ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();
        List<MonitoredStopVisit> results = new ArrayList<>();

        for (String datasetId : datasetList) {
            results.addAll(hazelcastService.getMonitoredStopVisitsForDataset(datasetId).values());
        }
        return results;
    }

    public Set<SiriObjectStorageKey> getAllKeySets() {
        ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();
        Set<SiriObjectStorageKey> results = new HashSet<>();

        for (String datasetId : datasetList) {
            results.addAll(hazelcastService.getMonitoredStopVisitsForDataset(datasetId).keySet());
        }
        return results;
    }

    @Override
    Map<SiriObjectStorageKey, MonitoredStopVisit> getAllAsMap() {
        ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();
        Map<SiriObjectStorageKey, MonitoredStopVisit> results = new HashMap<>();

        for (String datasetId : datasetList) {
            results.putAll(hazelcastService.getMonitoredStopVisitsForDataset(datasetId));
        }
        return results;
    }

    @Override
    public int getSize() {
        return getAllKeySets().size();
    }

    public Map<String, Integer> getMonitoredDatasetSize() {
        Map<String, Integer> sizeMap = new HashMap<>();
        long t1 = System.currentTimeMillis();

        ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();

        for (String datasetId : datasetList) {
            sizeMap.put(datasetId, smRealtimeCount.getOrDefault(datasetId, 0));
        }
        logger.debug("Calculating data-distribution (SM) took {} ms: {}", (System.currentTimeMillis() - t1), sizeMap);
        return sizeMap;
    }

    public Map<String, Integer> getNotMonitoredDatasetSize() {
        Map<String, Integer> sizeMap = new HashMap<>();
        long t1 = System.currentTimeMillis();

        ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();

        for (String datasetId : datasetList) {
            sizeMap.put(datasetId, smTheoricalCount.getOrDefault(datasetId, 0));
        }
        logger.debug("Calculating data-distribution (SM) took {} ms: {}", (System.currentTimeMillis() - t1), sizeMap);
        return sizeMap;
    }

    @Override
    public void clearAllByDatasetId(String datasetId) {
        //Set<SiriObjectStorageKey> idsToRemove = monitoredStopVisits.keySet(createCodespacePredicate(datasetId));

        Set<SiriObjectStorageKey> keysToRemove = hazelcastService.getMonitoredStopVisitsForDataset(datasetId).keySet();
        logger.warn("Removing all data ({} ids) for {}", hazelcastService.getMonitoredStopVisitsForDataset(datasetId).size(), datasetId);
        hazelcastService.getMonitoredStopVisitsForDataset(datasetId).clear();


        for (SiriObjectStorageKey id : keysToRemove) {
            checksumCache.remove(id);
            idForPatternChanges.remove(id);
            imminentDepartureWatch.delete(id);
        }
        logger.warn("Removing all data done");

    }

    public void clearAll() {

        ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();


        for (String datasetId : datasetList) {
            hazelcastService.getMonitoredStopVisitsForDataset(datasetId).clear();
        }
        logger.error("Deleting all data - should only be used in test!!!");
        checksumCache.clear();
        idForPatternChanges.clear();
        changesMap.clear();
        lastUpdateRequested.clear();
        imminentDepartureWatch.clear();
    }

    public Siri createServiceDelivery(String requestorRef, String datasetId, int maxSize, Set<String> searchedStopIds, String messageId, boolean excludeTheoreticalData, long previewInterval) {
        return createServiceDelivery(requestorRef, datasetId, null, maxSize, previewInterval, searchedStopIds, new HashSet<>(), messageId, excludeTheoreticalData);
    }

    public Siri createServiceDelivery(String requestorRef, String datasetId, int maxSize, Set<String> searchedStopIds, Set<String> searchedLineIds, String messageId, boolean excludeTheoreticalData, long previewInterval) {
        return createServiceDelivery(requestorRef, datasetId, null, maxSize, previewInterval, searchedStopIds, searchedLineIds, messageId, excludeTheoreticalData);
    }

    public Siri createServiceDelivery(String requestorId, String datasetId, List<String> excludedDatasetIds, int maxSize, long previewInterval, Set<String> searchedStopIds) {
        return createServiceDelivery(requestorId, datasetId, excludedDatasetIds, maxSize, previewInterval, searchedStopIds, null, null, false);
    }

    public Siri createServiceDelivery(String requestorId, String datasetId, List<String> excludedDatasetIds, int maxSize, long previewInterval, Set<String> searchedStopIds, Set<String> searchedLineIds, String messageId, boolean excludeTheoreticalData) {

        if (requestorId == null) {
            requestorId = UUID.randomUUID().toString();
        }

        Set<SiriObjectStorageKey> requestedIds = new HashSet<>();
        if (StringUtils.isNotEmpty(datasetId)) {
            requestedIds.addAll(generateIdSet(datasetId, searchedStopIds, searchedLineIds, excludedDatasetIds));
        } else {
            requestedIds.addAll(generateIdSet(null, searchedStopIds, searchedLineIds, excludedDatasetIds));
        }


        long t1 = System.currentTimeMillis();
        Set<SiriObjectStorageKey> sizeLimitedIds = requestedIds
                .stream()
                .limit(maxSize)
                .collect(Collectors.toSet());


        long t2 = System.currentTimeMillis();

        //Remove collected objects
        sizeLimitedIds.forEach(requestedIds::remove);

        long t3 = System.currentTimeMillis();

        logger.debug("Filter by startTime: {}, limiting size: {} ms", (t2 - t1), (t3 - t2));

        t1 = System.currentTimeMillis();

        Boolean isMoreData = (sizeLimitedIds.size()) < requestedIds.size();

        Collection<MonitoredStopVisit> recoveredFromCache = getMonitoredStopVisitsFromHazelcast(datasetId, sizeLimitedIds);
        Collection<MonitoredStopVisit> finalResults = new ArrayList<>();

        if (previewInterval >= 0) {
            for (MonitoredStopVisit currentSM : recoveredFromCache) {

                long expiration = getExpiration(currentSM);
                if (expiration < previewInterval) {
                    finalResults.add(currentSM);
                }
            }
        } else {
            // no preview interval. returning all data recovered From cache
            finalResults = recoveredFromCache;
        }

        if (excludeTheoreticalData) {
            finalResults = finalResults.stream().filter(StopMonitoringUtils::isMonitored).collect(Collectors.toList());
        }


        logger.debug("Fetching data: {} ms", (System.currentTimeMillis() - t1));
        t1 = System.currentTimeMillis();

        Siri siri = siriObjectFactory.createSMServiceDelivery(finalResults, requestorId, messageId);

        logger.debug("Creating SIRI-delivery: {} sm", (System.currentTimeMillis() - t1));

        siri.getServiceDelivery().setMoreData(isMoreData);

        return siri;
    }

    private Collection<MonitoredStopVisit> getMonitoredStopVisitsFromHazelcast(String datasetId, Set<SiriObjectStorageKey> sizeLimitedIds) {

        if (StringUtils.isNotEmpty(datasetId)) {
            return hazelcastService.getMonitoredStopVisitsForDataset(datasetId).getAll(sizeLimitedIds).values();
        } else {
            ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();
            List<MonitoredStopVisit> results = new ArrayList<>();
            for (String dataset : datasetList) {
                Map<SiriObjectStorageKey, MonitoredStopVisit> datasetResults = hazelcastService.getMonitoredStopVisitsForDataset(dataset).getAll(sizeLimitedIds);
                if (MapUtils.isNotEmpty(datasetResults)) {
                    results.addAll(datasetResults.values());
                }
            }
            return results;
        }
    }

    /**
     * Generates a set of keys that matches with user's request
     *
     * @param datasetId          dataset id
     * @param searchedStopRefs   stop place ids filters
     * @param excludedDatasetIds dataset ids excluded
     * @return a set of keys matching with filters
     */
    private Set<SiriObjectStorageKey> generateIdSet(String datasetId, Set<String> searchedStopRefs, Set<String> searchedLineIds, List<String> excludedDatasetIds) {
        // Get all relevant ids
        Predicate<SiriObjectStorageKey, MonitoredStopVisit> predicate = SiriObjectStorageKeyUtil.getStopPredicate(searchedStopRefs, searchedLineIds, datasetId, excludedDatasetIds);
        if (StringUtils.isNotEmpty(datasetId)) {
            return new HashSet<>(hazelcastService.getMonitoredStopVisitsForDataset(datasetId).keySet(predicate));
        } else {
            ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();
            Set<SiriObjectStorageKey> results = new HashSet<>();
            for (String dataset : datasetList) {
                Set<SiriObjectStorageKey> datasetResults = hazelcastService.getMonitoredStopVisitsForDataset(dataset).keySet(predicate);
                if (CollectionUtils.isNotEmpty(datasetResults)) {
                    results.addAll(datasetResults);
                }
            }
            return results;

        }
    }


    @Override
    Collection<MonitoredStopVisit> getAllUpdates(String requestorId, String datasetId) {
        if (requestorId != null) {

            Set<SiriObjectStorageKey> idSet = changesMap.get(requestorId);
            lastUpdateRequested.set(requestorId, Instant.now(), configuration.getTrackingPeriodMinutes(), TimeUnit.MINUTES);
            if (idSet != null) {
                Set<SiriObjectStorageKey> datasetFilteredIdSet = new HashSet<>();

                Collection<MonitoredStopVisit> changes = new HashSet<>();
                if (datasetId != null) {
                    idSet.stream().filter(key -> key.getCodespaceId().equals(datasetId)).forEach(datasetFilteredIdSet::add);
                    changes = hazelcastService.getMonitoredStopVisitsForDataset(datasetId).getAll(datasetFilteredIdSet).values();
                } else {
                    datasetFilteredIdSet.addAll(idSet);
                    ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();
                    for (String datasetToRequest : datasetList) {
                        Map<SiriObjectStorageKey, MonitoredStopVisit> datasetResults = hazelcastService.getMonitoredStopVisitsForDataset(datasetToRequest).getAll(datasetFilteredIdSet);
                        if (MapUtils.isNotEmpty(datasetResults)) {
                            changes.addAll(datasetResults.values());
                        }
                    }
                }


                Set<SiriObjectStorageKey> existingSet = changesMap.get(requestorId);
                if (existingSet == null) {
                    existingSet = new HashSet<>();
                }

                //Remove returned ids
                existingSet.removeAll(idSet);

                logger.debug("Returning {} changes to requestorRef {}", changes.size(), requestorId);
                return changes;
            } else {

                logger.debug("Returning all to requestorRef {}", requestorId);

            }
        }

        return getAll(datasetId);
    }

    /**
     * @return All Stop monitoring that are still valid
     */
    @Override
    public Collection<MonitoredStopVisit> getAll(String datasetId) {
        if (datasetId == null) {
            return getAll();
        }

        return getValuesByDatasetId(hazelcastService.getMonitoredStopVisitsForDataset(datasetId), datasetId);
    }


    @Override
    long getExpiration(MonitoredStopVisit monitoredStopVisit) {
        return SiriUtils.getExpiration(monitoredStopVisit, configuration.getSmGraceperiodMinutes());
    }

    @Override
    public Collection<MonitoredStopVisit> addAll(String datasetId, List<MonitoredStopVisit> smList) {
        return addAll(datasetId, smList, SmDataOrigin.REALTIME);
    }

    public Collection<MonitoredStopVisit> addAll(String datasetId, List<MonitoredStopVisit> smList, SmDataOrigin origin) {
        Set<SiriObjectStorageKey> changes = new HashSet<>();
        Set<MonitoredStopVisit> addedData = new HashSet<>();

        Counter invalidLocationCounter = new CounterImpl(0);
        Counter notMeaningfulCounter = new CounterImpl(0);
        Counter outdatedCounter = new CounterImpl(0);
        Counter notUpdatedCounter = new CounterImpl(0);
        IMap<SiriObjectStorageKey, MonitoredStopVisit> currentHazelcastCache = hazelcastService.getMonitoredStopVisitsForDataset(datasetId);
        // Set<Long> deltaTimes = new HashSet<>();

        smList.stream()
                .filter(monitoredStopVisit -> monitoredStopVisit.getMonitoringRef() != null)
                .filter(monitoredStopVisit -> monitoredStopVisit.getRecordedAtTime() != null)
                .forEach(monitoredStopVisit -> {


//                    ZonedDateTime recordedAtTime = monitoredStopVisit.getRecordedAtTime();
//                    if (recordedAtTime != null) {
//                        deltaTimes.add(System.currentTimeMillis() - recordedAtTime.toInstant().toEpochMilli());
//                    }

                    String lineRef = StopMonitoringUtils.getLineRef(monitoredStopVisit).orElse(null);
                    String vehicleJourneyRef = StopMonitoringUtils.getVehicleJourneyRef(monitoredStopVisit).orElse(null);

                    String keyCriteria = monitoredStopVisit.getItemIdentifier() != null ? monitoredStopVisit.getItemIdentifier() : monitoredStopVisit.getRecordedAtTime().format(DateTimeFormatter.ISO_DATE);
                    SiriObjectStorageKey key = createKey(datasetId, keyCriteria, monitoredStopVisit.getMonitoringRef().getValue(), vehicleJourneyRef, lineRef);

                    if (!localSMDatasetList.contains(datasetId)) {
                        hazelcastService.getSharedSMDatasetList().add(datasetId);
                        localSMDatasetList.add(datasetId);
                    }

                    String currentChecksum = null;
                    ZonedDateTime validUntilTime = monitoredStopVisit.getValidUntilTime();
                    try {
                        // Calculate checksum without "ValidUntilTime" - thus ignoring "fake" updates where only validity is updated
                        monitoredStopVisit.setValidUntilTime(null);
                        currentChecksum = getChecksum(monitoredStopVisit);
                    } catch (Exception e) {
                        //Ignore - data will be updated
                    } finally {
                        //Set original ValidUntilTime back
                        monitoredStopVisit.setValidUntilTime(validUntilTime);
                    }

                    String existingChecksum = checksumCache.get(key);

                    boolean updated;
                    MonitoredStopVisit existing = null;
                    //if (existingChecksum != null && monitoredStopVisits.containsKey(key)) {
                    if (existingChecksum != null && currentHazelcastCache.containsKey(key)) {
                        //Exists - compare values

                        existing = currentHazelcastCache.get(key);

                        // theoretical data never replaces a monitored (real-time) visit
                        // if new visit's monitored status != old visit's status => update must be made
                        // else, a look on checksum is made
                        boolean realtimeReplacedByTheoretical = origin == SmDataOrigin.THEORETICAL
                                && StopMonitoringUtils.isMonitored(existing);
                        updated = !realtimeReplacedByTheoretical
                                && (StopMonitoringUtils.isMonitored(existing) != StopMonitoringUtils.isMonitored(monitoredStopVisit)
                                        || !existingChecksum.equals(currentChecksum));
                    } else {
                        //Does not exist
                        updated = true;
                    }

                    if (updated) {
                        siriEntityTranslator.handleTranslations(monitoredStopVisit, datasetId);

                        if (monitoredStopVisit.getMonitoredVehicleJourney().getDestinationRef() == null) {
                            DestinationRef destinationRef = new DestinationRef();
                            destinationRef.setValue(EMPTY_DESTINATION);
                            monitoredStopVisit.getMonitoredVehicleJourney().setDestinationRef(destinationRef);
                        }

                        if (hasNoDestinationName(monitoredStopVisit.getMonitoredVehicleJourney())) {
                            NaturalLanguageStringStructure destinationName = new NaturalLanguageStringStructure();
                            destinationName.setLang("EN");
                            destinationName.setValue(EMPTY_DESTINATION);
                            monitoredStopVisit.getMonitoredVehicleJourney().getDestinationNames().add(destinationName);
                        }

                        if (CollectionUtils.isEmpty(monitoredStopVisit.getMonitoredVehicleJourney().getPublishedLineNames())) {
                            NaturalLanguageStringStructure lineNameStruct = new NaturalLanguageStringStructure();
                            lineNameStruct.setLang("EN");
                            lineNameStruct.setValue("EMPTY_LINE");
                            monitoredStopVisit.getMonitoredVehicleJourney().getPublishedLineNames().add(lineNameStruct);
                        }

                        checksumCache.put(key, currentChecksum, 5, TimeUnit.MINUTES); //Keeping all checksums for at least 5 minutes to avoid stale data

                        boolean keep = shouldKeepIncomingData(existing, monitoredStopVisit);

                        long expiration = getExpiration(monitoredStopVisit);


                        if (expiration > 0 && keep) {
                            feedFirstOrLastJourney(datasetId, monitoredStopVisit);
                            replaceSpecialCharacters(datasetId, monitoredStopVisit);
                            changes.add(key);
                            addedData.add(monitoredStopVisit);
                            currentHazelcastCache.set(key, monitoredStopVisit, expiration, TimeUnit.MILLISECONDS);
                            checksumCache.put(key, currentChecksum, expiration, TimeUnit.MILLISECONDS);
                            watchImminentDeparture(key, monitoredStopVisit, expiration);

                        } else {
                            if (expiration < 0) {
                                registerNegativeExpiration(SiriDataType.STOP_MONITORING, datasetId);
                            }

                            outdatedCounter.increment();
                        }


                    } else {
                        notUpdatedCounter.increment();
                    }
                });

        //  recordDeltaTimes(SiriDataType.STOP_MONITORING, datasetId, deltaTimes);

        //  logger.debug("Updated {} (of {}) :: Ignored elements - Missing location:{}, Missing values: {}, Expired: {}, Not updated: {}", changes.size(), smList.size(), invalidLocationCounter.getValue(), notMeaningfulCounter.getValue(), outdatedCounter.getValue(), notUpdatedCounter.getValue());

        markDataReceived(SiriDataType.STOP_MONITORING, datasetId, smList.size(), changes.size(), outdatedCounter.getValue(), (invalidLocationCounter.getValue() + notMeaningfulCounter.getValue() + notUpdatedCounter.getValue()));
        return addedData;
    }

    /**
     * Registers the stop visit for a later "Départ proche" ArrivalProximityText update, when its expected time at stop
     * is beyond the imminent departure threshold. Otherwise, removes any previous registration.
     */
    private void watchImminentDeparture(SiriObjectStorageKey key, MonitoredStopVisit monitoredStopVisit, long expiration) {
        if (!configuration.isImminentDepartureProximityTextEnabled()) {
            return;
        }
        Optional<ZonedDateTime> expectedTime = StopMonitoringUtils.getExpectedTimeAtStop(monitoredStopVisit);
        if (expectedTime.isEmpty() || StopMonitoringUtils.hasImminentDepartureProximityText(monitoredStopVisit)) {
            imminentDepartureWatch.delete(key);
            return;
        }
        long triggerTime = expectedTime.get().minus(StopMonitoringUtils.IMMINENT_DEPARTURE_THRESHOLD).toInstant().toEpochMilli();
        if (triggerTime <= System.currentTimeMillis()) {
            // already within (or past) the threshold : the text has not been set at reception, so the visit is past
            imminentDepartureWatch.delete(key);
            return;
        }
        imminentDepartureWatch.set(key, triggerTime, expiration, TimeUnit.MILLISECONDS);
    }

    /**
     * Sets "Départ proche" ArrivalProximityText on stored stop visits whose expected time at stop is now less than
     * {@link StopMonitoringUtils#IMMINENT_DEPARTURE_THRESHOLD} away, and for which no update has been received.
     *
     * @return updated stop visits, grouped by datasetId
     */
    public Map<String, List<MonitoredStopVisit>> applyImminentDepartureProximityText(ZonedDateTime now) {
        Map<String, List<MonitoredStopVisit>> updatedByDataset = new HashMap<>();
        Set<Map.Entry<SiriObjectStorageKey, Long>> dueEntries = imminentDepartureWatch.entrySet(Predicates.lessEqual("this", now.toInstant().toEpochMilli()));

        for (Map.Entry<SiriObjectStorageKey, Long> dueEntry : dueEntries) {
            SiriObjectStorageKey key = dueEntry.getKey();
            String datasetId = key.getCodespaceId();
            if (datasetId == null) {
                imminentDepartureWatch.remove(key, dueEntry.getValue());
                continue;
            }
            IMap<SiriObjectStorageKey, MonitoredStopVisit> datasetCache = hazelcastService.getMonitoredStopVisitsForDataset(datasetId);

            // Lock the stop visit : an incoming update (set) on the same key waits until the text is written,
            // so that the job never overwrites newer data with the version it has read.
            boolean locked;
            try {
                locked = datasetCache.tryLock(key, IMMINENT_DEPARTURE_LOCK_WAIT_MILLIS, TimeUnit.MILLISECONDS,
                        IMMINENT_DEPARTURE_LOCK_LEASE_MILLIS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            if (!locked) {
                // key busy (update in progress) : watch entry kept, retried on next run
                logger.debug("Unable to lock stop visit {} to set imminent departure text, will retry", key);
                continue;
            }
            try {
                // conditional removal : keeps a watch entry re-registered by a concurrent update
                imminentDepartureWatch.remove(key, dueEntry.getValue());

                MonitoredStopVisit stopVisit = datasetCache.get(key);
                if (stopVisit == null || StopMonitoringUtils.hasImminentDepartureProximityText(stopVisit)) {
                    continue;
                }
                if (!StopMonitoringUtils.setImminentDepartureProximityText(stopVisit, now)) {
                    continue;
                }
                long expiration = getExpiration(stopVisit);
                if (expiration <= 0) {
                    continue;
                }
                datasetCache.set(key, stopVisit, expiration, TimeUnit.MILLISECONDS);
                updatedByDataset.computeIfAbsent(datasetId, k -> new ArrayList<>()).add(stopVisit);
            } finally {
                datasetCache.unlock(key);
            }
        }
        return updatedByDataset;
    }

    private boolean hasNoDestinationName(MonitoredVehicleJourneyStructure monitoredVehicleJourney) {
        return CollectionUtils.isEmpty(monitoredVehicleJourney.getDestinationNames())
                || monitoredVehicleJourney.getDestinationNames().stream().allMatch(destinationName -> StringUtils.isBlank(destinationName.getValue()));
    }

    private void feedFirstOrLastJourney(String datasetId, MonitoredStopVisit monitoredStopVisit) {

        if (monitoredStopVisit.getMonitoredVehicleJourney() == null) {
            MonitoredVehicleJourneyStructure monVJStructure = new MonitoredVehicleJourneyStructure();
            monVJStructure.setFirstOrLastJourney(FirstOrLastJourneyEnumeration.UNSPECIFIED);
            monitoredStopVisit.setMonitoredVehicleJourney(monVJStructure);
            return;
        }

        if (monitoredStopVisit.getMonitoredVehicleJourney().getFirstOrLastJourney() != null) {
            // keeping the incoming data, if existing
            return;
        }

        MonitoredVehicleJourneyStructure vehicleJourney = monitoredStopVisit.getMonitoredVehicleJourney();

        if (vehicleJourney.getFramedVehicleJourneyRef() == null || vehicleJourney.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef() == null) {
            // no vehicle journey id specified. Can't determine FirstOrLastJourney
            vehicleJourney.setFirstOrLastJourney(FirstOrLastJourneyEnumeration.UNSPECIFIED);
            return;
        }


        String vehicleJourneyRef = vehicleJourney.getFramedVehicleJourneyRef().getDatedVehicleJourneyRef();
        Optional<IdProcessingParameters> idParamsOpt = subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.VEHICLE_JOURNEY);
        if (idParamsOpt.isPresent()) {
            vehicleJourneyRef = idParamsOpt.get().applyTransformationToString(vehicleJourneyRef);
        }

        LocalDate transitDate = getDateFromMonitoredCall(vehicleJourney.getMonitoredCall());
        vehicleJourney.setFirstOrLastJourney(vehicleJourneyService.getServicePosition(transitDate, vehicleJourneyRef));
    }

    private LocalDate getDateFromMonitoredCall(MonitoredCallStructure monitoredCallStructure) {
        ZonedDateTime transitTime;

        if (monitoredCallStructure.getAimedDepartureTime() != null) {
            transitTime = monitoredCallStructure.getAimedDepartureTime();
        } else if (monitoredCallStructure.getExpectedDepartureTime() != null) {
            transitTime = monitoredCallStructure.getExpectedDepartureTime();
        } else if (monitoredCallStructure.getAimedArrivalTime() != null) {
            transitTime = monitoredCallStructure.getAimedArrivalTime();
        } else if (monitoredCallStructure.getExpectedArrivalTime() != null) {
            transitTime = monitoredCallStructure.getExpectedArrivalTime();
        } else {
            transitTime = ZonedDateTime.now();
        }
        return transitTime.toLocalDate();
    }

    private void replaceSpecialCharacters(String datasetId, MonitoredStopVisit monitoredStopVisit) {
        if (monitoredStopVisit.getMonitoredVehicleJourney() == null || monitoredStopVisit.getMonitoredVehicleJourney().getFramedVehicleJourneyRef() == null ||
                StringUtils.isEmpty(monitoredStopVisit.getMonitoredVehicleJourney().getFramedVehicleJourneyRef().getDatedVehicleJourneyRef())) {
            return;
        }
        String vehicleJourneyRef = monitoredStopVisit.getMonitoredVehicleJourney().getFramedVehicleJourneyRef().getDatedVehicleJourneyRef();

        Optional<IdProcessingParameters> idParamsOpt = subscriptionConfig.getIdParametersForDataset(datasetId, ObjectType.VEHICLE_JOURNEY);
        if (idParamsOpt.isPresent()) {
            vehicleJourneyRef = idParamsOpt.get().removeInputPrefixAndSuffix(vehicleJourneyRef);
        }

        monitoredStopVisit.getMonitoredVehicleJourney().getFramedVehicleJourneyRef().setDatedVehicleJourneyRef(CustomStringUtils.removeSpecialCharacters(vehicleJourneyRef));

        if (CollectionUtils.isNotEmpty(replaceColonsInLineDatasets) && replaceColonsInLineDatasets.contains(datasetId) && monitoredStopVisit.getMonitoredVehicleJourney().getLineRef() != null && StringUtils.isNotEmpty(monitoredStopVisit.getMonitoredVehicleJourney().getLineRef().getValue())) {
            LineRef lineRef = new LineRef();
            lineRef.setValue(CustomStringUtils.replaceColonsByDashes(monitoredStopVisit.getMonitoredVehicleJourney().getLineRef().getValue()));
            monitoredStopVisit.getMonitoredVehicleJourney().setLineRef(lineRef);
        }
    }

    /**
     * Determine if incoming data (new data) must be kept or not
     *
     * @return true : incoming data must be kept. It must replace the old data
     * false : incoming data should be ignored
     */
    private boolean shouldKeepIncomingData(MonitoredStopVisit oldData, MonitoredStopVisit newData) {
        if (oldData == null) {
            //No existing data => new data must be kept
            return true;
        }

        if (StopMonitoringUtils.isMonitored(oldData) != StopMonitoringUtils.isMonitored(newData)) {
            //monitored status has changed => new data must be kept
            return true;
        }

        if (newData.getRecordedAtTime() == null || oldData.getRecordedAtTime() == null) {
            // Inconsistent data => new data ignored
            registerEmptyRecordedAtTime(SiriDataType.STOP_MONITORING);
            return false;
        }


        //new data only kept if more recent than old one
        if (newData.getRecordedAtTime().isAfter(oldData.getRecordedAtTime())) {
            return true;
        }
        registerNewRecordedAfterOld(SiriDataType.STOP_MONITORING);
        return false;
    }


    @Override
    public MonitoredStopVisit add(String datasetId, MonitoredStopVisit monitoredStopVisit) {
        return add(datasetId, monitoredStopVisit, null, null);
    }

    MonitoredStopVisit add(String datasetId, MonitoredStopVisit monitoredStopVisit, String vehicleJourney, String line) {
        if (monitoredStopVisit == null || monitoredStopVisit.getMonitoringRef() == null) {
            return null;
        }
        List<MonitoredStopVisit> monitoredStopVisits = new ArrayList<>();
        monitoredStopVisits.add(monitoredStopVisit);
        addAll(datasetId, monitoredStopVisits);

        String monitoringRef = monitoredStopVisit.getMonitoringRef() == null ? null : monitoredStopVisit.getMonitoringRef().getValue();
        return hazelcastService.getMonitoredStopVisitsForDataset(datasetId).get(createKey(datasetId, monitoredStopVisit.getItemIdentifier(), monitoringRef, vehicleJourney, line));
    }


    /**
     * Creates unique key - assumes that any operator has a set of unique StopMonitoringRefs
     *
     * @param datasetId
     * @param monitoredStopVisitIdentifier
     * @return
     */
    private SiriObjectStorageKey createKey(String datasetId, String monitoredStopVisitIdentifier, String monitoringRef, String vehicleJourney, String line) {
        return new SiriObjectStorageKey(datasetId, line, monitoredStopVisitIdentifier, monitoringRef, vehicleJourney, null);
    }

    public void writeStatistics(List<String> datasetIds) {
        Map<String, Integer> results = getNbOfItemsByDataset(datasetIds);
        for (Map.Entry<String, Integer> entry : results.entrySet()) {
            logger.info("Okina-StopMonitoring {} : {} MonitoredRefs", entry.getKey(), entry.getValue());
        }
    }


    public Map<String, Integer> getNbOfItemsByDataset(List<String> datasetIds) {
        Map<String, Integer> results = new HashMap<>();

        for (String datasetId : datasetIds) {

            Predicate<SiriObjectStorageKey, MonitoredStopVisit> predicate = SiriObjectStorageKeyUtil.getStopPredicate(null, null, datasetId, null);
            Set<SiriObjectStorageKey> idSet = hazelcastService.getMonitoredStopVisitsForDataset(datasetId).keySet(predicate);
            results.put(datasetId, idSet.size());
        }
        return results;
    }

    public Set<String> getAllDatasetIds() {
        return hazelcastService.getSharedSMDatasetList();
    }

    public void cancelStopVsits(String datasetId, List<MonitoredStopVisitCancellation> incomingMonitoredStopVisitsCancellations) {
        for (MonitoredStopVisitCancellation incomingMonitoredStopVisitsCancellation : incomingMonitoredStopVisitsCancellations) {
            String lineName = StopMonitoringUtils.getLineRef(incomingMonitoredStopVisitsCancellation).orElse(null);
            String vehicleJourneyName = StopMonitoringUtils.getVehicleJourneyRef(incomingMonitoredStopVisitsCancellation).orElse(null);
            String keyCriteria = incomingMonitoredStopVisitsCancellation.getItemRef() != null ? incomingMonitoredStopVisitsCancellation.getItemRef().getValue() : incomingMonitoredStopVisitsCancellation.getRecordedAtTime().format(DateTimeFormatter.ISO_DATE);
            SiriObjectStorageKey key = createKey(datasetId, keyCriteria, incomingMonitoredStopVisitsCancellation.getMonitoringRef().getValue(), vehicleJourneyName, lineName);
            hazelcastService.getMonitoredStopVisitsForDataset(datasetId).delete(key);
            imminentDepartureWatch.delete(key);
            //logger.debug("SM - key deleted:" + key);
        }
    }


    @Scheduled(fixedRate = 600000)
    public void countSMdata() {

        ISet<String> datasetList = hazelcastService.getSharedSMDatasetList();
        long startTime = System.currentTimeMillis();

        for (String datasetId : datasetList) {
            int monitored = 0;
            int notMonitored = 0;

            for (MonitoredStopVisit currValue : hazelcastService.getMonitoredStopVisitsForDataset(datasetId).values()) {
                if (StopMonitoringUtils.isMonitored(currValue)) {
                    monitored++;
                } else {
                    notMonitored++;
                }
            }
            smRealtimeCount.put(datasetId, monitored);
            smTheoricalCount.put(datasetId, notMonitored);
        }
        long duration = System.currentTimeMillis() - startTime;
        logger.info("Finished counting SM data in: {} ms", duration);
    }

}
