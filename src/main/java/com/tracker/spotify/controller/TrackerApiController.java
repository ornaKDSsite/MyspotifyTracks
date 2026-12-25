package com.tracker.spotify.controller;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
@CrossOrigin(origins = "*")
public class TrackerApiController {

    private static final String DEFAULT_REDIRECT_URI =
        "https://myspotifytracks-production-bd12062b.up.railway.app/callback";

    private static final Map<String, String> ACCESS_TOKENS = new ConcurrentHashMap<>();

    static void storeTokenForSession(String sessionId, String accessToken) {
        ACCESS_TOKENS.put(sessionId, accessToken);
    }

    @GetMapping("/state")
    public ResponseEntity<Map<String, Object>> getState(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", 0);
        stats.put("artists", 0);
        stats.put("avgMinutes", "—");
        stats.put("days", 0);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("state", "READY");
        body.put("status", "Backend /api/state online. Click CONNECT to authorize Spotify.");
        body.put("sessionId", sessionId != null ? sessionId : "default");
        body.put("playing", false);
        body.put("volume", 50);
        body.put("progressPct", 0);
        body.put("redirectUri", DEFAULT_REDIRECT_URI);
        body.put("stats", stats);
        body.put("genres", Collections.emptyList());
        body.put("recent", Collections.emptyList());
        body.put("topArtists", Collections.emptyList());
        body.put("timestamp", Instant.now().toString());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/connect")
    public ResponseEntity<Map<String, Object>> connectPost(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody(required = false) Map<String, Object> payload) {
        String clientId = payload != null && payload.get("clientId") != null
            ? String.valueOf(payload.get("clientId")).trim()
            : "";
        return buildConnectResponse(sessionId, clientId);
    }

    @GetMapping("/connect")
    public ResponseEntity<Map<String, Object>> connectGet(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestParam(value = "clientId", required = false, defaultValue = "") String clientId) {
        return buildConnectResponse(sessionId, clientId.trim());
    }

    @PostMapping("/settings")
    public ResponseEntity<Map<String, Object>> saveSettings(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody(required = false) Map<String, Object> payload) {
        String clientId = payload != null && payload.get("clientId") != null
            ? String.valueOf(payload.get("clientId")).trim()
            : "";
        if (clientId.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Client ID is required."));
        }
        return ResponseEntity.ok(Map.of(
            "saved", true,
            "sessionId", sessionId != null ? sessionId : "default",
            "clientId", clientId
        ));
    }

    @PostMapping("/volume")
    public ResponseEntity<Map<String, Object>> setVolume(
            @RequestBody(required = false) Map<String, Object> payload) {
        int volume = 50;
        if (payload != null && payload.get("volume") != null) {
            try {
                volume = Math.max(0, Math.min(100, Integer.parseInt(String.valueOf(payload.get("volume")))));
            } catch (NumberFormatException ignored) {
            }
        }
        return ResponseEntity.ok(Map.of("volume", volume));
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopTracker() {
        return ResponseEntity.ok(Map.of("state", "STOPPED", "playing", false));
    }

    @PostMapping("/reset")
    public ResponseEntity<Map<String, Object>> resetSession() {
        return ResponseEntity.ok(Map.of("state", "READY", "playing", false));
    }

    @GetMapping("/history")
    public ResponseEntity<Map<String, Object>> getHistory(
            @RequestParam(value = "offset", defaultValue = "0") int offset,
            @RequestParam(value = "limit", defaultValue = "50") int limit) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", List.of());
        body.put("total", 0);
        body.put("offset", offset);
        body.put("limit", limit);
        return ResponseEntity.ok(body);
    }

    private ResponseEntity<Map<String, Object>> buildConnectResponse(String sessionId, String clientId) {
        if (clientId.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", "Enter your Spotify Client ID in Settings first."));
        }
        String state = sessionId != null && !sessionId.isBlank() ? sessionId : "default";
        String scopes = "user-read-currently-playing user-read-playback-state user-modify-playback-state user-read-recently-played user-read-private user-read-email";
        String authUrl = "https://accounts.spotify.com/authorize"
            + "?response_type=code"
            + "&client_id=" + urlEncode(clientId)
            + "&scope=" + urlEncode(scopes)
            + "&redirect_uri=" + urlEncode(DEFAULT_REDIRECT_URI)
            + "&state=" + urlEncode(state);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("auth_url", authUrl);
        body.put("authUrl", authUrl);
        return ResponseEntity.ok(body);
    }

    private String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8);
    }
}
