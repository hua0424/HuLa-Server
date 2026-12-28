package io.huaaichat.api;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

final class ChatApi {
    private ChatApi() {}

    static String id(String prefix) {
        return prefix + UUID.randomUUID();
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    static boolean equal(String expected, String actual) {
        return actual != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }

    static void authorizeInternal(String secret, HttpServletRequest request) {
        if (secret == null || secret.isBlank() || !equal(secret, request.getHeader("X-Aichat-Internal"))) {
            throw problem(403, "INTERNAL_FORBIDDEN");
        }
    }

    static Map<String, Object> fields(Object... pairs) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < pairs.length; index += 2) {
            result.put((String) pairs[index], pairs[index + 1]);
        }
        return result;
    }

    static String text(JsonNode body, String field, int max, boolean required) {
        JsonNode node = body.path(field);
        if (node.isMissingNode() && !required) return null;
        if (!node.isTextual() || node.textValue().codePointCount(0, node.textValue().length()) > max) {
            throw problem(400, "INVALID_ARGUMENT");
        }
        return node.textValue();
    }

    static String identifier(JsonNode body, String field) {
        return identifier(text(body, field, 64, true));
    }

    static String identifier(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9_-]{1,64}")) throw problem(400, "INVALID_ARGUMENT");
        return value;
    }

    static BigInteger sequence(String value) {
        if (value == null || !value.matches("[0-9]{1,20}")) throw problem(400, "INVALID_ARGUMENT");
        BigInteger number = new BigInteger(value);
        if (number.bitLength() > 64) throw problem(400, "INVALID_ARGUMENT");
        return number;
    }

    static int limit(int value, int max) {
        if (value < 1 || value > max) throw problem(400, "INVALID_ARGUMENT");
        return value;
    }

    static Problem problem(int status, String code) {
        return new Problem(status, code);
    }

    static Problem problem(int status, String code, String detailMessage) {
        return new Problem(status, code, null, detailMessage);
    }

    static class Problem extends RuntimeException {
        final int status;
        final String contentRange;
        final String detailMessage;

        Problem(int status, String code) {
            this(status, code, null, null);
        }

        Problem(int status, String code, String contentRange) {
            this(status, code, contentRange, null);
        }

        Problem(int status, String code, String contentRange, String detailMessage) {
            super(code);
            this.status = status;
            this.contentRange = contentRange;
            this.detailMessage = detailMessage;
        }

        String detailMessage() {
            return detailMessage != null ? detailMessage : getMessage();
        }
    }
}

@RestControllerAdvice
class ChatErrors {
    @ExceptionHandler({
            org.springframework.http.converter.HttpMessageNotReadableException.class,
            org.springframework.web.bind.ServletRequestBindingException.class,
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
            org.springframework.web.multipart.MaxUploadSizeExceededException.class,
            org.springframework.web.multipart.support.MissingServletRequestPartException.class
    })
    ResponseEntity<ApiErrorController.ErrorBody> invalid(HttpServletRequest request) {
        return chatError(ChatApi.problem(400, "INVALID_ARGUMENT"), request);
    }

    @ExceptionHandler(ChatApi.Problem.class)
    ResponseEntity<ApiErrorController.ErrorBody> chatError(ChatApi.Problem failure, HttpServletRequest request) {
        var response = ResponseEntity.status(failure.status);
        if (Boolean.TRUE.equals(request.getAttribute("attachmentContent"))) {
            response.header("Cache-Control", "private, no-store");
        }
        if (failure.contentRange != null) response.header("Content-Range", failure.contentRange);
        if ("HEAD".equals(request.getMethod())) return response.build();
        return response.body(new ApiErrorController.ErrorBody(
                (String) request.getAttribute(RequestIdFilter.ATTRIBUTE),
                new ApiErrorController.ErrorDetail(failure.getMessage(), failure.detailMessage())));
    }
}
