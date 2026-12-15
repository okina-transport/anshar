package no.rutebanken.anshar.routes.siri.theoretical;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import lombok.Getter;

/**
 * Result of one TH SM integration run, returned by POST /anshar/th-sm/datasets/{datasetId}/integrations.
 */
@Getter
@JsonPropertyOrder({"dataset", "trigger", "status", "rowsRead", "messagesSent", "error", "message"})
public class IntegrationReport {

    public static final String STATUS_OK = "OK";
    public static final String STATUS_FAILED = "FAILED";

    public enum Error {INVALID_DATASET_ID, NO_FILE, NO_DATA, MISSING_STOP_ID_PROCESSING, BUSY, SM_DISABLED, INTERNAL_ERROR}

    private final String dataset;
    private final ThSmTrigger trigger;
    private String status;
    private int rowsRead;
    private int messagesSent;
    private Error error;
    private String message;
    /**
     * Cron / startup only: STOP idProcessing missing, run retried in 30 s (no JobEvent for this attempt)
     */
    @JsonIgnore
    private boolean retryScheduled;

    public IntegrationReport(String dataset, ThSmTrigger trigger) {
        this.dataset = dataset;
        this.trigger = trigger;
    }

    IntegrationReport ok(int rowsRead, int messagesSent) {
        this.status = STATUS_OK;
        this.rowsRead = rowsRead;
        this.messagesSent = messagesSent;
        return this;
    }

    public IntegrationReport failed(Error error, String message) {
        this.status = STATUS_FAILED;
        this.error = error;
        this.message = message;
        return this;
    }

    IntegrationReport retryScheduled() {
        this.retryScheduled = true;
        return this;
    }

    IntegrationReport rowsRead(int rowsRead) {
        this.rowsRead = rowsRead;
        return this;
    }

    @JsonIgnore
    public int getHttpStatus() {
        if (error == null) {
            return 200;
        }
        return switch (error) {
            case INVALID_DATASET_ID -> 400;
            case NO_FILE, NO_DATA -> 404;
            case MISSING_STOP_ID_PROCESSING -> 422;
            case BUSY -> 409;
            case SM_DISABLED -> 503;
            case INTERNAL_ERROR -> 500;
        };
    }
}
