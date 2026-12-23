package com.useshoal;

/** An error from the Shoal API, or from talking to it. Subclasses tell the kinds apart. */
public class ShoalException extends RuntimeException {
    private final int status;
    private final String code;
    private final Object body;

    public ShoalException(String message, int status, String code, Object body) {
        super(message);
        this.status = status;
        this.code = code;
        this.body = body;
    }

    public ShoalException(String message) {
        this(message, 0, null, null);
    }

    /** HTTP status; 0 when Shoal couldn't be reached. */
    public int status() { return status; }
    /** For example "invalid_request", "not_found", "refused". */
    public String code() { return code; }
    /** The parsed error body, if any. */
    public Object body() { return body; }

    /** The API key is missing, wrong or revoked (401). */
    public static class Authentication extends ShoalException {
        public Authentication(String m, int s, String c, Object b) { super(m, s, c, b); }
    }
    /** Something in the request isn't valid (400). */
    public static class InvalidRequest extends ShoalException {
        public InvalidRequest(String m, int s, String c, Object b) { super(m, s, c, b); }
    }
    /** No such computer, blueprint, secret or run (404). */
    public static class NotFound extends ShoalException {
        public NotFound(String m, int s, String c, Object b) { super(m, s, c, b); }
    }
    /** Not possible in the computer's current state (409). */
    public static class Conflict extends ShoalException {
        public Conflict(String m, int s, String c, Object b) { super(m, s, c, b); }
    }
    /** Refused, for example a run while the agent is off (422). */
    public static class Refused extends ShoalException {
        public Refused(String m, int s, String c, Object b) { super(m, s, c, b); }
    }
    /** Not available right now; safe to try again later (503). */
    public static class NotAvailable extends ShoalException {
        public NotAvailable(String m, int s, String c, Object b) { super(m, s, c, b); }
    }
    /** Shoal couldn't be reached. */
    public static class Connection extends ShoalException {
        public Connection(String m) { super(m); }
    }
    /** A callback's signature didn't match, or it was too old. */
    public static class Signature extends ShoalException {
        public Signature(String m) { super(m); }
    }
    /** {@link Run#waitFor}: the run failed or was cancelled. */
    public static class RunFailed extends ShoalException {
        private final Run run;
        public RunFailed(Run run) {
            super("Run " + run.id() + " " + run.state() + ": " + (run.error() == null ? "no reason given" : run.error()), 0, run.state(), null);
            this.run = run;
        }
        public Run run() { return run; }
    }
    /** {@link Run#waitFor}: the run didn't finish within the time given. */
    public static class RunTimeout extends ShoalException {
        private final Run run;
        public RunTimeout(Run run) {
            super("Run " + run.id() + " is still " + run.state(), 0, "timeout", null);
            this.run = run;
        }
        public Run run() { return run; }
    }

    @SuppressWarnings("unchecked")
    static ShoalException of(int status, Object body) {
        String code = null, message = null;
        if (body instanceof java.util.Map<?, ?> m && m.get("error") instanceof java.util.Map<?, ?> e) {
            code = (String) e.get("code");
            message = (String) e.get("message");
        }
        if (message == null) message = "Shoal answered " + status;
        return switch (status) {
            case 400 -> new InvalidRequest(message, status, code, body);
            case 401 -> new Authentication(message, status, code, body);
            case 404 -> new NotFound(message, status, code, body);
            case 409 -> new Conflict(message, status, code, body);
            case 422 -> new Refused(message, status, code, body);
            case 503 -> new NotAvailable(message, status, code, body);
            default -> new ShoalException(message, status, code, body);
        };
    }
}
