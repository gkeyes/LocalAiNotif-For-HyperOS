package io.github.internetbugs.localainotif;

/** Shared generation surface for MNN, Xiaomi MiMo and explicitly authorized online tasks. */
@FunctionalInterface
interface TextGenerator {
    /** MiMo and online both take plain text, but only MiMo shares MNN's local templates. */
    enum Target {
        MNN(LivePrompts.Profile.LOCAL), MIMO(LivePrompts.Profile.LOCAL), ONLINE(LivePrompts.Profile.ONLINE);

        private final LivePrompts.Profile profile;
        Target(LivePrompts.Profile profile) { this.profile = profile; }
        static Target local(boolean mimo) { return mimo ? MIMO : MNN; }

        boolean usesBuiltin(LivePrompts.Snapshot prompts, String task) {
            return !prompts.forProfile(profile).custom(task);
        }

        String message(LivePrompts.Snapshot prompts, String task, String... args) {
            String text = prompts.forProfile(profile).render(task, args);
            return this == MNN ? text + "\n" + TaskPromptDefaults.BUILTIN_MNN_SUFFIX : text;
        }
    }

    String generate(String systemPrompt, String userPrompt, int maxTokens);

    default String generateJsonItems(String systemPrompt, String userPrompt, int maxTokens,
            int expectedJsonItems) {
        return generate(systemPrompt, userPrompt, maxTokens);
    }
}
