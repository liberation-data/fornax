package org.liberationdata.fornax.api;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** A model that reads text and answers in text ({@link Capability#CHAT}). Thread-safe. */
public interface Chat extends Model {

    /**
     * The model's answer to the conversation so far.
     *
     * @throws IllegalArgumentException for no messages, before anything is sent or loaded; and for a conversation longer
     *         than the model's context, the request's fault in-process as on a server
     * @throws ModelFailedException if the model failed part-way, usually on the GPU: not the request's fault, so not to
     *         be sent again as it is; the same message in-process and from a server. The next call loads the model
     *         again, unless the device was lost ({@link ModelFailedException#deviceLost()})
     */
    Reply chat(List<Message> messages);

    /**
     * {@link #chat}, off the calling thread. Cancelling the future stops the answer. The future fails as {@link #chat}
     * does, with the exception itself ({@link ModelFailedException} for a model that failed) rather than a wrapper.
     */
    CompletableFuture<Reply> chatAsync(List<Message> messages);
}
