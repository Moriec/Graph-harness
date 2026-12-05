package dev.graphharness.kernel;

interface MemoryEmbedder {
    String model();
    float[] embed(String text, boolean query);
}
