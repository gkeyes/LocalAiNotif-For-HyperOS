package io.github.internetbugs.localainotif;

/** Minimal generation surface shared by the bundled MNN engine and Xiaomi MiMo broker backend. */
@FunctionalInterface
interface TextGenerator {
    String generate(String systemPrompt, String userPrompt, int maxTokens);

    default String generateJsonItems(String systemPrompt, String userPrompt, int maxTokens,
            int expectedJsonItems) {
        return generate(systemPrompt, userPrompt, maxTokens);
    }
}
