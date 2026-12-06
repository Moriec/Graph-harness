package dev.graphharness.llm;

import dev.graphharness.llm.LlmSettings.Kind;
import java.util.List;

/** Effort levels published for the fixed built-in model catalog. Unknown routes use the provider default. */
record ModelReasoning(List<String> levels, String defaultLevel) {
    private static final List<String> THREE = List.of("low", "medium", "high");
    private static final List<String> MAX = List.of("low", "medium", "high", "xhigh", "max");
    private static final List<String> ULTRA = List.of("low", "medium", "high", "xhigh", "max", "ultra");
    private static final ModelReasoning UNKNOWN = new ModelReasoning(List.of(), null);

    static ModelReasoning forRoute(Kind kind, String model) {
        String namespace = switch (kind) {
            case CHATGPT_PLUS -> "chatgpt/";
            case OPENAI_API_KEY -> "openai/";
            case ANTHROPIC_API_KEY -> "anthropic/";
            case GEMINI_API_KEY -> "gemini/";
            case ZAI_API_KEY -> "zai/";
        };
        String id = model.startsWith(namespace) ? model.substring(namespace.length()) : model;
        return switch (kind) {
            case CHATGPT_PLUS -> chatGpt(id);
            case OPENAI_API_KEY -> openAi(id);
            case ANTHROPIC_API_KEY -> switch (id) {
                case "claude-sonnet-5", "claude-opus-4-8" -> new ModelReasoning(MAX, "high");
                default -> UNKNOWN;
            };
            case GEMINI_API_KEY -> switch (id) {
                case "gemini-3.8-flash" -> new ModelReasoning(THREE, "medium");
                case "gemini-3.1-pro-preview" -> new ModelReasoning(THREE, "high");
                default -> UNKNOWN;
            };
            // The currently listed GLM models do not advertise a graded reasoning-effort scale.
            case ZAI_API_KEY -> UNKNOWN;
        };
    }

    private static ModelReasoning chatGpt(String model) {
        // Official bundled Codex catalog, supported_reasoning_levels and default_reasoning_level
        // openai/codex@6c0cee502d215e5df2dd9a303cf2e252229c9e12:codex-rs/models-manager/models.json
        return switch (model) {
            case "gpt-6.2-sol", "gpt-6.2-astra", "gpt-6.1-sol", "gpt-6.1-terra", "gpt-6-astra" ->
                new ModelReasoning(ULTRA, "low");
            case "gpt-6-sol" -> new ModelReasoning(ULTRA, "medium");
            case "gpt-6-luna" -> new ModelReasoning(MAX, "medium");
            default -> UNKNOWN;
        };
    }

    private static ModelReasoning openAi(String model) {
        return switch (model) {
            case "gpt-5.4", "gpt-5.4-2026-03-05" ->
                new ModelReasoning(List.of("none", "low", "medium", "high", "xhigh"), "none");
            case "gpt-6-luna" -> new ModelReasoning(List.of("none", "low", "medium", "high", "xhigh", "max"), "medium");
            default -> UNKNOWN;
        };
    }

    String requested(String effort) {
        return effort != null && levels.contains(effort) ? effort : null;
    }
}
