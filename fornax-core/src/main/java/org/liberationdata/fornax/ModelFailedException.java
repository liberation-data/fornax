package org.liberationdata.fornax;

/**
 * A model that can't be used any more: a computation in it failed part-way, when its GPU may still have been at work, so
 * nothing else runs in it. Every later call on it throws this too. Close it, which gives its memory back, and load it
 * again to go on; {@link ModelPool} does both. An IllegalStateException, as the engines threw for it before, so that code
 * catching that still does.
 * <p>
 * When the device itself was lost, the message says to restart the application ({@link #deviceLost()}): no model loads
 * on that device again in this process. An isolation worker, which is a process of its own, restarts itself instead: a
 * model in one fails with a message that says the device was lost in its worker, without those words, so that this
 * process goes on loading.
 */
public final class ModelFailedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    /** The words a lost device's message has (native/fornax_failed.h's RESTART, from the backend's own message). */
    static final String RESTART = "restart the application";

    /** A public (String) constructor, so that one thrown in a worker is rebuilt as itself in the caller's JVM (Frames). */
    public ModelFailedException(String message) { super(message); }

    /** Whether the device was lost: no model can load on it until the process is restarted. */
    public boolean deviceLost() { return deviceLost(getMessage()); }

    /** Whether a failure's message says the device was lost. */
    public static boolean deviceLost(String message) { return message != null && message.contains(RESTART); }
}
