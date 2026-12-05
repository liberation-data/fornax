package org.liberationdata.fornax.api;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** A model that reads text and answers in text ({@link Capability#CHAT}). Thread-safe. */
public interface Chat extends Model {

    /** The model's answer to the conversation so far. */
    Reply chat(List<Message> messages);

    /** {@link #chat}, off the calling thread. Cancelling the future stops the answer. */
    CompletableFuture<Reply> chatAsync(List<Message> messages);
}
