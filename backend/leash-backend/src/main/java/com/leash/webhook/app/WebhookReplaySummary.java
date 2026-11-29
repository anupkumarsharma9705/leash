package com.leash.webhook.app;

/** Outcome of one local webhook replay pass. */
public record WebhookReplaySummary(int replayed, int failures) {}
