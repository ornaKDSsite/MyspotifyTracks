package com.tracker.spotify.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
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

    private static final Map<String, SessionState> SESSIONS = new ConcurrentHashMap<>();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private static class SessionState {
        volatile String clientId = "";
        volatile String accessToken = "";
        volatile boolean connected = false;
        volatile boolean stopped = false;
        volatile int volume = 50;
        volatile String status = "Backend /api/state online. Click CONNECT to authorize Spotify.";
    }

    public static void storeTokenForSession(String sessionId, String accessToken) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = SESSIONS.computeIfAbsent(key, k -> new SessionState());
        st.accessToken = accessToken != null ? accessToken : "";
        st.connected = !st.accessToken.isBlank();
        st.stopped = false;
        st.status = st.connected ? "Connected to Spotify. Fetching playback..." : "Connected (awaiting token).";
    }

    @GetMapping("/state")
    public ResponseEntity<Map<String, Object>> getState(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = SESSIONS.computeIfAbsent(key, k -> new SessionState());

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", 0);
        stats.put("artists", 0);
        stats.put("avgMinutes", "—");
        stats.put("days", 0);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", key);
        body.put("clientId", st.clientId);
        body.put("connected", st.connected);
        body.put("volume", st.volume);
        body.put("progressPct", 0);
        body.put("redirectUri", DEFAULT_REDIRECT_URI);
        body.put("stats", stats);
        body.put("genres", Collections.emptyList());
        body.put("recent", Collections.emptyList());
        body.put("topArtists", Collections.emptyList());
        body.put("timestamp", Instant.now().toString());

        if (st.stopped) {
            body.put("state", "STOPPED");
            body.put("playing", false);
            body.put("status", "Tracking stopped by user.");
            return ResponseEntity.ok(body);
        }

        if (st.accessToken != null && !st.accessToken.isBlank()) {
            populateCurrentlyPlaying(st.accessToken, body);
        } else {
            body.put("state", st.connected ? "CONNECTED" : "READY");
            body.put("playing", false);
            body.put("status", st.connected
                ? "Connected, but no access token was exchanged yet. Set SPOTIFY_CLIENT_SECRET on Railway to read currently playing track."
                : st.status);
        }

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
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        String clientId = payload != null && payload.get("clientId") != null
            ? String.valueOf(payload.get("clientId")).trim()
            : "";
        if (clientId.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of("error", "Client ID is required."));
        }
        SessionState st = SESSIONS.computeIfAbsent(key, k -> new SessionState());
        st.clientId = clientId;
        return ResponseEntity.ok(Map.of("saved", true, "sessionId", key, "clientId", clientId));
    }

    @PostMapping("/volume")
    public ResponseEntity<Map<String, Object>> setVolume(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestBody(required = false) Map<String, Object> payload) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = SESSIONS.computeIfAbsent(key, k -> new SessionState());
        int volume = st.volume;
        if (payload != null && payload.get("volume") != null) {
            try {
                volume = Math.max(0, Math.min(100, Integer.parseInt(String.valueOf(payload.get("volume")))));
            } catch (NumberFormatException ignored) {
            }
        }
        st.volume = volume;
        return ResponseEntity.ok(Map.of("volume", volume));
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopTracker(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = SESSIONS.computeIfAbsent(key, k -> new SessionState());
        st.stopped = true;
        st.status = "Tracking stopped.";
        return ResponseEntity.ok(Map.of("state", "STOPPED", "playing", false, "sessionId", key));
    }

    @PostMapping("/reset")
    public ResponseEntity<Map<String, Object>> resetSession(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SESSIONS.remove(key);
        return ResponseEntity.ok(Map.of("state", "READY", "playing", false, "connected", false, "sessionId", key));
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

    private void populateCurrentlyPlaying(String accessToken, Map<String, Object> body) {
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://api.spotify.com/v1/me/player/currently-playing"))
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 204 || resp.body() == null || resp.body().isBlank()) {
                body.put("state", "CONNECTED");
                body.put("playing", false);
                body.put("status", "Connected to Spotify. No active track playing right now.");
                return;
            }
            if (resp.statusCode() >= 400) {
                body.put("state", "ERROR");
                body.put("playing", false);
                body.put("status", "Spotify API returned HTTP " + resp.statusCode() + " (check scopes/token).");
                return;
            }
            JsonNode root = MAPPER.readTree(resp.body());
            boolean isPlaying = root.path("is_playing").asBoolean(false);
            JsonNode item = root.path("item");
            String trackName = item.path("name").asText("No track detected");
            String trackId = item.path("id").asText("");
            String artistName = item.path("artists").isArray() && item.path("artists").size() > 0
                ? item.path("artists").get(0).path("name").asText("Unknown artist")
                : "Unknown artist";
            String albumName = item.path("album").path("name").asText("");
            String albumArt = item.path("album").path("images").isArray() && item.path("album").path("images").size() > 0
                ? item.path("album").path("images").get(0).path("url").asText("")
                : "";
            long progressMs = root.path("progress_ms").asLong(0);
            long durationMs = item.path("duration_ms").asLong(0);
            int pct = durationMs > 0 ? (int) Math.min(100, (progressMs * 100) / durationMs) : 0;

            body.put("state", isPlaying ? "LIVE" : "PAUSED");
            body.put("playing", isPlaying);
            body.put("track", trackName);
            body.put("trackId", trackId);
            body.put("artist", artistName);
            body.put("album", albumName);
            body.put("albumArt", albumArt);
            body.put("progressPct", pct);
            body.put("status", isPlaying ? "Playing on Spotify" : "Paused on Spotify");
        } catch (Exception ex) {
            body.put("state", "ERROR");
            body.put("playing", false);
            body.put("status", "Could not fetch currently playing track: " + ex.getMessage());
        }
    }

    private ResponseEntity<Map<String, Object>> buildConnectResponse(String sessionId, String clientId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = SESSIONS.computeIfAbsent(key, k -> new SessionState());
        if (clientId != null && !clientId.isBlank()) {
            st.clientId = clientId;
        }
        String effectiveClientId = st.clientId;
        if (effectiveClientId == null || effectiveClientId.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("error", "Enter your Spotify Client ID in Settings first."));
        }
        st.stopped = false;
        String scopes = "user-read-currently-playing user-read-playback-state user-modify-playback-state user-read-recently-played user-read-private user-read-email";
        String authUrl = "https://accounts.spotify.com/authorize"
            + "?response_type=code"
            + "&client_id=" + urlEncode(effectiveClientId)
            + "&scope=" + urlEncode(scopes)
            + "&redirect_uri=" + urlEncode(DEFAULT_REDIRECT_URI)
            + "&state=" + urlEncode(key);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("auth_url", authUrl);
        body.put("authUrl", authUrl);
        return ResponseEntity.ok(body);
    }

    private String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
