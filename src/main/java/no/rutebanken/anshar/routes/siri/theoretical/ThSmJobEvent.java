package no.rutebanken.anshar.routes.siri.theoretical;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.apache.commons.lang3.StringUtils;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * JobEvent sent to Nabu (JobEventQueue) at the end of each TH SM integration run. Same JSON shape as Marduk's
 * JobEvent. providerId is left out: Nabu resolves it from the referential.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ThSmJobEvent {

    public static final String SEND_JOB_EVENT_ROUTE = "direct:send.th.sm.job.event";

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    public String correlationId;
    public String domain;
    public String action;
    public String state;
    public Instant eventTime;
    public String referential;
    public String description;
    public String triggerOrigin;
    public String metrics;

    static ThSmJobEvent from(IntegrationReport report) throws JsonProcessingException {
        ThSmJobEvent event = new ThSmJobEvent();
        event.correlationId = UUID.randomUUID().toString();
        event.domain = "TIMETABLE";
        event.action = "TH_SM_INTEGRATION";
        event.state = report.getStatus();
        event.eventTime = Instant.now();
        event.referential = report.getDataset();
        event.triggerOrigin = report.getTrigger().name();
        if (report.getError() != null) {
            // Nabu event.description column is varchar(255)
            event.description = StringUtils.abbreviate(report.getError() + ": " + report.getMessage(), 255);
        }
        Map<String, Integer> metrics = new LinkedHashMap<>();
        metrics.put("rowsRead", report.getRowsRead());
        metrics.put("messagesSent", report.getMessagesSent());
        event.metrics = OBJECT_MAPPER.writeValueAsString(metrics);
        return event;
    }

    String toJson() throws JsonProcessingException {
        return OBJECT_MAPPER.writeValueAsString(this);
    }
}
