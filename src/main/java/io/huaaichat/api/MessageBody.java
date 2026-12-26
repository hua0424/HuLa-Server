package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.huaaichat.api.ChatApi.*;

final class MessageBody {
    static final int HUMAN_MAX_CODE_POINTS = 16_384;
    static final int HUMAN_MAX_UTF8_BYTES = 65_536;
    static final int BOT_MAX_TEXT_UTF8_BYTES = 262_144;
    static final int MAX_ATTACHMENTS = 5;
    static final String ROLE_FULL_TEXT = "FULL_TEXT";
    static final Set<String> ALLOWED_KINDS = Set.of("TEXT", "IMAGE", "FILE", "MIXED");
    static final Set<String> SAFE_IMAGE_TYPES = Set.of("image/png", "image/jpeg", "image/gif", "image/webp");
    private static final Set<String> ALLOWED_INPUT_BODY_KEYS = Set.of("text", "attachmentId", "attachmentIds");

    private MessageBody() {}

    record ParsedInput(String suppliedKind, String text, List<String> attachmentIds, boolean legacySingleAttachment) {
        boolean isPureText() {
            return attachmentIds.isEmpty();
        }

        String canonicalKind() {
            if (attachmentIds.isEmpty()) return "TEXT";
            if (legacySingleAttachment && suppliedKind != null) return suppliedKind;
            return suppliedKind != null ? suppliedKind : "MIXED";
        }

        Map<String, Object> canonicalBody() {
            if (attachmentIds.isEmpty()) {
                return fields("text", text);
            }
            if (legacySingleAttachment) {
                return fields("attachmentId", attachmentIds.getFirst());
            }
            Map<String, Object> body = new LinkedHashMap<>();
            if (text != null) {
                body.put("text", text);
            }
            body.put("attachmentIds", attachmentIds);
            return body;
        }
    }

    record AttachmentMeta(String kind, String attachmentId, String fileName, String contentType,
                          long byteSize, String expiresAt, String role) {
        AttachmentMeta(String kind, String attachmentId, String fileName, String contentType,
                       long byteSize, String expiresAt) {
            this(kind, attachmentId, fileName, contentType, byteSize, expiresAt, null);
        }

        Map<String, Object> toSingleBody() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("attachmentId", attachmentId);
            map.put("fileName", fileName);
            map.put("contentType", contentType);
            map.put("byteSize", byteSize);
            if (expiresAt != null) {
                map.put("expiresAt", expiresAt);
            }
            if (role != null) {
                map.put("role", role);
            }
            return map;
        }

        Map<String, Object> toMixedEntry() {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("kind", kind);
            map.put("attachmentId", attachmentId);
            map.put("fileName", fileName);
            map.put("contentType", contentType);
            map.put("byteSize", byteSize);
            if (expiresAt != null) {
                map.put("expiresAt", expiresAt);
            }
            if (role != null) {
                map.put("role", role);
            }
            return map;
        }
    }

    record Built(String kind, Map<String, Object> body) {}

    record ParsedBotContent(String text, List<String> attachmentIds, Map<String, String> rolesById,
                            List<Map<String, Object>> canonicalAttachments) {
        boolean hasAttachments() {
            return !attachmentIds.isEmpty();
        }
    }

    static ParsedBotContent parseBotContent(JsonNode textNode, JsonNode attachmentsNode) {
        String effectiveText = null;
        if (textNode != null && !textNode.isMissingNode()) {
            if (!textNode.isTextual()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            String normalized = normalizeBotText(textNode.textValue());
            effectiveText = normalized.isBlank() ? null : normalized;
        }

        List<String> attachmentIds = List.of();
        Map<String, String> rolesById = Map.of();
        List<Map<String, Object>> canonicalAttachments = List.of();
        if (attachmentsNode != null && !attachmentsNode.isMissingNode()) {
            if (!attachmentsNode.isArray() || attachmentsNode.size() > MAX_ATTACHMENTS) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            if (!attachmentsNode.isEmpty()) {
                var uniqueIds = new LinkedHashSet<String>(attachmentsNode.size());
                var roles = new LinkedHashMap<String, String>();
                var canonical = new ArrayList<Map<String, Object>>(attachmentsNode.size());
                int fullTextCount = 0;
                for (JsonNode item : attachmentsNode) {
                    if (!item.isObject()) {
                        throw problem(400, "INVALID_ARGUMENT");
                    }
                    var itemFields = item.fieldNames();
                    while (itemFields.hasNext()) {
                        String field = itemFields.next();
                        if (!"attachmentId".equals(field) && !"role".equals(field)) {
                            throw problem(400, "INVALID_ARGUMENT");
                        }
                    }
                    String attachmentId = identifier(item, "attachmentId");
                    if (!uniqueIds.add(attachmentId)) {
                        throw problem(400, "INVALID_ARGUMENT");
                    }
                    String role = null;
                    if (item.hasNonNull("role")) {
                        JsonNode roleNode = item.get("role");
                        if (!roleNode.isTextual() || !ROLE_FULL_TEXT.equals(roleNode.textValue())) {
                            throw problem(400, "INVALID_ARGUMENT");
                        }
                        role = ROLE_FULL_TEXT;
                        fullTextCount++;
                        if (fullTextCount > 1) {
                            throw problem(400, "INVALID_ARGUMENT");
                        }
                        roles.put(attachmentId, role);
                    }
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("attachmentId", attachmentId);
                    if (role != null) {
                        entry.put("role", role);
                    }
                    canonical.add(entry);
                }
                attachmentIds = List.copyOf(uniqueIds);
                rolesById = Collections.unmodifiableMap(roles);
                canonicalAttachments = List.copyOf(canonical);
            }
        }

        if (effectiveText == null && attachmentIds.isEmpty()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return new ParsedBotContent(effectiveText, attachmentIds, rolesById, canonicalAttachments);
    }

    static String normalizeBotText(String raw) {
        String normalized = raw.replace("\r\n", "\n");
        if (normalized.getBytes(StandardCharsets.UTF_8).length > BOT_MAX_TEXT_UTF8_BYTES
                || !StandardCharsets.UTF_8.newEncoder().canEncode(normalized)) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return normalized;
    }

    static ParsedInput parseHumanSend(JsonNode input) {
        if (input == null || !input.isObject()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String suppliedKind = null;
        JsonNode kindNode = input.path("kind");
        if (!kindNode.isMissingNode()) {
            if (!kindNode.isTextual() || !ALLOWED_KINDS.contains(kindNode.textValue())) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            suppliedKind = kindNode.textValue();
        }

        JsonNode body = input.path("body");
        if (!body.isObject() || body.isEmpty()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        var fieldNames = body.fieldNames();
        while (fieldNames.hasNext()) {
            if (!ALLOWED_INPUT_BODY_KEYS.contains(fieldNames.next())) {
                throw problem(400, "INVALID_ARGUMENT");
            }
        }

        boolean hasSingle = body.has("attachmentId");
        boolean hasMulti = body.has("attachmentIds");
        if (hasSingle && hasMulti) {
            throw problem(400, "INVALID_ARGUMENT");
        }

        String rawText = null;
        if (body.has("text")) {
            JsonNode textNode = body.get("text");
            if (!textNode.isTextual()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            rawText = textNode.textValue();
            validateHumanText(rawText);
        }

        List<String> attachmentIds;
        if (hasSingle) {
            attachmentIds = List.of(identifier(body, "attachmentId"));
        } else if (hasMulti) {
            JsonNode arr = body.get("attachmentIds");
            if (!arr.isArray() || arr.size() > MAX_ATTACHMENTS) {
                throw problem(400, "INVALID_ARGUMENT");
            }
            var unique = new LinkedHashSet<String>(arr.size());
            for (JsonNode item : arr) {
                if (!item.isTextual()) {
                    throw problem(400, "INVALID_ARGUMENT");
                }
                String attId = identifier(item.textValue());
                if (!unique.add(attId)) {
                    throw problem(400, "INVALID_ARGUMENT");
                }
            }
            attachmentIds = List.copyOf(unique);
        } else {
            attachmentIds = List.of();
        }

        // Blank text + attachments: ignore blank text and send as pure attachment message.
        String effectiveText = (rawText != null && rawText.isBlank()) ? null : rawText;
        if (effectiveText == null && attachmentIds.isEmpty()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        if (hasSingle && effectiveText != null) {
            throw problem(400, "INVALID_ARGUMENT");
        }

        if ("TEXT".equals(suppliedKind)) {
            if (effectiveText == null || !attachmentIds.isEmpty()) {
                throw problem(400, "INVALID_ARGUMENT");
            }
        } else if ("IMAGE".equals(suppliedKind) || "FILE".equals(suppliedKind)) {
            if (effectiveText != null || attachmentIds.size() != 1) {
                throw problem(400, "INVALID_ARGUMENT");
            }
        }

        return new ParsedInput(suppliedKind, effectiveText, attachmentIds, hasSingle);
    }

    static void validateHumanText(String value) {
        if (value == null) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        if (value.codePointCount(0, value.length()) > HUMAN_MAX_CODE_POINTS) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > HUMAN_MAX_UTF8_BYTES) {
            throw problem(400, "INVALID_ARGUMENT");
        }
    }

    static Built build(String text, List<AttachmentMeta> attachments) {
        List<AttachmentMeta> safeAttachments = attachments == null ? List.of() : attachments;
        if (safeAttachments.size() > MAX_ATTACHMENTS) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        String effectiveText = (text == null || text.isBlank()) ? null : text;
        if (effectiveText == null && safeAttachments.isEmpty()) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        if (safeAttachments.isEmpty()) {
            return new Built("TEXT", fields("text", effectiveText));
        }
        if (effectiveText == null && safeAttachments.size() == 1) {
            AttachmentMeta single = safeAttachments.getFirst();
            return new Built(single.kind(), single.toSingleBody());
        }
        Map<String, Object> body = new LinkedHashMap<>();
        if (effectiveText != null) {
            body.put("text", effectiveText);
        }
        List<Map<String, Object>> items = new ArrayList<>(safeAttachments.size());
        for (AttachmentMeta meta : safeAttachments) {
            items.add(meta.toMixedEntry());
        }
        body.put("attachments", items);
        return new Built("MIXED", body);
    }

    static Built buildText(String text) {
        return new Built("TEXT", fields("text", text));
    }

    static boolean isComplete(String kind, JsonNode body) {
        if (kind == null || body == null || !body.isObject() || body.isEmpty()) {
            return false;
        }
        return switch (kind) {
            case "TEXT" -> body.path("text").isTextual() && !body.path("text").asText().isEmpty();
            case "IMAGE", "FILE" -> body.path("attachmentId").isTextual()
                    && !body.path("attachmentId").asText().isEmpty();
            case "MIXED" -> isCompleteMixed(body);
            default -> false;
        };
    }

    private static boolean isCompleteMixed(JsonNode body) {
        if (body.has("text")) {
            JsonNode text = body.get("text");
            if (!text.isTextual() || text.asText().isEmpty()) {
                return false;
            }
        }
        JsonNode attachments = body.path("attachments");
        if (!attachments.isArray() || attachments.isEmpty() || attachments.size() > MAX_ATTACHMENTS) {
            return false;
        }
        for (JsonNode item : attachments) {
            if (!item.isObject()) return false;
            String itemKind = item.path("kind").textValue();
            if (!"IMAGE".equals(itemKind) && !"FILE".equals(itemKind)) return false;
            String attId = item.path("attachmentId").textValue();
            if (attId == null || attId.isEmpty()) return false;
        }
        return true;
    }

    /**
     * Silently strips legacy sha256 from stored single-attachment or MIXED bodies while preserving
     * all current and forward-compatible optional fields (e.g. expiresAt, #625 role).
     */
    static JsonNode sanitizeForOutput(String kind, JsonNode body, ObjectMapper json) {
        if (body == null || !body.isObject()) {
            return body;
        }
        if ("IMAGE".equals(kind) || "FILE".equals(kind)) {
            if (!body.has("sha256")) {
                return body;
            }
            ObjectNode copy = ((ObjectNode) body).deepCopy();
            copy.remove("sha256");
            return copy;
        }
        if ("MIXED".equals(kind)) {
            JsonNode attachments = body.path("attachments");
            if (!attachments.isArray()) {
                return body;
            }
            boolean hasLegacy = false;
            for (JsonNode item : attachments) {
                if (item.isObject() && item.has("sha256")) {
                    hasLegacy = true;
                    break;
                }
            }
            if (!hasLegacy) {
                return body;
            }
            ObjectNode copy = ((ObjectNode) body).deepCopy();
            ArrayNode arr = (ArrayNode) copy.path("attachments");
            for (JsonNode item : arr) {
                if (item instanceof ObjectNode obj) {
                    obj.remove("sha256");
                }
            }
            return copy;
        }
        return body;
    }

    static int estimateCharLength(String kind, JsonNode body) {
        if (body == null || !body.isObject()) {
            return 1;
        }
        if ("TEXT".equals(kind)) {
            return Math.max(1, body.path("text").asText("").length());
        }
        if ("MIXED".equals(kind)) {
            int total = body.path("text").asText("").length();
            JsonNode attachments = body.path("attachments");
            if (attachments.isArray()) {
                for (JsonNode item : attachments) {
                    total += item.path("fileName").asText("").length()
                            + item.path("attachmentId").asText("").length() + 32;
                }
            }
            return Math.max(1, total);
        }
        String fileName = body.path("fileName").asText("");
        String attachmentId = body.path("attachmentId").asText("");
        return fileName.length() + attachmentId.length() + 32;
    }
}
