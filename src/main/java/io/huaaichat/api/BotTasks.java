package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.huaaichat.AichatRole;
import io.huaaichat.ConditionalOnRole;
import io.huaaichat.ws.HostIdentity;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

import static io.huaaichat.api.ChatApi.*;

@RestController
@ConditionalOnRole(AichatRole.CORE)
class BotTasks {
    private static final Logger LOG = LoggerFactory.getLogger(BotTasks.class);
    private static final Set<String> RESULTS = Set.of("COMPLETED", "FAILED", "NO_REPLY", "CANCELLED");
    private static final Set<String> RUNNING = Set.of("QUEUED", "RUNNING", "UNKNOWN_AFTER_RESTART");
    private static final Set<String> CANCELLABLE = Set.of(
            "PENDING_HANDOVER", "QUEUED", "RUNNING", "UNKNOWN_AFTER_RESTART");
    static final Set<String> PROGRESS_PHASES = Set.of(
            "waiting_model", "thinking", "responding", "compacting",
            "run_command", "read_file", "edit_file", "search",
            "web", "fetch", "subagent", "mcp", "wait", "other");
    static final int PROGRESS_MAX_UTF8_BYTES = 16_384;
    private static final String PROGRESS_ELLIPSIS = "...";
    static final RedisScript<Long> RENEW_RUN_HB = RedisScript.of("""
            redis.call('HSET', KEYS[1], 'progressSeq', ARGV[3])
            redis.call('HSET', KEYS[1], 'state', ARGV[1], 'lastHeartbeatAt', ARGV[2])
            return redis.call('EXPIRE', KEYS[1], 86400)
            """, Long.class);
    private final BotPolicy policy;
    private final JdbcTemplate db;
    private final RealtimeRouter routes;
    private final HumanSession humans;
    private final Hosts hosts;
    private final Outbox outbox;
    private final StringRedisTemplate redis;
    private final MessageWindow window;
    private final RoomMembersCache roomMembers;
    private final RoomSequence roomSequence;
    private final MessageSender sender;
    private final boolean progressEnabled;

    BotTasks(JdbcTemplate db, RealtimeRouter routes, HumanSession humans, Hosts hosts,
                Outbox outbox, StringRedisTemplate redis, MessageWindow window, BotPolicy policy) {
        this(db, routes, humans, hosts, outbox, redis, window, policy,
                new RoomMembersCache(db, redis, new ObjectMapper()), null, null, true);
    }

    BotTasks(JdbcTemplate db, RealtimeRouter routes, HumanSession humans, Hosts hosts,
                Outbox outbox, StringRedisTemplate redis, MessageWindow window, BotPolicy policy,
                RoomMembersCache roomMembers) {
        this(db, routes, humans, hosts, outbox, redis, window, policy, roomMembers, null, null, true);
    }

    BotTasks(JdbcTemplate db, RealtimeRouter routes, HumanSession humans, Hosts hosts,
                Outbox outbox, StringRedisTemplate redis, MessageWindow window, BotPolicy policy,
                RoomMembersCache roomMembers, RoomSequence roomSequence) {
        this(db, routes, humans, hosts, outbox, redis, window, policy, roomMembers, roomSequence, null, true);
    }

    BotTasks(JdbcTemplate db, RealtimeRouter routes, HumanSession humans, Hosts hosts,
                Outbox outbox, StringRedisTemplate redis, MessageWindow window, BotPolicy policy,
                RoomMembersCache roomMembers, RoomSequence roomSequence, boolean progressEnabled) {
        this(db, routes, humans, hosts, outbox, redis, window, policy, roomMembers, roomSequence, null, progressEnabled);
    }

    @Autowired
    BotTasks(JdbcTemplate db, RealtimeRouter routes, HumanSession humans, Hosts hosts,
                Outbox outbox, StringRedisTemplate redis, MessageWindow window, BotPolicy policy,
                RoomMembersCache roomMembers, RoomSequence roomSequence, MessageSender sender,
                @Value("${aichat.bot.progress.enabled:true}") boolean progressEnabled) {
        this.policy = policy;
        this.window = window;
        this.db = db;
        this.routes = routes;
        this.humans = humans;
        this.hosts = hosts;
        this.outbox = outbox;
        this.redis = redis;
        this.roomMembers = roomMembers;
        this.roomSequence = roomSequence;
        this.sender = sender != null ? sender : new MessageSender(db, null, window, roomSequence);
        this.progressEnabled = progressEnabled;
    }

    private Map<String,Object> bot(String id, boolean lock) {
        return db.queryForList("SELECT * FROM bot WHERE bot_id=?" + (lock ? " FOR UPDATE" : ""), id)
                .stream().findFirst().orElseGet(Map::of);
    }

    private boolean lockTargetForConnection(Map<String, Object> task, HostIdentity host, String target) {
        if (host == null || target == null
                || !host.hostId().equals(task.get("host_id"))
                || !target.equals(task.get("target_bot_id"))) {
            return false;
        }
        var row = hosts.routeForShare(host.hostId());
        return Hosts.isActiveConnection(row, host.connectionEpoch())
                && host.hostId().equals(bot(target, true).get("host_id"));
    }

    private boolean lockTargetForSession(Map<String, Object> task, String hostId, String target) {
        if (hostId == null || target == null
                || !hostId.equals(task.get("host_id"))
                || !target.equals(task.get("target_bot_id"))) {
            return false;
        }
        var row = hosts.routeForShare(hostId);
        return Hosts.enabled(row) && hostId.equals(bot(target, true).get("host_id"));
    }

    record ChainContext(String chainId, String rootTriggerUserId, String sourceRunId, int hopCount) {}

    record EnqueuedBotTask(String botId, String state, String failureCode) {
        Map<String, Object> toView() {
            var view = fields("botId", botId, "state", state);
            if (failureCode != null) {
                view.put("failureCode", failureCode);
            }
            return view;
        }
    }

    void ensureNoInFlightLegacy(String room, String sender, BigInteger senderEpoch, List<String> mentions) {
        for (String actor : mentions.stream().sorted().toList()) {
            var instance = bot(actor, false);
            if (!Hosts.enabled(instance)) continue;
            // A keyless legacy task cannot identify a retry. Wait only while it is in flight.
            if (!db.queryForList("""
                    SELECT delivery_id FROM bot_task WHERE trigger_user_id=? AND trigger_client_message_id IS NULL
                      AND source_run_id IS NULL
                      AND room_id=? AND trigger_member_epoch=? AND target_bot_id=?
                      AND state IN ('PENDING_HANDOVER','QUEUED','RUNNING','UNKNOWN_AFTER_RESTART') LIMIT 1
                    """, sender, room, senderEpoch, actor).isEmpty()) throw problem(503, "SEND_IN_PROGRESS");
        }
    }

    ChainContext prepareBotChainTrigger(String hostId, String senderBotId, String sourceRunId,
                                        List<String> targetBotIds, SystemConfigStore.BotChainLimits limits) {
        var sourceTask = find("run_id", sourceRunId, true);
        if (sourceTask.isEmpty()
                || !hostId.equals(sourceTask.get("host_id"))
                || !senderBotId.equals(sourceTask.get("target_bot_id"))
                || !"RUNNING".equals(sourceTask.get("state"))) {
            throw problem(404, "RUN_NOT_FOUND");
        }
        String chainId = str(sourceTask, "chain_id");
        if (chainId == null) {
            chainId = str(sourceTask, "delivery_id");
        }
        String rootTriggerUserId = str(sourceTask, "root_trigger_user_id");
        if (rootTriggerUserId == null) {
            rootTriggerUserId = str(sourceTask, "trigger_user_id");
        }
        Object hopObj = sourceTask.get("hop_count");
        int sourceHop = hopObj instanceof Number n ? n.intValue() : 0;
        int nextHop = sourceHop + 1;

        List<String> sortedTargets = targetBotIds.stream().distinct().sorted().toList();
        if (!sortedTargets.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(sortedTargets.size(), "?"));
            var dupArgs = new ArrayList<Object>(sortedTargets.size() + 1);
            dupArgs.add(sourceRunId);
            dupArgs.addAll(sortedTargets);
            if (!db.queryForList(
                    "SELECT target_bot_id FROM bot_task WHERE source_run_id=? AND target_bot_id IN ("
                            + placeholders + ") LIMIT 1",
                    dupArgs.toArray()).isEmpty()) {
                throw problem(403, "BOT_DUPLICATE_MENTION_IN_TURN");
            }
        }

        var windowRows = db.queryForList("""
                SELECT COUNT(*) AS recent_bot_tasks, MIN(hop_count) AS min_recent_hop
                FROM bot_task
                WHERE chain_id = ?
                  AND created_at >= DATE_SUB(UTC_TIMESTAMP(3), INTERVAL ? SECOND)
                  AND source_run_id IS NOT NULL
                """, chainId, limits.windowSeconds());
        long recentBotTasks = 0L;
        Integer minRecentHop = null;
        if (!windowRows.isEmpty()) {
            var row = windowRows.getFirst();
            Object countObj = row.get("recent_bot_tasks");
            if (countObj instanceof Number n) {
                recentBotTasks = n.longValue();
            }
            Object minHopObj = row.get("min_recent_hop");
            if (minHopObj instanceof Number n) {
                minRecentHop = n.intValue();
            }
        }
        int windowHop = (recentBotTasks == 0L || minRecentHop == null) ? 1 : (nextHop - minRecentHop) + 1;
        if (windowHop > limits.maxHops()) {
            throw problem(403, "BOT_CHAIN_LIMIT_EXCEEDED",
                    "Bot-to-Bot chain max hops exceeded (" + windowHop + " > " + limits.maxHops()
                            + " within " + limits.windowSeconds() + "s)");
        }
        if (recentBotTasks + sortedTargets.size() > limits.maxTasks()) {
            throw problem(403, "BOT_CHAIN_LIMIT_EXCEEDED",
                    "Bot-to-Bot chain max tasks exceeded (" + (recentBotTasks + sortedTargets.size())
                            + " > " + limits.maxTasks() + " within " + limits.windowSeconds() + "s)");
        }
        return new ChainContext(chainId, rootTriggerUserId, sourceRunId, nextHop);
    }

    List<EnqueuedBotTask> enqueue(String room, String sender, BigInteger senderEpoch, String message, BigInteger seq,
                                  List<String> mentions, String clientId, String digest, Timestamp committed) {
        return enqueue(room, sender, senderEpoch, message, seq, mentions, clientId, digest, committed, null);
    }

    List<EnqueuedBotTask> enqueue(String room, String sender, BigInteger senderEpoch, String message, BigInteger seq,
                                  List<String> mentions, String clientId, String digest, Timestamp committed,
                                  ChainContext chain) {
        String sourceRunId = chain == null ? null : chain.sourceRunId();
        if (clientId == null && sourceRunId == null) {
            ensureNoInFlightLegacy(room, sender, senderEpoch, mentions);
        }
        var enqueued = new ArrayList<EnqueuedBotTask>();
        var roomMeta = RoomBotConfigs.loadRoomMeta(db, room);
        for (String actor : mentions.stream().sorted().toList()) {
            var instance = bot(actor, false);
            if (!Hosts.enabled(instance)) continue;
            var effective = RoomBotConfigs.resolveEffective(db, roomMeta, actor, instance);
            boolean missing = effective.frameworkId() == null;
            String host = str(instance, "host_id");
            String epoch = null;
            String delivery = id("del_");
            String state = missing ? "FAILED" : "OFFLINE";
            String failureCode = missing ? "FRAMEWORK_NOT_CONFIGURED" : null;
            String failureSummary = missing ? "该 Bot 尚未配置 Agent 框架，请先在管理面板选择框架" : null;
            if (!missing) {
                var parent = hosts.route(host, false);
                epoch = str(parent, "active_connection_epoch");
                try {
                    var route = Hosts.enabled(parent) ? routes.hostRoute(host) : null;
                    if (route != null) state = epoch != null && epoch.equals(route.path("connectionEpoch").textValue())
                            ? "PENDING_HANDOVER" : "ROUTE_UNCERTAIN";
                } catch (DataAccessException unavailable) {
                    state = "ROUTE_UNCERTAIN";
                }
            }
            Object targetEpoch = db.queryForObject("SELECT member_epoch FROM room_member WHERE room_id=? AND user_id=?",
                    BigInteger.class, room, actor);
            String chainId = chain != null ? chain.chainId() : delivery;
            String rootTriggerUserId = chain != null ? chain.rootTriggerUserId() : sender;
            int hopCount = chain != null ? chain.hopCount() : 0;
            try {
                db.update("""
                        INSERT INTO bot_task(delivery_id,host_id,room_id,message_id,message_seq,trigger_user_id,
                          chain_id,root_trigger_user_id,source_run_id,hop_count,trigger_member_epoch,
                          target_bot_id,target_member_epoch,expected_connection_epoch,handover_deadline,state,created_at,updated_at,
                          trigger_client_message_id,trigger_request_digest,trigger_committed_at,failure_code,failure_summary,finished_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,
                          ?,?,?,IF(?='PENDING_HANDOVER',UTC_TIMESTAMP(3)+INTERVAL 60 SECOND,NULL),
                          ?,UTC_TIMESTAMP(3),UTC_TIMESTAMP(3),?,?,?,?,?,IF(?,UTC_TIMESTAMP(3),NULL))
                        """, delivery, host, room, message, seq, sender,
                        chainId, rootTriggerUserId, sourceRunId, hopCount, senderEpoch,
                        actor, targetEpoch, state.equals("PENDING_HANDOVER") ? epoch : null, state, state,
                        clientId, digest, committed, failureCode, failureSummary, missing);
            } catch (DuplicateKeyException duplicate) {
                if (sourceRunId != null) {
                    throw problem(403, "BOT_DUPLICATE_MENTION_IN_TURN");
                }
                throw duplicate;
            }
            if (missing) changed(findDelivery(delivery), null);
            enqueued.add(new EnqueuedBotTask(actor, state, failureCode));
        }
        return List.copyOf(enqueued);
    }

    List<Map<String, Object>> deliveries(String message, String actor) {
        var allowedTasks = db.queryForList("SELECT * FROM bot_task WHERE message_id=? AND trigger_user_id=?", message, actor)
                .stream().filter(this::allowed).toList();
        if (allowedTasks.isEmpty()) return List.of();
        Map<String, String> heartbeats = batchHeartbeats(allowedTasks);
        return allowedTasks.stream().map(t -> {
            String runId = str(t, "run_id");
            return view(t, runId == null ? null : heartbeats.get(runId));
        }).toList();
    }

    void triggers(String eventId, JsonNode message, Map<String, List<Map<String, Object>>> batches) {
        for (var task : db.queryForList("""
                SELECT t.*, r.room_type, r.parent_room_id, pr.room_type AS parent_room_type,
                       rc.custom_cwd, rc.framework_id AS room_framework_id, rc.model_id AS room_model_id,
                       rc.reasoning_effort AS room_reasoning_effort, rc.config_generation, rc.workspace_generation,
                       pc.custom_cwd AS parent_custom_cwd, pc.framework_id AS parent_framework_id,
                       pc.model_id AS parent_model_id, pc.reasoning_effort AS parent_reasoning_effort,
                       pc.config_generation AS parent_config_generation, pc.workspace_generation AS parent_workspace_generation
                FROM bot_task t
                JOIN room r ON r.id=t.room_id AND r.dissolved_at IS NULL
                LEFT JOIN room pr ON r.room_type='TOPIC' AND pr.id=r.parent_room_id
                LEFT JOIN room_bot_config rc ON r.room_type IN ('GROUP','TOPIC')
                  AND rc.room_id=r.id AND rc.bot_id=t.target_bot_id
                LEFT JOIN room_bot_config pc ON r.room_type='TOPIC' AND pr.room_type='GROUP'
                  AND pc.room_id=pr.id AND pc.bot_id=t.target_bot_id
                WHERE t.message_id=? AND t.state='PENDING_HANDOVER'
                  AND handover_deadline>=UTC_TIMESTAMP(3)
                  AND (r.room_type<>'TOPIC' OR (pr.id IS NOT NULL AND pr.dissolved_at IS NULL))
                """, message.path("messageId").asText())) {
            if (!admitted(task)) continue;
            String actor = str(task, "target_bot_id");
            var instance = bot(actor, false);
            String expected = str(task, "expected_connection_epoch");
            String host = str(task, "host_id");
            var parent = hosts.route(host, false);
            if (!Hosts.enabled(instance) || !Hosts.enabled(parent) || !host.equals(instance.get("host_id"))
                    || expected == null || !expected.equals(parent.get("active_connection_epoch"))
                    || !canExecute(task)) continue;
            var view = message.deepCopy();
            if (view instanceof com.fasterxml.jackson.databind.node.ObjectNode node) {
                node.remove("clientMessageId");
                JsonNode sanitized = MessageBody.sanitizeForOutput(node.path("kind").asText(), node.path("body"), null);
                if (sanitized != node.path("body")) {
                    node.set("body", sanitized);
                }
            }
            String roomType = str(task, "room_type");
            boolean isTopic = "TOPIC".equals(roomType);
            String parentRoomType = isTopic ? str(task, "parent_room_type") : null;
            String effectiveRoomType = isTopic ? parentRoomType : roomType;
            boolean group = "GROUP".equals(effectiveRoomType);
            String topicId = isTopic ? str(task, "room_id") : null;
            String groupId = isTopic ? str(task, "parent_room_id") : str(task, "room_id");
            Map<String, Object> scope;
            if (group) {
                scope = fields("kind", "group", "groupId", groupId, "topicId", topicId);
            } else {
                scope = fields("kind", "direct", "peerAccountId", task.get("trigger_user_id"));
                if (topicId != null) {
                    scope.put("topicId", topicId);
                }
            }
            EffectiveBotConfig.ConfigLayer groupCfg;
            EffectiveBotConfig.ConfigLayer topicCfg;
            if (isTopic) {
                topicCfg = EffectiveBotConfig.ConfigLayer.fromPrefixedRow(task, "", "room_");
                groupCfg = "GROUP".equals(parentRoomType)
                        ? EffectiveBotConfig.ConfigLayer.fromPrefixedRow(task, "parent_", "parent_")
                        : null;
            } else if ("GROUP".equals(roomType)) {
                groupCfg = EffectiveBotConfig.ConfigLayer.fromPrefixedRow(task, "", "room_");
                topicCfg = null;
            } else {
                groupCfg = null;
                topicCfg = null;
            }
            EffectiveBotConfig effective = EffectiveBotConfig.resolve(instance, groupCfg, topicCfg);
            String botGen = instance.get("context_generation").toString();
            String contextGeneration = EffectiveBotConfig.synthesizeContextGeneration(
                    botGen, isTopic, groupCfg, topicCfg);

            var payload = fields("deliveryId", task.get("delivery_id"), "roomId", task.get("room_id"),
                    "botId", actor, "connectionEpoch", expected, "scope", scope,
                    "ownerAccountId", instance.get("owner_id"), "frameworkId", effective.frameworkId(),
                    "modelId", effective.modelId(), "reasoningEffort", effective.reasoningEffort(),
                    "persona", instance.get("persona"), "contextGeneration", contextGeneration,
                    "targetMemberEpoch", task.get("target_member_epoch").toString(),
                    "handoverDeadline", RoomAccessPolicy.time(task.get("handover_deadline")),
                    "triggerUserId", task.get("trigger_user_id"), "message", view);
            if (effective.customCwd() != null) {
                payload.put("customCwd", effective.customCwd());
            }
            routes.deliverHost(eventId, host, expected, "bot.trigger", payload, batches);
        }
    }

    public Map<String, Object> receipt(HostIdentity host, JsonNode data) {
        String delivery = identifier(data, "deliveryId");
        String target = identifier(data, "botId");
        if (host == null || !routes.isCurrentHost(host.hostId(), host.connectionEpoch())) {
            return receipt(delivery, target, null);
        }
        var base = findDelivery(delivery);
        if (base.isEmpty()
                || !host.hostId().equals(base.get("host_id"))
                || !target.equals(base.get("target_bot_id"))) {
            return receipt(delivery, target, null);
        }
        return executeReadCommittedTx(() -> {
            if (!lockTargetForConnection(base, host, target)) {
                return receipt(delivery, target, null);
            }
            var task = find("delivery_id", delivery, true);
            if (!admitted(task)) return receipt(delivery, target, null);
            if (!canExecute(task)) {
                reject(task);
                return receipt(delivery, target, null);
            }
            if ("REJECTED_PERMISSION".equals(task.get("state"))) return receipt(delivery, target, null);
            String prior = str(task, "run_id");
            if (prior != null) return receipt(delivery, target, prior);
            if (!host.connectionEpoch().equals(task.get("expected_connection_epoch"))) return receipt(delivery, target, null);
            String run = id("run_");
            int accepted = db.update("""
                    UPDATE bot_task SET run_id=?,state='QUEUED',state_version=state_version+1,
                      accepted_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                    WHERE delivery_id=? AND state='PENDING_HANDOVER' AND handover_deadline>=UTC_TIMESTAMP(3)
                    """, run, delivery);
            if (accepted == 0) return fields("deliveryId", delivery, "botId", target, "status", "EXPIRED");
            changed(find("delivery_id", delivery, false), "BUSY");
            return receipt(delivery, target, run);
        });
    }

    private static Map<String, Object> receipt(String delivery, String target, String run) {
        return run == null ? fields("deliveryId", delivery, "botId", target, "status", "NOT_FOUND")
                : fields("deliveryId", delivery, "botId", target, "status", "RECEIVED", "runId", run);
    }

    boolean allowed(Map<String, Object> task) {
        return allowed(task, false);
    }

    // A group task is accepted in the message transaction. Leaving later ends the
    // sender's access, but the host may still execute that accepted task.
    private boolean canExecute(Map<String, Object> task) {
        return allowed(task, true);
    }

    // After first ACK, execution and access continue under the original permission checks.
    private boolean admitted(Map<String, Object> task) {
        if (task.get("run_id") != null || policy.mode() == BotMode.ALL) return true;
        if (policy.mode() == BotMode.OFF) return false;
        // The task ledger predates kind. Attachment bindings survive message-window eviction.
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM room r
                    LEFT JOIN room pr ON r.room_type='TOPIC' AND pr.id=r.parent_room_id AND pr.dissolved_at IS NULL
                    WHERE r.id=? AND r.dissolved_at IS NULL
                      AND (r.room_type='DIRECT' OR (r.room_type='TOPIC' AND pr.room_type='DIRECT'))
                      AND NOT EXISTS(SELECT 1 FROM attachment a
                          WHERE a.room_id=r.id AND a.message_id=? AND a.message_seq=?))
                """, Boolean.class, task.get("room_id"), task.get("message_id"), task.get("message_seq")));
    }

    boolean canReadInput(Map<String, Object> task) {
        if (!admitted(task)) return false;
        String state = str(task, "state");
        boolean pending = "PENDING_HANDOVER".equals(state) && Boolean.TRUE.equals(db.queryForObject(
                "SELECT handover_deadline>=UTC_TIMESTAMP(3) FROM bot_task WHERE delivery_id=?",
                Boolean.class, task.get("delivery_id")));
        return pending || RUNNING.contains(state) ? canExecute(task) : allowed(task);
    }

    private boolean allowed(Map<String, Object> task, boolean executing) {
        if (task.isEmpty()) return false;
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM room_member p JOIN room r ON r.id=p.room_id
                  LEFT JOIN room pr ON r.room_type='TOPIC' AND pr.id=r.parent_room_id
                  JOIN account ha ON ha.id=? AND ha.status='ACTIVE'
                  JOIN account pa ON pa.id=p.user_id AND pa.status='ACTIVE'
                  JOIN bot i ON i.bot_id=p.user_id AND i.host_id=? AND i.enabled=1 AND i.deleted_at IS NULL
                  WHERE p.room_id=? AND r.dissolved_at IS NULL
                    AND (r.room_type<>'TOPIC' OR (pr.id IS NOT NULL AND pr.dissolved_at IS NULL))
                    AND (r.room_type<>'TOPIC' OR pr.room_type<>'GROUP' OR EXISTS (
                        SELECT 1 FROM room_member pm WHERE pm.room_id=pr.id AND pm.user_id=p.user_id AND pm.active=1))
                    AND ((? AND (r.room_type='GROUP' OR (r.room_type='TOPIC' AND pr.room_type='GROUP'))) OR EXISTS (
                        SELECT 1 FROM room_member h WHERE h.room_id=p.room_id AND h.user_id=ha.id
                          AND h.member_epoch=? AND h.active=1))
                    AND p.user_id=? AND p.member_epoch=? AND p.active=1
                    AND ((r.room_type='GROUP' OR (r.room_type='TOPIC' AND pr.room_type='GROUP')) OR NOT EXISTS(SELECT 1 FROM user_block b WHERE
                        (b.blocker_id=ha.id AND b.blocked_id=p.user_id) OR
                        (b.blocker_id=p.user_id AND b.blocked_id=ha.id))))
                """, Boolean.class, task.get("trigger_user_id"), task.get("host_id"), task.get("room_id"), executing,
                task.get("trigger_member_epoch"), task.get("target_bot_id"), task.get("target_member_epoch")));
    }

    public void heartbeat(HostIdentity host, JsonNode input) {
        if (host == null) return;
        String run = identifier(input, "runId");
        String botId = identifier(input, "botId");
        String state = text(input, "state", 32, true);
        if (!Set.of("QUEUED", "RUNNING").contains(state)) return;
        String progressSeq = sequence(input.path("progressSeq").asText()).toString();
        if (!routes.isCurrentHost(host.hostId(), host.connectionEpoch())) return;

        var base = find("run_id", run, false);
        if (base.isEmpty()
                || !host.hostId().equals(base.get("host_id"))
                || !botId.equals(base.get("target_bot_id"))) {
            return;
        }
        String currentState = str(base, "state");
        if (!RUNNING.contains(currentState)) return;
        var hostRow = hosts.route(host.hostId(), false);
        if (!Hosts.isActiveConnection(hostRow, host.connectionEpoch())) {
            return;
        }

        boolean needsTransition = "RUNNING".equals(state) && "QUEUED".equals(currentState);
        if (!needsTransition && canExecute(base)) {
            renewRunHeartbeat(run, state, progressSeq);
            return;
        }

        boolean transitioned = executeHeartbeatTransitionTx(() -> {
            if (!lockTargetForConnection(base, host, botId)) return false;
            var task = find("run_id", run, true);
            if (!RUNNING.contains(str(task, "state"))) return false;
            if (!canExecute(task)) {
                reject(task);
                return false;
            }
            if ("QUEUED".equals(task.get("state"))) {
                db.update("""
                        UPDATE bot_task SET state='RUNNING',state_version=state_version+1,updated_at=UTC_TIMESTAMP(3)
                        WHERE run_id=?
                        """, run);
                changed(find("run_id", run, false), null);
            }
            return true;
        });
        if (transitioned) {
            renewRunHeartbeatAfterCommit(run, state, progressSeq);
        }
    }

    private <T> T executeReadCommittedTx(Supplier<T> action) {
        if (transactions == null) {
            return action.get();
        }
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(Isolation.READ_COMMITTED.value());
        return tx.execute(status -> action.get());
    }

    private boolean executeHeartbeatTransitionTx(Supplier<Boolean> action) {
        return Boolean.TRUE.equals(executeReadCommittedTx(action));
    }

    private void renewRunHeartbeatAfterCommit(String run, String state, String progressSeq) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    renewRunHeartbeat(run, state, progressSeq);
                }
            });
        } else {
            renewRunHeartbeat(run, state, progressSeq);
        }
    }

    private void renewRunHeartbeat(String run, String state, String progressSeq) {
        redis.execute(RENEW_RUN_HB, List.of("aichat:v2:runhb:" + run),
                state, HumanSession.time(Instant.now()), progressSeq);
    }

    // Best-effort zero-write-transaction light path for low-frequency run.progress snapshots.
    // Never acquires row locks, never allocates seq, never touches MessageWindow or chat_message, never triggers bots.
    public void progress(HostIdentity host, JsonNode input) {
        if (!progressEnabled || host == null || input == null || !input.isObject()) return;
        String runId = input.path("runId").textValue();
        if (runId == null || !runId.matches("[a-zA-Z0-9_-]{1,64}")) return;
        JsonNode chunkNode = input.path("chunkSeq");
        if (!chunkNode.isIntegralNumber()) return;
        long chunkSeq = chunkNode.asLong();
        if (chunkSeq < 1L) return;
        String rawText = input.path("text").textValue();
        if (rawText == null) return;
        String rawPhase = input.path("phase").textValue();
        String phase = rawPhase != null && PROGRESS_PHASES.contains(rawPhase) ? rawPhase : null;
        if (rawText.isEmpty() && phase == null) return;
        if (!routes.isCurrentHost(host.hostId(), host.connectionEpoch())) return;

        var rows = db.queryForList("""
                SELECT t.room_id, r.room_type, pr.room_type AS parent_room_type, t.message_id, t.message_seq,
                       t.trigger_user_id, t.target_bot_id, t.host_id, t.state
                FROM bot_task t
                JOIN room r ON r.id = t.room_id
                LEFT JOIN room pr ON r.room_type = 'TOPIC' AND pr.id = r.parent_room_id
                JOIN bot b ON b.bot_id = t.target_bot_id AND b.host_id = t.host_id AND b.enabled = 1 AND b.deleted_at IS NULL
                JOIN bot_host h ON h.host_id = t.host_id AND h.enabled = 1 AND h.deleted_at IS NULL
                JOIN account pa ON pa.id = t.target_bot_id AND pa.status = 'ACTIVE'
                JOIN account ha ON ha.id = t.trigger_user_id AND ha.status = 'ACTIVE'
                JOIN room_member pm ON pm.room_id = t.room_id AND pm.user_id = t.target_bot_id
                  AND pm.active = 1 AND pm.member_epoch = t.target_member_epoch
                WHERE t.run_id = ?
                  AND r.dissolved_at IS NULL
                  AND (r.room_type <> 'TOPIC' OR (pr.id IS NOT NULL AND pr.dissolved_at IS NULL))
                  AND (r.room_type <> 'TOPIC' OR pr.room_type <> 'GROUP' OR EXISTS (
                    SELECT 1 FROM room_member ppm
                    WHERE ppm.room_id = pr.id AND ppm.user_id = t.target_bot_id AND ppm.active = 1
                  ))
                  AND ((r.room_type = 'GROUP' OR (r.room_type = 'TOPIC' AND pr.room_type = 'GROUP')) OR EXISTS (
                    SELECT 1 FROM room_member hm
                    WHERE hm.room_id = t.room_id AND hm.user_id = t.trigger_user_id
                      AND hm.active = 1 AND hm.member_epoch = t.trigger_member_epoch
                  ))
                  AND ((r.room_type = 'GROUP' OR (r.room_type = 'TOPIC' AND pr.room_type = 'GROUP')) OR NOT EXISTS (
                    SELECT 1 FROM user_block ub
                    WHERE (ub.blocker_id = t.trigger_user_id AND ub.blocked_id = t.target_bot_id)
                       OR (ub.blocker_id = t.target_bot_id AND ub.blocked_id = t.trigger_user_id)
                  ))
                """, runId);
        if (rows.isEmpty()) return;
        var task = rows.getFirst();
        if (!host.hostId().equals(task.get("host_id")) || !RUNNING.contains(str(task, "state"))) return;

        String room = str(task, "room_id");
        String triggerMessageId = str(task, "message_id");
        String botId = str(task, "target_bot_id");
        String text = truncateProgressTail(rawText);

        var data = fields(
                "roomId", room,
                "triggerMessageId", triggerMessageId,
                "botId", botId,
                "chunkSeq", chunkSeq,
                "text", text);
        if (phase != null) {
            data.put("phase", phase);
        }
        JsonNode payload = outbox.toTree(data);
        var members = roomMembers.activeHumans(room);
        List<String> actors = new ArrayList<>(members.size());
        for (var member : members) {
            actors.add(member.userId());
        }
        if (actors.isEmpty()) return;
        Map<String, List<Map<String, Object>>> batches = new HashMap<>();
        routes.deliverBatch(id("prg_"), actors, null, "chat.run.progress", payload, batches);
        routes.dispatch(batches);
    }

    static String truncateProgressTail(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= PROGRESS_MAX_UTF8_BYTES) return text;
        int tailBudget = PROGRESS_MAX_UTF8_BYTES - PROGRESS_ELLIPSIS.length();
        int start = bytes.length - tailBudget;
        while (start < bytes.length && (bytes[start] & 0xC0) == 0x80) {
            start++;
        }
        return PROGRESS_ELLIPSIS + new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
    }

    @PostMapping("/api/v2/host/runs/{runId}/result")
    Map<String, Object> result(@PathVariable String runId, @RequestBody JsonNode input, HttpServletRequest request) {
        var session = hosts.require(request);
        return finish(identifier(runId), session, input);
    }

    @PostMapping("/api/v2/rooms/{roomId}/messages/{messageId}/bot-tasks/{botId}/cancel")
    @Transactional(isolation = Isolation.READ_COMMITTED)
    Map<String, Object> cancelTask(@PathVariable String roomId, @PathVariable String messageId,
                                   @PathVariable String botId, HttpServletRequest request) {
        String actorId = humans.require(request).userId();
        return cancel(actorId, roomId, messageId, botId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Map<String, Object> cancel(String actorId, String roomId, String messageId, String targetBotId) {
        String room = identifier(roomId);
        String message = identifier(messageId);
        String target = identifier(targetBotId);
        var task = db.queryForList("""
                SELECT * FROM bot_task WHERE room_id=? AND message_id=? AND target_bot_id=? FOR UPDATE
                """, room, message, target).stream().findFirst().orElseGet(Map::of);
        if (task.isEmpty()) throw problem(404, "TASK_NOT_FOUND");
        String triggerUserId = str(task, "trigger_user_id");
        String ownerId = str(bot(target, false), "owner_id");
        if (actorId == null || (!actorId.equals(triggerUserId) && !actorId.equals(ownerId))) {
            throw problem(403, "TASK_FORBIDDEN");
        }
        String previous = str(task, "state");
        if (!CANCELLABLE.contains(previous)) {
            return fields(
                    "roomId", room,
                    "messageId", message,
                    "targetBotId", target,
                    "state", previous,
                    "stateVersion", ((Number) task.get("state_version")).longValue(),
                    "cancelled", false);
        }
        String deliveryId = str(task, "delivery_id");
        String hostId = str(task, "host_id");
        String runId = str(task, "run_id");
        db.update("""
                UPDATE bot_task SET state='CANCELLED',state_version=state_version+1,result_digest=?,
                  finished_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                WHERE delivery_id=?
                """, hash("CANCELLED\n"), deliveryId);
        var updated = findDelivery(deliveryId);
        changed(updated, RUNNING.contains(previous) ? "DONE" : null);
        dispatchRunCancelAfterCommit(hostId, deliveryId, runId);
        return fields(
                "roomId", room,
                "messageId", message,
                "targetBotId", target,
                "state", "CANCELLED",
                "stateVersion", ((Number) updated.get("state_version")).longValue(),
                "cancelled", true);
    }

    private void dispatchRunCancelAfterCommit(String hostId, String deliveryId, String runId) {
        Runnable dispatch = () -> {
            try {
                Map<String, List<Map<String, Object>>> batches = new HashMap<>();
                routes.deliverHost(id("cnl_"), hostId, null, "run.cancel",
                        fields("deliveryId", deliveryId, "runId", runId), batches);
                routes.dispatch(batches);
            } catch (RuntimeException failure) {
                LOG.warn("Best-effort run.cancel dispatch failed hostId={} deliveryId={} error={}",
                        hostId, deliveryId, failure.getClass().getSimpleName());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    dispatch.run();
                }
            });
        } else {
            dispatch.run();
        }
    }

    @PostMapping("/api/v2/rooms/{room}/bot-tasks/status")
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    Map<String, Object> status(@PathVariable String room, @RequestBody JsonNode input, HttpServletRequest request) {
        String actor = humans.require(request).userId();
        String roomId = identifier(room);
        var access = RoomAccessPolicy.access(db, roomId, actor, false, false);
        var messages = input.path("messageIds");
        if (!messages.isArray() || messages.size() > 50) throw problem(400, "INVALID_ARGUMENT");
        var unique = new LinkedHashSet<String>();
        messages.forEach(message -> unique.add(identifier(message.textValue())));
        if (unique.isEmpty()) {
            return fields("items", List.of());
        }
        List<String> messageIds = List.copyOf(unique);
        String placeholders = String.join(",", Collections.nCopies(messageIds.size(), "?"));
        List<Object> args = new ArrayList<>(messageIds.size() + 3);
        args.add(roomId);
        args.addAll(messageIds);
        args.add(actor);
        args.add(actor);
        var rows = db.queryForList("""
                SELECT t.* FROM bot_task t
                JOIN room r ON r.id=t.room_id AND r.dissolved_at IS NULL
                LEFT JOIN room pr ON r.room_type='TOPIC' AND pr.id=r.parent_room_id
                JOIN account ha ON ha.id=t.trigger_user_id AND ha.status='ACTIVE'
                JOIN account pa ON pa.id=t.target_bot_id AND pa.status='ACTIVE'
                JOIN bot i ON i.bot_id=t.target_bot_id AND i.host_id=t.host_id AND i.enabled=1 AND i.deleted_at IS NULL
                JOIN room_member h ON h.room_id=t.room_id AND h.user_id=t.trigger_user_id
                  AND h.member_epoch=t.trigger_member_epoch AND h.active=1
                JOIN room_member p ON p.room_id=t.room_id AND p.user_id=t.target_bot_id
                  AND p.member_epoch=t.target_member_epoch AND p.active=1
                WHERE t.room_id=? AND t.message_id IN (""" + placeholders + """
                ) AND (r.room_type<>'TOPIC' OR (pr.id IS NOT NULL AND pr.dissolved_at IS NULL))
                  AND (t.trigger_user_id=? OR t.root_trigger_user_id=?)
                """, args.toArray());
        if (rows.isEmpty()) {
            return fields("items", List.of());
        }
        Map<String, Integer> order = new HashMap<>(messageIds.size());
        for (int i = 0; i < messageIds.size(); i++) {
            order.put(messageIds.get(i), i);
        }
        List<Map<String, Object>> ordered = new ArrayList<>(rows);
        ordered.sort(Comparator.comparingInt(row -> order.getOrDefault(str(row, "message_id"), Integer.MAX_VALUE)));
        Map<String, String> heartbeats = batchHeartbeats(ordered);
        var items = new ArrayList<Map<String, Object>>(ordered.size());
        for (var row : ordered) {
            String runId = str(row, "run_id");
            items.add(view(row, runId == null ? null : heartbeats.get(runId)));
        }
        return fields("items", items);
    }

    List<Map<String, Object>> activeRuns(String room, BigInteger after) {
        return db.queryForList("""
                SELECT t.* FROM bot_task t
                WHERE room_id=? AND message_seq>? AND state IN ('QUEUED','RUNNING','UNKNOWN_AFTER_RESTART')
                """, room, after).stream().filter(this::allowed)
                .map(t -> fields("messageId", t.get("message_id"), "targetBotId", t.get("target_bot_id"),
                        "state", "BUSY")).toList();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.transaction.PlatformTransactionManager transactions;

    @PostMapping("/api/v2/rooms/{room}/runs/{run}/refresh")
    Map<String, Object> refresh(@PathVariable String room, @PathVariable String run, HttpServletRequest request) {
        String owner = humans.require(request).userId();
        var task = find("run_id", identifier(run), false);
        if (!identifier(room).equals(task.get("room_id")) || !owner.equals(task.get("trigger_user_id")) || !allowed(task)) {
            throw problem(404, "RUN_NOT_FOUND");
        }
        if (!RUNNING.contains(str(task, "state"))) return outcome(task);
        String actor = str(task, "target_bot_id");
        String hostId = str(task, "host_id");
        String activeEpoch = hosts.requireActiveEpoch(hostId);
        var response = routes.hostRpc(hostId, activeEpoch, "run.query", fields("runId", run, "botId", actor));
        if (!run.equals(response.payload().path("runId").textValue()) || !actor.equals(response.payload().path("botId").textValue())) {
            throw problem(503, "RUN_QUERY_INTERRUPTED");
        }
        // Snapshots are advisory. Only the authenticated HTTP result may publish a reply.
        var latest = find("run_id", run, false);
        if (!allowed(latest)) throw problem(404, "RUN_NOT_FOUND");
        var result = outcome(latest);
        String state = response.payload().path("state").asText();
        if (RUNNING.contains(str(latest, "state")) && RUNNING.contains(state)) result.put("state", state);
        return result;
    }

    private record ParsedReply(String text, List<String> attachmentIds, Map<String, String> rolesById, String digestBody) {
        boolean hasAttachments() {
            return !attachmentIds.isEmpty();
        }
    }

    private record FinishTxOutcome(boolean rejected, Map<String, Object> body) {
        static FinishTxOutcome rejectedOutcome() {
            return new FinishTxOutcome(true, null);
        }

        static FinishTxOutcome ok(Map<String, Object> body) {
            return new FinishTxOutcome(false, body);
        }
    }

    private Map<String, Object> finish(String run, Hosts.Session session, JsonNode input) {
        if (input == null || !input.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String state = text(input, "state", 32, true);
        if (!RESULTS.contains(state)) {
            if (!"UNKNOWN_AFTER_RESTART".equals(state)) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            return finishNonTerminal(run, session, input, state);
        }

        String failure = "FAILED".equals(state) ? text(input, "failureCode", 64, true) : null;
        String summary = "FAILED".equals(state) && input.hasNonNull("failureSummary")
                ? text(input, "failureSummary", 256, true) : null;
        ParsedReply parsedReply = "COMPLETED".equals(state)
                ? parseCompletedReply(input.path("result"))
                : new ParsedReply(null, List.of(), Map.of(), "");
        String body = parsedReply.digestBody();
        String digest = hash(state + "\n" + (failure == null ? body : failure));

        // Step 1 (outside any DB transaction): lightweight read + idempotent terminal replay before verifyAndStage.
        var base = find("run_id", run, false);
        if (base.isEmpty() || !session.actor().equals(base.get("host_id")) || hosts.byId(session.id()) == null
                || (input.has("botId") && !str(base, "target_bot_id").equals(input.path("botId").textValue()))) {
            throw problem(404, "RUN_NOT_FOUND");
        }
        String baseState = str(base, "state");
        if (!RUNNING.contains(baseState)) {
            if (!canExecute(base)) {
                throw problem(404, "RUN_NOT_FOUND");
            }
            if (!digest.equals(base.get("result_digest"))) {
                throw problem(409, "RUN_RESULT_CONFLICT");
            }
            return outcome(base);
        }

        // Step 2 (strictly outside any DB transaction/lock): verify & stage MIXED attachments only for RUNNING tasks.
        List<AttachmentService.StagedAttachment> staged = List.of();
        String room = str(base, "room_id");
        String targetBotId = str(base, "target_bot_id");
        BigInteger targetMemberEpoch = sequence(base.get("target_member_epoch").toString());
        if ("COMPLETED".equals(state) && parsedReply.hasAttachments() && canExecute(base)) {
            try {
                staged = sender.stageAttachments(parsedReply.attachmentIds(), parsedReply.rolesById(),
                        room, targetBotId, targetMemberEpoch);
            } catch (Problem failureProblem) {
                if (failureProblem.status == 409 && "ATTACHMENT_ALREADY_BOUND".equals(failureProblem.getMessage())) {
                    var latest = find("run_id", run, false);
                    if (!latest.isEmpty() && !RUNNING.contains(str(latest, "state"))) {
                        if (!canExecute(latest)) {
                            throw problem(404, "RUN_NOT_FOUND");
                        }
                        if (!digest.equals(latest.get("result_digest"))) {
                            throw problem(409, "RUN_RESULT_CONFLICT");
                        }
                        return outcome(latest);
                    }
                }
                throw failureProblem;
            }
        }

        // Step 3 (short transaction): re-verify locks/permissions/state, atomically bind & publish via MessageSender.
        List<AttachmentService.StagedAttachment> finalStaged = staged;
        FinishTxOutcome txOutcome = executeFinishTx(() -> {
            if (!lockTargetForSession(base, session.actor(), targetBotId) || hosts.byId(session.id()) == null) {
                throw problem(404, "RUN_NOT_FOUND");
            }
            var task = find("run_id", run, true);
            if (task.isEmpty()) {
                throw problem(404, "RUN_NOT_FOUND");
            }
            if (!canExecute(task)) {
                reject(task);
                return FinishTxOutcome.rejectedOutcome();
            }
            String previous = str(task, "state");
            if (!RUNNING.contains(previous)) {
                if (!digest.equals(task.get("result_digest"))) {
                    throw problem(409, "RUN_RESULT_CONFLICT");
                }
                return FinishTxOutcome.ok(outcome(task));
            }
            String reply = null;
            BigInteger seq = null;
            if ("COMPLETED".equals(state)) {
                if (parsedReply.hasAttachments() && finalStaged.isEmpty()) {
                    throw problem(503, "ATTACHMENT_UNAVAILABLE");
                }
                BigInteger fallbackLastSeq = roomSequence == null ? lockRoom(room) : null;
                String parentRoomId = parentRoomIdIfTopic(room);
                var sent = sender.commitInTransaction(SendCommand.transactional(
                        room, parentRoomId, targetBotId, "BOT", targetMemberEpoch,
                        parsedReply.text(), finalStaged, List.of(), str(task, "message_id"),
                        null, run, false, fallbackLastSeq));
                reply = sent.messageId();
                seq = sent.seq();
            }
            db.update("""
                    UPDATE bot_task SET state=?,state_version=state_version+1,reply_message_id=?,reply_seq=?,
                      result_digest=?,failure_code=?,failure_summary=?,finished_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                    WHERE run_id=?
                    """, state, reply, seq, digest, failure, summary, run);
            task = find("run_id", run, false);
            changed(task, "DONE");
            return FinishTxOutcome.ok(outcome(task));
        });
        if (txOutcome.rejected()) {
            throw problem(404, "RUN_NOT_FOUND");
        }
        return txOutcome.body();
    }

    private Map<String, Object> finishNonTerminal(String run, Hosts.Session session, JsonNode input, String state) {
        FinishTxOutcome txOutcome = executeFinishTx(() -> {
            var base = find("run_id", run, false);
            if (!lockTargetForSession(base, session.actor(), str(base, "target_bot_id")) || hosts.byId(session.id()) == null
                    || (input.has("botId") && !str(base, "target_bot_id").equals(input.path("botId").textValue()))) {
                throw problem(404, "RUN_NOT_FOUND");
            }
            var task = find("run_id", run, true);
            if (task.isEmpty()) {
                throw problem(404, "RUN_NOT_FOUND");
            }
            if (!canExecute(task)) {
                reject(task);
                return FinishTxOutcome.rejectedOutcome();
            }
            String previous = str(task, "state");
            if (RUNNING.contains(previous) && !state.equals(previous)) {
                db.update("""
                        UPDATE bot_task SET state=?,state_version=state_version+1,updated_at=UTC_TIMESTAMP(3)
                        WHERE run_id=?
                        """, state, run);
                task = find("run_id", run, false);
                changed(task, null);
            }
            return FinishTxOutcome.ok(outcome(task));
        });
        if (txOutcome.rejected()) {
            throw problem(404, "RUN_NOT_FOUND");
        }
        return txOutcome.body();
    }

    private FinishTxOutcome executeFinishTx(Supplier<FinishTxOutcome> action) {
        if (transactions == null) {
            return action.get();
        }
        var tx = new TransactionTemplate(transactions);
        tx.setIsolationLevel(Isolation.READ_COMMITTED.value());
        return tx.execute(status -> action.get());
    }

    private ParsedReply parseCompletedReply(JsonNode result) {
        if (result == null || !result.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String kind = result.path("kind").textValue();
        JsonNode bodyNode = result.path("body");
        if (!bodyNode.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        if ("TEXT".equals(kind)) {
            MessageBody.ParsedBotContent parsed = MessageBody.parseBotContent(bodyNode.path("text"), null);
            return new ParsedReply(parsed.text(), List.of(), Map.of(), parsed.text());
        }
        if (!"MIXED".equals(kind)) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        var fieldNames = bodyNode.fieldNames();
        while (fieldNames.hasNext()) {
            String field = fieldNames.next();
            if (!"text".equals(field) && !"attachments".equals(field)) {
                throw problem(400, "INVALID_ARGUMENT");
            }
        }
        JsonNode attachmentsNode = bodyNode.path("attachments");
        if (!attachmentsNode.isArray() || attachmentsNode.isEmpty()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        MessageBody.ParsedBotContent parsed = MessageBody.parseBotContent(bodyNode.path("text"), attachmentsNode);
        Map<String, Object> canonicalBody = new LinkedHashMap<>();
        if (parsed.text() != null) {
            canonicalBody.put("text", parsed.text());
        }
        canonicalBody.put("attachments", parsed.canonicalAttachments());
        String digestBody = outbox.encode(fields("kind", "MIXED", "body", canonicalBody));
        return new ParsedReply(parsed.text(), parsed.attachmentIds(), parsed.rolesById(), digestBody);
    }

    private void reject(Map<String, Object> task) {
        String state = str(task, "state");
        if (!RUNNING.contains(state) && !"PENDING_HANDOVER".equals(state)) return;
        String delivery = str(task, "delivery_id");
        db.update("""
                UPDATE bot_task SET state='REJECTED_PERMISSION',state_version=state_version+1,
                  finished_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3) WHERE delivery_id=?
                """, delivery);
        changed(find("delivery_id", delivery, false), RUNNING.contains(state) ? "DONE" : null);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void expire() {
        for (String delivery : db.queryForList("""
                SELECT delivery_id FROM bot_task
                WHERE state='PENDING_HANDOVER' AND handover_deadline<UTC_TIMESTAMP(3)
                ORDER BY handover_deadline LIMIT 1024
                """, String.class)) {
            executeReadCommittedTx(() -> {
                if (db.update("""
                        UPDATE bot_task SET state='DELIVERY_EXPIRED',state_version=state_version+1,
                          finished_at=UTC_TIMESTAMP(3),updated_at=UTC_TIMESTAMP(3)
                        WHERE delivery_id=? AND state='PENDING_HANDOVER' AND handover_deadline<UTC_TIMESTAMP(3)
                        """, delivery) != 0) {
                    changed(findDelivery(delivery), null);
                }
                return null;
            });
        }
    }

    void deliverStatus(String eventId, JsonNode event, Map<String, List<Map<String, Object>>> batches) {
        var task = db.queryForList("""
                SELECT t.*, r.room_type, pr.room_type AS parent_room_type
                FROM bot_task t
                JOIN room r ON r.id=t.room_id
                LEFT JOIN room pr ON r.room_type='TOPIC' AND pr.id=r.parent_room_id
                WHERE t.delivery_id=?
                """, event.path("deliveryId").asText()).stream().findFirst().orElseGet(Map::of);
        if (task.isEmpty()) return;
        String room = str(task, "room_id");
        String roomType = str(task, "room_type");
        String effectiveRoomType = "TOPIC".equals(roomType) ? str(task, "parent_room_type") : roomType;
        String sender = str(task, "trigger_user_id");
        String root = str(task, "root_trigger_user_id");
        String observer = root != null ? root : sender;
        String target = str(task, "target_bot_id");
        boolean allowed = allowed(task);
        String state = event.path("status").textValue();
        var members = roomMembers.activeHumans(room);
        List<RoomMembersCache.Member> eligible = new ArrayList<>(members.size());
        List<String> actors = new ArrayList<>(members.size());
        for (var member : members) {
            eligible.add(member);
            actors.add(member.userId());
        }
        if (eligible.isEmpty()) return;
        Map<String, Map<String, JsonNode>> routesByActor = routes.onlineBatch(actors);
        Map<String, Object> taskView = null;
        for (var member : eligible) {
            String actor = member.userId();
            Map<String, JsonNode> actorRoutes = routesByActor.get(actor);
            if (actorRoutes == null || actorRoutes.isEmpty()) continue;
            String epoch = member.memberEpoch();
            if (actor.equals(observer) && allowed) {
                if (taskView == null) {
                    taskView = view(task);
                }
                routes.deliverToRoutes(eventId, actor, actorRoutes, null, "chat.task.updated",
                        outbox.toTree(fields("roomId", room, "memberEpoch", epoch,
                                "messageId", task.get("message_id"), "task", taskView)), batches);
            }
            if ("GROUP".equals(effectiveRoomType) && !actor.equals(observer)
                    && state != null && (allowed || "DONE".equals(state))
                    && (!"BUSY".equals(state) || RUNNING.contains(str(task, "state")))) {
                routes.deliverToRoutes(eventId, actor, actorRoutes, null, "chat.run.status",
                        outbox.toTree(fields("roomId", room, "memberEpoch", epoch,
                                "messageId", task.get("message_id"),
                                "targetBotId", target, "state", state, "version", event.path("version").asText())), batches);
            }
        }
    }

    private String parentRoomIdIfTopic(String roomId) {
        var rows = db.queryForList("SELECT parent_room_id FROM room WHERE id=? AND room_type='TOPIC'", String.class, roomId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void changed(Map<String, Object> task, String status) {
        outbox.append("bot.task.changed", str(task, "room_id"), fields("deliveryId", task.get("delivery_id"),
                "status", status, "version", task.get("state_version").toString()));
    }

    Map<String, Object> findDelivery(String delivery) {
        return find("delivery_id", delivery, false);
    }

    private Map<String, Object> find(String column, String id, boolean lock) {
        return db.queryForList("SELECT * FROM bot_task WHERE " + column + "=?" + (lock ? " FOR UPDATE" : ""), id)
                .stream().findFirst().orElseGet(Map::of);
    }

    private BigInteger lockRoom(String room) {
        return db.queryForObject("SELECT last_seq FROM room WHERE id=? FOR UPDATE", BigInteger.class, room);
    }

    private Map<String, String> batchHeartbeats(List<Map<String, Object>> taskRows) {
        List<String> runningRunIds = new ArrayList<>();
        for (var task : taskRows) {
            String run = str(task, "run_id");
            String state = str(task, "state");
            if (run != null && RUNNING.contains(state)) {
                runningRunIds.add(run);
            }
        }
        if (runningRunIds.isEmpty()) {
            return Map.of();
        }
        List<String> uniqueRuns = List.copyOf(new LinkedHashSet<>(runningRunIds));
        Map<String, String> result = new HashMap<>(uniqueRuns.size());
        try {
            List<Object> raw = redis.executePipelined(new SessionCallback<Object>() {
                @Override
                @SuppressWarnings("unchecked")
                public <K, V> Object execute(RedisOperations<K, V> operations) {
                    var ops = (RedisOperations<String, String>) operations;
                    for (String runId : uniqueRuns) {
                        ops.opsForHash().get("aichat:v2:runhb:" + runId, "lastHeartbeatAt");
                    }
                    return null;
                }
            });
            if (raw != null) {
                for (int i = 0; i < uniqueRuns.size() && i < raw.size(); i++) {
                    Object value = raw.get(i);
                    if (value != null) {
                        String hb = value instanceof byte[] bytes
                                ? new String(bytes, StandardCharsets.UTF_8) : value.toString();
                        result.put(uniqueRuns.get(i), hb);
                    }
                }
            }
        } catch (DataAccessException unavailable) {
            // The task ledger remains readable during a Redis outage.
        }
        return result;
    }

    private Map<String, Object> view(Map<String, Object> task) {
        String state = str(task, "state");
        String run = str(task, "run_id");
        String heartbeat = null;
        if (run != null && RUNNING.contains(state)) {
            try {
                heartbeat = (String) redis.opsForHash().get("aichat:v2:runhb:" + run, "lastHeartbeatAt");
            } catch (DataAccessException unavailable) {
                // The task ledger remains readable during a Redis outage.
            }
        }
        return view(task, heartbeat);
    }

    private Map<String, Object> view(Map<String, Object> task, String heartbeat) {
        String state = str(task, "state");
        String run = str(task, "run_id");
        Object accepted = task.get("accepted_at");
        Instant latest = heartbeat != null ? Instant.parse(heartbeat)
                : accepted == null ? null : Instant.parse(RoomAccessPolicy.time(accepted));
        return fields("deliveryId", task.get("delivery_id"), "messageId", task.get("message_id"),
                "targetBotId", task.get("target_bot_id"), "state", state,
                "version", task.get("state_version").toString(), "runId", run, "lastHeartbeatAt", heartbeat,
                "awaitingConfirmation", RUNNING.contains(state) && latest != null && latest.plusSeconds(180).isBefore(Instant.now()),
                "replyMessageId", task.get("reply_message_id"), "failureCode", task.get("failure_code"),
                "failureSummary", task.get("failure_summary"));
    }

    private Map<String, Object> outcome(Map<String, Object> task) {
        String state = str(task, "state");
        return fields("runId", task.get("run_id"), "state", state, "roomId", task.get("room_id"),
                "inReplyTo", task.get("message_id"), "terminal", !RUNNING.contains(state),
                "replyMessageId", task.get("reply_message_id"),
                "replySeq", Objects.toString(task.get("reply_seq"), null), "failureCode", task.get("failure_code"),
                "failureSummary", task.get("failure_summary"));
    }

    private static String str(Map<String, Object> row, String column) {
        return (String) row.get(column);
    }
}
