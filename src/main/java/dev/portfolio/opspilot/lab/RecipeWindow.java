package dev.portfolio.opspilot.lab;

import java.time.Instant;

public record RecipeWindow(String windowId, Instant startedAt, RecipeParameters parameters) {}
