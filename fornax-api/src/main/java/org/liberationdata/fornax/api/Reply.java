package org.liberationdata.fornax.api;

/**
 * A chat's answer: its text, why it ended ({@code stop}, {@code length}, ...) and the tokens the prompt and the answer
 * took.
 */
public record Reply(String text, String finishReason, int promptTokens, int completionTokens) {}
