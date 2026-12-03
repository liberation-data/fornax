package org.liberationdata.fornax.onnx;

/** The runtime reported an error: its own code and message. */
public final class RuntimeFailure extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int code;

    RuntimeFailure(int code, String message) {
        super(message);
        this.code = code;
    }

    /** The runtime's error code (for ONNX Runtime, its {@code OrtErrorCode}). */
    public int code() {
        return code;
    }
}
