package io.huaaichat.v2.api;

import io.huaaichat.v2.attachment.ObjectStoragePort;
import io.huaaichat.v2.attachment.ObjectStoragePort.Area;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.util.Map;

import static io.huaaichat.v2.api.ChatApi.*;

@RestController
@RequestMapping("/api/v2/assets/avatars")
class AvatarController {
    private static final long MAX_BYTES = 2 * 1024 * 1024;
    private final ObjectStoragePort storage;
    private final HumanSession sessions;

    AvatarController(ObjectStoragePort storage, HumanSession sessions) {
        this.storage = storage;
        this.sessions = sessions;
    }

    @PostMapping
    ResponseEntity<?> upload(@RequestParam("file") MultipartFile file, HttpServletRequest request) throws IOException {
        var actor = sessions.require(request);
        sessions.rate("avatar", actor.userId(), 10);
        if (file.isEmpty() || file.getSize() > MAX_BYTES) throw problem(400, "INVALID_ARGUMENT");
        try (var input = new java.io.BufferedInputStream(file.getInputStream())) {
            input.mark(12);
            byte[] magic = input.readNBytes(12);
            input.reset();
            String extension = extension(magic);
            String key = id("av_") + "_" + extension;
            storage.putObject(Area.AVATARS, key, input, file.getSize(), "image/" + extension);
            return ResponseEntity.status(201).body(Map.of("avatarUrl", "/api/v2/assets/avatars/" + key));
        }
    }

    @GetMapping("/{key}")
    ResponseEntity<StreamingResponseBody> fetch(@PathVariable String key) {
        if (!key.matches("av_[a-f0-9-]{36}_(png|jpeg|gif|webp)")) throw problem(404, "AVATAR_NOT_FOUND");
        try {
            var input = storage.getObject(Area.AVATARS, key);
            StreamingResponseBody body = output -> {
                try (input) {
                    input.transferTo(output);
                }
            };
            return ResponseEntity.ok().header("Content-Type", "image/" + key.substring(key.lastIndexOf('_') + 1))
                    .header("X-Content-Type-Options", "nosniff")
                    .header("Cache-Control", "public,max-age=86400,immutable").body(body);
        } catch (IOException failure) {
            throw problem(404, "AVATAR_NOT_FOUND");
        }
    }

    private static String extension(byte[] magic) {
        var header = java.util.HexFormat.of().formatHex(magic);
        if (header.startsWith("89504e470d0a1a0a")) return "png";
        if (header.startsWith("ffd8ff")) return "jpeg";
        if (header.startsWith("474946383761") || header.startsWith("474946383961")) return "gif";
        if (header.startsWith("52494646") && header.endsWith("57454250") && magic.length == 12) return "webp";
        throw problem(400, "INVALID_ARGUMENT");
    }
}
