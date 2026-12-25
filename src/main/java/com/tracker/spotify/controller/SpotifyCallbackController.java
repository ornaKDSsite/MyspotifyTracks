package com.tracker.spotify.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class SpotifyCallbackController {

    private static final String DEFAULT_REDIRECT_URI =
        "https://myspotifytracks-production-bd12062b.up.railway.app/callback";

    private static final Map<String, Map<String, Object>> SESSION_TOKENS = new ConcurrentHashMap<>();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Value("${spotify.client-id:}")
    private String configuredClientId;

    @Value("${spotify.client-secret:}")
    private String configuredClientSecret;

    @GetMapping("/callback")
    public ResponseEntity<String> handleCallback(
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "state", required = false, defaultValue = "default") String state,
            @RequestParam(value = "error", required = false) String error) {

        if (error != null && !error.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.TEXT_HTML)
                .body("<h3>Spotify authorization cancelled</h3><p>" + escapeHtml(error) + "</p><a href='/'>Back to app</a>");
        }

        if (code == null || code.isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.TEXT_HTML)
                .body("<h3>Missing authorization code</h3><a href='/'>Back to app</a>");
        }

        Map<String, Object> record = new LinkedHashMap<>();
        record.put("code", code);
        record.put("state", state);
        record.put("connected", true);

        if (configuredClientId != null && !configuredClientId.isBlank()
                && configuredClientSecret != null && !configuredClientSecret.isBlank()) {
            try {
                Map<String, Object> tokenData = exchangeCodeForToken(code);
                record.putAll(tokenData);
                Object rawBody = tokenData.get("tokenResponse");
                if (rawBody instanceof String jsonStr && !jsonStr.isBlank()) {
                    JsonNode node = MAPPER.readTree(jsonStr);
                    String accessToken = node.path("access_token").asText("");
                    String refreshToken = node.path("refresh_token").asText("");
                    if (!accessToken.isBlank()) {
                        TrackerApiController.storeTokenForSession(state, accessToken, refreshToken);
                        TrackerApiController.storeTokenForSession("default", accessToken, refreshToken);
                    }
                }
            } catch (Exception ex) {
                record.put("tokenExchangeError", ex.getMessage());
            }
        } else {
            record.put("note", "Set SPOTIFY_CLIENT_ID and SPOTIFY_CLIENT_SECRET on Railway.");
        }

        SESSION_TOKENS.put(state, record);
        SESSION_TOKENS.put("default", record);

        String html = "<!doctype html><html><head><meta charset='utf-8'>"
            + "<title>Spotify Connected</title></head>"
            + "<body style='font-family:system-ui;background:#0b1020;color:#eef2ff;padding:32px'>"
            + "<h2>Spotify connected</h2>"
            + "<p>Session: <code>" + escapeHtml(state) + "</code></p>"
            + "<p><a href='/?session=" + URLEncoder.encode(state, StandardCharsets.UTF_8) + "' style='color:#4ade80'>Open Atelier Studio</a></p>"
            + "<script>try{localStorage.setItem('atelier_session_id'," + jsonQuote(state) + ");}catch(e){}</script>"
            + "</body></html>";

        return ResponseEntity.ok()
            .contentType(MediaType.TEXT_HTML)
            .body(html);
    }

    @GetMapping("/api/auth/status")
    public ResponseEntity<Map<String, Object>> authStatus(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        Map<String, Object> record = SESSION_TOKENS.get(key);
        if (record == null) {
            record = SESSION_TOKENS.get("default");
        }
        if (record == null) {
            return ResponseEntity.ok(Map.of("connected", false, "sessionId", key));
        }
        Map<String, Object> safe = new LinkedHashMap<>(record);
        safe.remove("code");
        return ResponseEntity.ok(safe);
    }

    private Map<String, Object> exchangeCodeForToken(String code) throws IOException, InterruptedException {
        String form = "grant_type=authorization_code"
            + "&code=" + URLEncoder.encode(code, StandardCharsets.UTF_8)
            + "&redirect_uri=" + URLEncoder.encode(DEFAULT_REDIRECT_URI, StandardCharsets.UTF_8);

        String basicAuth = Base64.getEncoder().encodeToString(
            (configuredClientId + ":" + configuredClientSecret).getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create("https://accounts.spotify.com/api/token"))
            .header("Authorization", "Basic " + basicAuth)
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build();

        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("tokenHttpStatus", response.statusCode());
        result.put("tokenResponse", response.body());
        return result;
    }

    private String jsonQuote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private String escapeHtml(String input) {
        return input.replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;");
    }
}
