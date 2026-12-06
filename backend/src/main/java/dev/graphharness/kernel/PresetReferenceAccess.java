package dev.graphharness.kernel;

@FunctionalInterface
public interface PresetReferenceAccess {
    boolean canUse(KernelModels.Project project, PresetModels.Reference reference);

    default boolean hasModel(String connectionId, String model) {
        return false;
    }
}
