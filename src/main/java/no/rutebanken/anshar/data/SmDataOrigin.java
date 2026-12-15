package no.rutebanken.anshar.data;

/**
 * Origin of incoming stop monitoring data. Theoretical data never replaces a stored monitored (real-time) visit.
 */
public enum SmDataOrigin {
    REALTIME, THEORETICAL;

    public static final String HEADER_NAME = "smDataOrigin";

    /**
     * Missing or unknown values are read as REALTIME.
     */
    public static SmDataOrigin fromHeader(Object value) {
        return value != null && THEORETICAL.name().equals(value.toString()) ? THEORETICAL : REALTIME;
    }
}
