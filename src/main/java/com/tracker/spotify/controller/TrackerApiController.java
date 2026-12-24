package com.tracker.spotify.controller;

import com.tracker.spotify.entity.TrackCapture;
import com.tracker.spotify.repository.TrackCaptureRepository;
import com.tracker.spotify.service.AnalyticsService;
import com.tracker.spotify.service.SpotifyAuthService;
import com.tracker.spotify.service.SpotifyPollingService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;
import java.time.Duration;
import java.util.*;

@RestController
public class TrackerApiController {

    private static final String SESSION_COOKIE = "SPOTIFY_TRACKER_UID";

    private final SpotifyAuthService authService;
    private final SpotifyPollingService pollingService;
    private final AnalyticsService analyticsService;
    private final TrackCaptureRepository captureRepo;
    private final ApplicationContext context;

    public TrackerApiController(SpotifyAuthService authService,
                                SpotifyPollingService pollingService,
                                AnalyticsService analyticsService,
                                TrackCaptureRepository captureRepo,
                                ApplicationContext context) {
        this.authService = authService;
        this.pollingService = pollingService;
        this.analyticsService = analyticsService;
        this.captureRepo = captureRepo;
        this.context = context;
    }

    private String resolveUserSessionId(HttpServletRequest req, HttpServletResponse res, String headerUid) {
        if (headerUid != null && !headerUid.isBlank()) {
            return headerUid.trim();
        }
        if (req.getCookies() != null) {
            for (Cookie c : req.getCookies()) {
                if (SESSION_COOKIE.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                    return c.getValue().trim();
                }
            }
        }
        String created = "usr_" + UUID.randomUUID().toString().replace("-", "");
        ResponseCookie cookie = ResponseCookie.from(SESSION_COOKIE, created)
                .path("/")
                .maxAge(Duration.ofDays(30))
                .sameSite("Lax")
                .build();
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        return created;
    }

    @GetMapping("/api/status")
    public Map<String, Object> status(HttpServletRequest req, HttpServletResponse res,
                                      @RequestHeader(value = "X-User-Session", required = false) String headerUid) {
        String uid = resolveUserSessionId(req, res, headerUid);
        return pollingService.getStatusSnapshot(uid);
    }

    @GetMapping("/api/dashboard")
    public Map<String, Object> dashboard(HttpServletRequest req, HttpServletResponse res,
                                         @RequestHeader(value = "X-User-Session", required = false) String headerUid) {
        String uid = resolveUserSessionId(req, res, headerUid);
        return analyticsService.buildDashboardStats(uid);
    }

    @GetMapping("/api/settings")
    public Map<String, Object> getSettings(HttpServletRequest req) {
        String dynamicCallback = ServletUriComponentsBuilder.fromRequest(req)
                .replacePath("/callback")
                .replaceQuery(null)
                .build()
                .toUriString();
        return Map.of(
                "client_id", authService.getClientId(),
                "redirect_uri", authService.resolveRedirectUri(dynamicCallback),
                "folder", "Multi-User Cloud DB"
        );
    }

    @PostMapping("/api/settings")
    public Map<String, Object> saveSettings(@RequestBody Map<String, String> body) {
        authService.saveClientId(body.get("client_id"));
        return Map.of("ok", true);
    }

    @PostMapping("/api/connect")
    public Map<String, Object> connect(HttpServletRequest req, HttpServletResponse res,
                                       @RequestHeader(value = "X-User-Session", required = false) String headerUid) {
        String uid = resolveUserSessionId(req, res, headerUid);
        String dynamicCallback = ServletUriComponentsBuilder.fromRequest(req)
                .replacePath("/callback")
                .replaceQuery(null)
                .build()
                .toUriString();
        return Map.of("auth_url", authService.createAuthorizationUrl(uid, dynamicCallback));
    }

    @GetMapping("/callback")
    public ResponseEntity<Void> callback(@RequestParam(required = false) String code,
                                         @RequestParam(required = false) String state,
                                         HttpServletResponse res) {
        if (code != null && !code.isBlank() && state != null && !state.isBlank()) {
            String uid = authService.exchangeCodeForToken(code, state);
            ResponseCookie cookie = ResponseCookie.from(SESSION_COOKIE, uid)
                    .path("/")
                    .maxAge(Duration.ofDays(30))
                    .sameSite("Lax")
                    .build();
            res.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
        }
        return ResponseEntity.status(302).location(URI.create("/")).build();
    }

    @PostMapping("/api/volume")
    public Map<String, Object> setVolume(@RequestBody Map<String, Object> body,
                                         HttpServletRequest req, HttpServletResponse res,
                                         @RequestHeader(value = "X-User-Session", required = false) String headerUid) {
        String uid = resolveUserSessionId(req, res, headerUid);
        int vol = ((Number) body.getOrDefault("volume", 50)).intValue();
        int updated = pollingService.setVolume(uid, vol);
        return Map.of("volume_percent", updated);
    }

    @GetMapping("/api/history")
    public Map<String, Object> history(@RequestParam(defaultValue = "50") int limit,
                                       @RequestParam(defaultValue = "0") int offset,
                                       @RequestParam(defaultValue = "") String q,
                                       @RequestParam(defaultValue = "mine") String scope,
                                       HttpServletRequest req, HttpServletResponse res,
                                       @RequestHeader(value = "X-User-Session", required = false) String headerUid) {
        String uid = resolveUserSessionId(req, res, headerUid);
        String filterUid = "all".equalsIgnoreCase(scope) ? "" : uid;
        int page = Math.max(0, offset / Math.max(1, limit));
        Page<TrackCapture> results = captureRepo.searchUserHistory(filterUid, q.trim(), PageRequest.of(page, limit));

        List<Map<String, Object>> tracks = results.getContent().stream().map(t -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("listener", t.getListenerName() != null && !t.getListenerName().isBlank() ? t.getListenerName() : "Listener");
            m.put("track", t.getTrack());
            m.put("artist", t.getArtist());
            m.put("album", t.getAlbum());
            m.put("image", t.getImage());
            m.put("spotify_url", t.getSpotifyUrl());
            m.put("duration_ms", t.getDurationMs());
            m.put("captured_at", t.getCapturedAt().toString());
            m.put("genres", t.getGenres());
            return m;
        }).toList();

        return Map.of("total", results.getTotalElements(), "tracks", tracks);
    }

    @GetMapping(value = "/api/history.csv", produces = "text/csv")
    public ResponseEntity<String> exportCsv(HttpServletRequest req, HttpServletResponse res,
                                            @RequestHeader(value = "X-User-Session", required = false) String headerUid) {
        String uid = resolveUserSessionId(req, res, headerUid);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"spotify-history.csv\"")
                .contentType(MediaType.parseMediaType("text/csv"))
                .body(analyticsService.exportHistoryCsv(uid));
    }

    @PostMapping("/api/reset")
    public Map<String, Object> reset(HttpServletRequest req, HttpServletResponse res,
                                     @RequestHeader(value = "X-User-Session", required = false) String headerUid) {
        String uid = resolveUserSessionId(req, res, headerUid);
        pollingService.resetUserState(uid);
        return Map.of("ok", true);
    }

    @PostMapping("/api/exit")
    public Map<String, Object> exit() {
        new Thread(() -> {
            try { Thread.sleep(400); } catch (InterruptedException ignored) {}
            SpringApplication.exit(context, () -> 0);
            System.exit(0);
        }).start();
        return Map.of("ok", true);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> handleError(Exception ex) {
        return ResponseEntity.badRequest().body(Map.of("error", ex.getMessage() != null ? ex.getMessage() : "Error"));
    }
}
