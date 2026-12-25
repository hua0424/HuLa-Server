package io.huaaichat.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class GroupPolicyTest {
    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00.000Z");
    private final ObjectMapper json = new ObjectMapper();

    private static void assertProblem(int status, String code, org.junit.jupiter.api.function.Executable action) {
        var error = assertThrows(ChatApi.Problem.class, action);
        assertEquals(status, error.status);
        assertEquals(code, error.getMessage());
    }

    @Test
    void roleHierarchyMatrixCoversOwnerAdminMemberBotAndSelf() {
        // OWNER can manage ADMIN, MEMBER, BOT, never self or another OWNER.
        assertDoesNotThrow(() -> GroupPolicy.requireCanManageTarget("OWNER", "u_owner", "ADMIN", "u_admin"));
        assertDoesNotThrow(() -> GroupPolicy.requireCanManageTarget("OWNER", "u_owner", "MEMBER", "u_member"));
        assertDoesNotThrow(() -> GroupPolicy.requireCanManageTarget("OWNER", "u_owner", "BOT", "bot_1"));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> GroupPolicy.requireCanManageTarget("OWNER", "u_owner", "OWNER", "u_owner"));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> GroupPolicy.requireCanManageTarget("OWNER", "u_owner", "OWNER", "u_owner2"));

        // ADMIN can only manage MEMBER and BOT; cannot manage self, ADMIN, or OWNER.
        assertDoesNotThrow(() -> GroupPolicy.requireCanManageTarget("ADMIN", "u_admin", "MEMBER", "u_member"));
        assertDoesNotThrow(() -> GroupPolicy.requireCanManageTarget("ADMIN", "u_admin", "BOT", "bot_1"));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> GroupPolicy.requireCanManageTarget("ADMIN", "u_admin", "ADMIN", "u_admin"));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> GroupPolicy.requireCanManageTarget("ADMIN", "u_admin", "ADMIN", "u_admin2"));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> GroupPolicy.requireCanManageTarget("ADMIN", "u_admin", "OWNER", "u_owner"));

        // MEMBER and BOT cannot manage anyone.
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> GroupPolicy.requireCanManageTarget("MEMBER", "u_m1", "MEMBER", "u_m2"));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> GroupPolicy.requireCanManageTarget("MEMBER", "u_m1", "BOT", "bot_1"));
        assertProblem(403, "GROUP_PERMISSION_DENIED",
                () -> GroupPolicy.requireCanManageTarget("BOT", "bot_1", "MEMBER", "u_m1"));

        // Edit group & toggle allMuted: OWNER / ADMIN only.
        assertDoesNotThrow(() -> GroupPolicy.requireCanEditGroup("OWNER"));
        assertDoesNotThrow(() -> GroupPolicy.requireCanEditGroup("ADMIN"));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> GroupPolicy.requireCanEditGroup("MEMBER"));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> GroupPolicy.requireCanEditGroup("BOT"));

        assertDoesNotThrow(() -> GroupPolicy.requireCanToggleAllMuted("OWNER"));
        assertDoesNotThrow(() -> GroupPolicy.requireCanToggleAllMuted("ADMIN"));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> GroupPolicy.requireCanToggleAllMuted("MEMBER"));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> GroupPolicy.requireCanToggleAllMuted("BOT"));

        // Owner-only operations: OWNER only.
        assertDoesNotThrow(() -> GroupPolicy.requireOwner("OWNER"));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> GroupPolicy.requireOwner("ADMIN"));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> GroupPolicy.requireOwner("MEMBER"));
        assertProblem(403, "GROUP_PERMISSION_DENIED", () -> GroupPolicy.requireOwner("BOT"));

        // Eligible human target (for setAdmin / transferOwner): non-self HUMAN only; BOT and self rejected with 400.
        assertDoesNotThrow(() -> GroupPolicy.requireEligibleHumanTarget("u_owner", "u_member", "HUMAN"));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> GroupPolicy.requireEligibleHumanTarget("u_owner", "u_owner", "HUMAN"));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> GroupPolicy.requireEligibleHumanTarget("u_owner", "bot_1", "BOT"));
        assertProblem(400, "INVALID_ARGUMENT",
                () -> GroupPolicy.requireEligibleHumanTarget("u_owner", "u_x", null));
    }

    @Test
    void speakMutePriorityExpiryPermanentSentinelAndDirectExemption() {
        Instant future = NOW.plusSeconds(600);
        Instant past = NOW.minusSeconds(1);

        // DIRECT room is never blocked by group mute rules.
        assertDoesNotThrow(() -> GroupPolicy.requireCanSpeak("DIRECT", "MEMBER", true, future, NOW));
        assertDoesNotThrow(() -> GroupPolicy.requireCanSpeak(null, "MEMBER", true, future, NOW));

        // Individual mute takes precedence over allMuted (even for ADMIN / OWNER and double-muted MEMBER).
        assertProblem(403, "MEMBER_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "MEMBER", true, future, NOW));
        assertProblem(403, "MEMBER_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "ADMIN", true, future, NOW));
        assertProblem(403, "MEMBER_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "OWNER", false, future, NOW));

        // Permanent mute sentinel blocks unconditionally.
        assertEquals(Instant.parse("9999-12-31T00:00:00Z"), GroupPolicy.PERMANENT_MUTE_UNTIL);
        assertProblem(403, "MEMBER_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "MEMBER", false, GroupPolicy.PERMANENT_MUTE_UNTIL, NOW));
        assertProblem(403, "MEMBER_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "ADMIN", true, GroupPolicy.PERMANENT_MUTE_UNTIL, NOW));

        // Expired individual mute (<= now) lapses automatically; falls through to allMuted check.
        assertDoesNotThrow(() -> GroupPolicy.requireCanSpeak("GROUP", "MEMBER", false, past, NOW));
        assertDoesNotThrow(() -> GroupPolicy.requireCanSpeak("GROUP", "MEMBER", false, NOW, NOW));
        assertProblem(403, "ROOM_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "MEMBER", true, past, NOW));
        assertProblem(403, "ROOM_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "MEMBER", true, NOW, NOW));

        // Room allMuted blocks non-managers (MEMBER / BOT), allows OWNER / ADMIN.
        assertDoesNotThrow(() -> GroupPolicy.requireCanSpeak("GROUP", "OWNER", true, null, NOW));
        assertDoesNotThrow(() -> GroupPolicy.requireCanSpeak("GROUP", "ADMIN", true, null, NOW));
        assertDoesNotThrow(() -> GroupPolicy.requireCanSpeak("GROUP", "ADMIN", true, past, NOW));
        assertProblem(403, "ROOM_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "MEMBER", true, null, NOW));
        assertProblem(403, "ROOM_MUTED",
                () -> GroupPolicy.requireCanSpeak("GROUP", "BOT", true, null, NOW));
    }

    @Test
    void parseMuteDurationSecondsValidatesRangeNullAndJsonTypes() throws Exception {
        assertNull(GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":null}")));
        assertEquals(1L, GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":1}")));
        assertEquals(600L, GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":600}")));
        assertEquals(31_536_000L, GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":31536000}")));

        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(null));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{}")));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":0}")));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":-10}")));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":31536001}")));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":60.5}")));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":60.0}")));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":\"60\"}")));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":true}")));
        assertProblem(400, "INVALID_ARGUMENT", () -> GroupPolicy.parseMuteDurationSeconds(json.readTree("{\"durationSeconds\":99999999999999999999999}")));
    }
}
