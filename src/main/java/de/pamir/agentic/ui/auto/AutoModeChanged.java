package de.pamir.agentic.ui.auto;

/** The auto mode setting changed (saved from Settings or the kill switch). */
public record AutoModeChanged(String from, String to) {
}
