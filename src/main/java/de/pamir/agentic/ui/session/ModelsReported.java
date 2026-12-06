package de.pamir.agentic.ui.session;

import java.util.List;

/** A running session's adapter reported its provider's model list ({@code models_available}); {@link ModelProbeService} keeps it. */
public record ModelsReported(String provider, List<ModelCatalog.ModelInfo> models) {
}
