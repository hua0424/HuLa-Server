package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

final class GroupPolicy {
    static final Instant PERMANENT_MUTE_UNTIL = Instant.parse("9999-12-31T00:00:00Z");
    static final long MAX_MUTE_DURATION_SECONDS = 31_536_000L;

    private GroupPolicy() {}

    static boolean isOwner(String role) {
        return "OWNER".equals(role);
    }

    static boolean isAdmin(String role) {
        return "ADMIN".equals(role);
    }

    static boolean isManager(String role) {
        return isOwner(role) || isAdmin(role);
    }

    static boolean isSpeakMuted(Instant speakMutedUntil, Instant now) {
        return speakMutedUntil != null && speakMutedUntil.isAfter(now);
    }

    static void requireCanSpeak(String roomType, String role, boolean allMuted, Instant speakMutedUntil, Instant now) {
        if (!"GROUP".equals(roomType)) {
            return;
        }
        if (isSpeakMuted(speakMutedUntil, now)) {
            throw ChatApi.problem(403, "MEMBER_MUTED");
        }
        if (allMuted && !isManager(role)) {
            throw ChatApi.problem(403, "ROOM_MUTED");
        }
    }

    static void requireCanEditGroup(String role) {
        if (!isManager(role)) {
            throw ChatApi.problem(403, "GROUP_PERMISSION_DENIED");
        }
    }

    static void requireCanToggleAllMuted(String role) {
        if (!isManager(role)) {
            throw ChatApi.problem(403, "GROUP_PERMISSION_DENIED");
        }
    }

    static boolean canManageTarget(String actorRole, String actorId, String targetRole, String targetId) {
        if (actorId == null || targetId == null || actorId.equals(targetId)) {
            return false;
        }
        if (isOwner(actorRole)) {
            return "ADMIN".equals(targetRole) || "MEMBER".equals(targetRole) || "BOT".equals(targetRole);
        }
        if (isAdmin(actorRole)) {
            return "MEMBER".equals(targetRole) || "BOT".equals(targetRole);
        }
        return false;
    }

    static void requireCanManageTarget(String actorRole, String actorId, String targetRole, String targetId) {
        if (!canManageTarget(actorRole, actorId, targetRole, targetId)) {
            throw ChatApi.problem(403, "GROUP_PERMISSION_DENIED");
        }
    }

    static void requireOwner(String actorRole) {
        if (!isOwner(actorRole)) {
            throw ChatApi.problem(403, "GROUP_PERMISSION_DENIED");
        }
    }

    static void requireEligibleHumanTarget(String actorId, String targetId, String targetAccountType) {
        if (actorId == null || targetId == null || actorId.equals(targetId) || !"HUMAN".equals(targetAccountType)) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
    }

    static Long parseMuteDurationSeconds(JsonNode input) {
        if (input == null || !input.isObject() || !input.has("durationSeconds")) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
        JsonNode node = input.get("durationSeconds");
        if (node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToLong()) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
        long seconds = node.longValue();
        if (seconds < 1L || seconds > MAX_MUTE_DURATION_SECONDS) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
        return seconds;
    }

    static final int MAX_ANNOUNCEMENT_CODE_POINTS = 500;

    static String normalizeAnnouncement(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
        String trimmed = node.textValue().trim();
        if (trimmed.isEmpty() || trimmed.isBlank()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) > MAX_ANNOUNCEMENT_CODE_POINTS) {
            throw ChatApi.problem(400, "INVALID_ARGUMENT");
        }
        return trimmed;
    }
}
