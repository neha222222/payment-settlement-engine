package pay;

/** An error the caller can act on. The status is the HTTP status. */
public final class Problem extends RuntimeException {
    private static final long serialVersionUID = 1L;
    public final int status;
    public Problem(int status, String message) { super(message); this.status = status; }
}
