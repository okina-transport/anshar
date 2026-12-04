package no.rutebanken.anshar.routes.siri.handlers.inbound;

import no.rutebanken.anshar.config.AnsharConfiguration;
import no.rutebanken.anshar.data.MonitoredStopVisits;
import no.rutebanken.anshar.routes.outbound.ServerSubscriptionManager;
import no.rutebanken.anshar.subscription.SiriDataType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import uk.org.siri.siri21.MonitoredStopVisit;

import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;

/**
 * Sets "Départ proche" ArrivalProximityText on stored stop visits whose expected time at stop becomes less than
 * 60 seconds away without any new MonitoredStopVisit being received, and notifies subscribers.
 * <p>
 * Only runs on the leader instance, to avoid duplicate notifications.
 */
@Service
public class ImminentDepartureProximityScheduler {

    private static final Logger logger = LoggerFactory.getLogger(ImminentDepartureProximityScheduler.class);

    private final MonitoredStopVisits monitoredStopVisits;
    private final ServerSubscriptionManager serverSubscriptionManager;
    private final AnsharConfiguration configuration;

    public ImminentDepartureProximityScheduler(MonitoredStopVisits monitoredStopVisits,
                                               ServerSubscriptionManager serverSubscriptionManager,
                                               AnsharConfiguration configuration) {
        this.monitoredStopVisits = monitoredStopVisits;
        this.serverSubscriptionManager = serverSubscriptionManager;
        this.configuration = configuration;
    }

    @Scheduled(fixedDelayString = "${anshar.inbound.sm.imminent.departure.check.rate:PT5S}",
            initialDelayString = "${anshar.inbound.sm.imminent.departure.check.rate:PT5S}")
    public void scheduledUpdate() {
        if (!configuration.isImminentDepartureProximityTextEnabled() || !configuration.isCurrentInstanceLeader()) {
            return;
        }
        try {
            updateAndNotify(ZonedDateTime.now());
        } catch (Exception e) {
            // never propagate : would only be logged by the scheduler, but keep a meaningful message
            logger.error("Error while setting imminent departure ArrivalProximityText", e);
        }
    }

    int updateAndNotify(ZonedDateTime now) {
        Map<String, List<MonitoredStopVisit>> updatedByDataset = monitoredStopVisits.applyImminentDepartureProximityText(now);
        int total = 0;
        for (Map.Entry<String, List<MonitoredStopVisit>> entry : updatedByDataset.entrySet()) {
            serverSubscriptionManager.pushUpdatesAsync(SiriDataType.STOP_MONITORING, entry.getValue(), entry.getKey());
            total += entry.getValue().size();
        }
        if (total > 0) {
            logger.debug("Imminent departure ArrivalProximityText set on {} stop visits ({} datasets)", total, updatedByDataset.size());
        }
        return total;
    }
}
