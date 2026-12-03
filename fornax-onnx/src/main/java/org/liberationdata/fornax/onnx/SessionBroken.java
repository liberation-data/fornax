package org.liberationdata.fornax.onnx;

/**
 * A session refuses calls after a failure that may have left the runtime's state unknown: an error
 * from the execution provider or the engine, a runtime exception, a device reset. Close it and open the model again.
 * A failure that only says the call's own input was wrong doesn't break a session.
 */
public final class SessionBroken extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    /** Public so that it is rebuilt as itself in the caller's JVM when it comes from an isolation worker. */
    public SessionBroken(String message) {
        super(message);
    }
}
