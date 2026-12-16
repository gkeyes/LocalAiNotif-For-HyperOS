package io.github.internetbugs.localainotif;

/** Shared generation surface for MNN, Xiaomi MiMo and explicitly authorized online tasks. */
@FunctionalInterface
interface TextGenerator {
    String generate(String systemPrompt, String userPrompt, int maxTokens);

    default String generateJsonItems(String systemPrompt, String userPrompt, int maxTokens,
            int expectedJsonItems) {
        return generate(systemPrompt, userPrompt, maxTokens);
    }
}
