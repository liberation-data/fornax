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
     */
    Reply chat(List<Message> messages);

    /** {@link #chat}, off the calling thread. Cancelling the future stops the answer. */
    CompletableFuture<Reply> chatAsync(List<Message> messages);
}
