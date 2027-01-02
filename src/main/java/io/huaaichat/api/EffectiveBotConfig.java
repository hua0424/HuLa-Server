package io.huaaichat.api;

import java.util.Map;

/**
 * Pure 3-tier Bot runtime configuration resolver and monotonic contextGeneration synthesizer (#650).
 *
 * <p>Shared by {@link BotTasks#enqueue}, {@link BotTasks#triggers}, and {@code GET /api/v2/bots/{botId}/runtime}.
 * Enforces cross-framework and cross-model pollution barriers so an override on a lower layer never silently
 * inherits an incompatible {@code modelId} or {@code reasoningEffort} from an upper layer.
 */
record EffectiveBotConfig(
        String frameworkId,
        String modelId,
        String reasoningEffort,
        String customCwd
) {
    record ConfigLayer(
            String customCwd,
            String frameworkId,
            String modelId,
            String reasoningEffort,
            long configGeneration,
            long workspaceGeneration
    ) {
        static final ConfigLayer EMPTY = new ConfigLayer(null, null, null, null, 1L, 1L);

        static ConfigLayer fromRow(Map<String, Object> row) {
            if (row == null || row.isEmpty()) {
                return null;
            }
            return new ConfigLayer(
                    str(row, "custom_cwd"),
                    str(row, "framework_id"),
                    str(row, "model_id"),
                    str(row, "reasoning_effort"),
                    longVal(row.get("config_generation")),
                    longVal(row.get("workspace_generation")));
        }

        static ConfigLayer fromPrefixedRow(Map<String, Object> row, String cwdGenPrefix, String runtimePrefix) {
            if (row == null || row.isEmpty()) {
                return null;
            }
            String cwd = str(row, cwdGenPrefix + "custom_cwd");
            String fw = str(row, runtimePrefix + "framework_id");
            String model = str(row, runtimePrefix + "model_id");
            String effort = str(row, runtimePrefix + "reasoning_effort");
            Object rawCfgGen = row.get(cwdGenPrefix + "config_generation");
            Object rawWsGen = row.get(cwdGenPrefix + "workspace_generation");
            if (cwd == null && fw == null && model == null && effort == null
                    && rawCfgGen == null && rawWsGen == null) {
                return null;
            }
            return new ConfigLayer(cwd, fw, model, effort, longVal(rawCfgGen), longVal(rawWsGen));
        }
    }

    static EffectiveBotConfig resolve(Map<String, Object> botRow,
                                      ConfigLayer groupCfg,
                                      ConfigLayer topicCfg) {
        ConfigLayer botGlobal = botRow == null || botRow.isEmpty()
                ? ConfigLayer.EMPTY
                : new ConfigLayer(
                        null,
                        str(botRow, "framework_id"),
                        str(botRow, "model_id"),
                        str(botRow, "reasoning_effort"),
                        1L,
                        1L);
        return resolve(botGlobal, groupCfg, topicCfg);
    }

    static EffectiveBotConfig resolve(ConfigLayer botGlobal,
                                      ConfigLayer groupCfg,
                                      ConfigLayer topicCfg) {
        ConfigLayer bot = botGlobal != null ? botGlobal : ConfigLayer.EMPTY;
        String topFw = topicCfg != null ? topicCfg.frameworkId() : null;
        String grpFw = groupCfg != null ? groupCfg.frameworkId() : null;
        String botFw = bot.frameworkId();

        String topModel = topicCfg != null ? topicCfg.modelId() : null;
        String grpModel = groupCfg != null ? groupCfg.modelId() : null;
        String botModel = bot.modelId();

        String topEffort = topicCfg != null ? topicCfg.reasoningEffort() : null;
        String grpEffort = groupCfg != null ? groupCfg.reasoningEffort() : null;
        String botEffort = bot.reasoningEffort();

        String effectiveFramework = topFw != null ? topFw : (grpFw != null ? grpFw : botFw);
        String effectiveModel;
        String effectiveEffort;

        if (topFw != null) {
            // Topic overrode framework: block inheriting parent group or global model/effort.
            effectiveModel = topModel;
            effectiveEffort = topEffort;
        } else if (grpFw != null) {
            // Parent group overrode framework: block inheriting global model/effort.
            effectiveModel = topModel != null ? topModel : grpModel;
            effectiveEffort = topModel != null
                    ? topEffort
                    : (topEffort != null ? topEffort : grpEffort);
        } else {
            // Using global framework: if a layer overrides modelId without setting reasoningEffort,
            // block inheriting an older model's reasoningEffort from upper layers.
            if (topModel != null) {
                effectiveModel = topModel;
                effectiveEffort = topEffort;
            } else if (grpModel != null) {
                effectiveModel = grpModel;
                effectiveEffort = topEffort != null ? topEffort : grpEffort;
            } else {
                effectiveModel = botModel;
                effectiveEffort = topEffort != null ? topEffort : (grpEffort != null ? grpEffort : botEffort);
            }
        }

        // customCwd is orthogonal to framework/model/effort (bot global has no customCwd).
        String topCwd = topicCfg != null ? topicCfg.customCwd() : null;
        String grpCwd = groupCfg != null ? groupCfg.customCwd() : null;
        String effectiveCustomCwd = topCwd != null ? topCwd : grpCwd;

        return new EffectiveBotConfig(effectiveFramework, effectiveModel, effectiveEffort, effectiveCustomCwd);
    }

    /**
     * Synthesizes a monotonic, collision-free contextGeneration across bot global, group, and topic layers.
     *
     * <p>Backward compatible with #645: when {@code gCfg <= 1 && gWs <= 1 && tCfg <= 1},
     * emits {@code tWs > 1 ? botGen + ":w" + tWs : botGen}.
     * Otherwise emits {@code "<botGen>:g<gCfg>.<gWs>:t<tCfg>.<tWs>"} for topics (with {@code g1.1} when no group row)
     * and {@code "<botGen>:g<gCfg>.<gWs>"} for group main rooms.
     */
    static String synthesizeContextGeneration(String botGen,
                                              boolean isTopic,
                                              ConfigLayer groupCfg,
                                              ConfigLayer topicCfg) {
        long gCfg = groupCfg != null ? Math.max(1L, groupCfg.configGeneration()) : 1L;
        long gWs = groupCfg != null ? Math.max(1L, groupCfg.workspaceGeneration()) : 1L;
        long tCfg = topicCfg != null ? Math.max(1L, topicCfg.configGeneration()) : 1L;
        long tWs = topicCfg != null ? Math.max(1L, topicCfg.workspaceGeneration()) : 1L;

        if (gCfg <= 1L && gWs <= 1L && tCfg <= 1L) {
            return tWs > 1L ? botGen + ":w" + tWs : botGen;
        }
        if (isTopic) {
            return botGen + ":g" + gCfg + "." + gWs + ":t" + tCfg + "." + tWs;
        }
        return botGen + ":g" + gCfg + "." + gWs;
    }

    private static String str(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value == null ? null : value.toString();
    }

    private static long longVal(Object value) {
        if (value == null) return 1L;
        if (value instanceof Number number) return Math.max(1L, number.longValue());
        return Math.max(1L, Long.parseLong(value.toString()));
    }
}
