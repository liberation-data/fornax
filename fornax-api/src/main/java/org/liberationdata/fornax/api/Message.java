package org.liberationdata.fornax.api;

import java.util.Objects;

/** One turn of a chat: who said it ({@code system}, {@code user} or {@code assistant}) and what. */
public record Message(String role, String content) {

    public Message {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(content, "content");
        if (!role.equals("system") && !role.equals("user") && !role.equals("assistant"))
            throw new IllegalArgumentException("role must be system, user or assistant, not " + role);
    }

    /** Instructions that set how the model answers. */
    public static Message system(String content) { return new Message("system", content); }

    /** What the user said or asked. */
    public static Message user(String content) { return new Message("user", content); }

    /** What the model said before: to carry a conversation on. */
    public static Message assistant(String content) { return new Message("assistant", content); }
}
