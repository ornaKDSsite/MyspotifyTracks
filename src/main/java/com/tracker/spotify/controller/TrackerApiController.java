package com.tracker.spotify.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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

    private static final long CURRENT_PLAYING_CACHE_MS = 25_000L;
    private static final long RECENTLY_PLAYED_CACHE_MS = 600_000L;
    private static final long DEFAULT_429_BACKOFF_SEC = 30L;
    private static final long QUOTA_EXCEEDED_MIN_BACKOFF_SEC = 3_600L;
    private static final long MAX_429_BACKOFF_SEC = 21_600L;

    private static final Map<String, SessionState> SESSIONS = new ConcurrentHashMap<>();
    private static final Map<String, List<String>> ARTIST_GENRE_CACHE = new ConcurrentHashMap<>();
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build();

    private static final AtomicLong GLOBAL_RATE_LIMITED_UNTIL_MS = new AtomicLong(0L);
    private static volatile String lastSpotifyErrorSummary = "";
    private static volatile boolean lastWasQuotaExceeded = false;

    private static class SessionState {
        volatile String clientId = "";
        volatile String accessToken = "";
        volatile String refreshToken = "";
        volatile boolean connected = false;
        volatile boolean stopped = false;
        volatile int volume = 50;
        volatile String lastTrackId = "";
        volatile String status = "Click CONNECT to authorize Spotify.";
        final Deque<Map<String, Object>> history = new ArrayDeque<>();

        volatile long rateLimitedUntilMs = 0L;
        volatile long lastRetryAfterSec = 0L;
        volatile String lastErrorBody = "";
        volatile boolean quotaExceeded = false;

        volatile long lastCurrentlyPlayingFetchMs = 0L;
        volatile Map<String, Object> cachedNowPlayingFields = null;

        volatile long lastRecentlyPlayedFetchMs = 0L;
    }

    public static void storeTokenForSession(String sessionId, String accessToken) {
        storeTokenForSession(sessionId, accessToken, "");
    }

    public static void storeTokenForSession(String sessionId, String accessToken, String refreshToken) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = SESSIONS.computeIfAbsent(key, k -> new SessionState());
        if (accessToken != null && !accessToken.isBlank()) {
            st.accessToken = accessToken;
            st.connected = true;
        }
        if (refreshToken != null && !refreshToken.isBlank()) {
            st.refreshToken = refreshToken;
        }
        st.stopped = false;
        st.status = st.connected ? "Connected to Spotify." : "Awaiting token.";
    }

    private SessionState resolveSession(String sessionId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = SESSIONS.get(key);
        if (st == null || st.accessToken == null || st.accessToken.isBlank()) {
            SessionState fallback = SESSIONS.get("default");
            if (fallback != null && fallback.accessToken != null && !fallback.accessToken.isBlank()) {
                return fallback;
            }
        }
        return SESSIONS.computeIfAbsent(key, k -> new SessionState());
    }

    private long effectiveCooldownUntilMs(SessionState st, long nowMs) {
        long sessionUntil = st.rateLimitedUntilMs;
        if (sessionUntil > 0L && nowMs >= sessionUntil) {
            st.rateLimitedUntilMs = 0L;
            st.quotaExceeded = false;
            sessionUntil = 0L;
        }

        long globalUntil = GLOBAL_RATE_LIMITED_UNTIL_MS.get();
        if (globalUntil > 0L && nowMs >= globalUntil) {
            if (GLOBAL_RATE_LIMITED_UNTIL_MS.compareAndSet(globalUntil, 0L)) {
                lastWasQuotaExceeded = false;
            }
            globalUntil = 0L;
        }

        return Math.max(sessionUntil, globalUntil);
    }

    private boolean isQuotaExceededBody(String body) {
        if (body == null || body.isBlank()) return false;
        return body.toUpperCase(Locale.ROOT).contains("QUOTA_EXCEEDED");
    }

    private long parseRetryAfterSeconds(HttpResponse<?> resp, boolean quotaExceeded) {
        String raw = resp.headers().firstValue("Retry-After").orElse("").trim();
        long parsed = DEFAULT_429_BACKOFF_SEC;
        boolean hasParsed = false;
        if (!raw.isEmpty()) {
            try {
                parsed = Long.parseLong(raw);
                hasParsed = true;
            } catch (NumberFormatException ignored) {
                try {
                    ZonedDateTime target = ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME);
                    parsed = Duration.between(Instant.now(), target.toInstant()).getSeconds();
                    hasParsed = true;
                } catch (Exception ignored2) {
                }
            }
        }
        if (!hasParsed) {
            parsed = quotaExceeded ? QUOTA_EXCEEDED_MIN_BACKOFF_SEC : DEFAULT_429_BACKOFF_SEC;
        }
        if (quotaExceeded) {
            parsed = Math.max(QUOTA_EXCEEDED_MIN_BACKOFF_SEC, parsed);
        }
        return Math.max(1L, Math.min(MAX_429_BACKOFF_SEC, parsed));
    }

    private void recordRateLimit(SessionState st, String endpoint, HttpResponse<String> resp) {
        String body = resp.body() == null ? "" : resp.body().trim();
        boolean quotaExceeded = isQuotaExceededBody(body);
        long retrySec = parseRetryAfterSeconds(resp, quotaExceeded);
        long nowMs = System.currentTimeMillis();
        long untilMs = nowMs + retrySec * 1_000L;

        String clippedBody = body.length() > 600 ? body.substring(0, 600) + "..." : body;
        String retryHeader = resp.headers().firstValue("Retry-After").orElse("<none>");

        if (st != null) {
            st.lastRetryAfterSec = retrySec;
            st.lastErrorBody = clippedBody;
            st.quotaExceeded = quotaExceeded;
            st.rateLimitedUntilMs = Math.max(st.rateLimitedUntilMs, untilMs);
        }
        GLOBAL_RATE_LIMITED_UNTIL_MS.accumulateAndGet(untilMs, Math::max);
        lastWasQuotaExceeded = quotaExceeded;
        lastSpotifyErrorSummary = "HTTP 429 on " + endpoint
            + (quotaExceeded ? " [QUOTA_EXCEEDED]" : "")
            + " (Retry-After=" + retryHeader + ", backoff=" + retrySec + "s)";

        System.err.println("[SPOTIFY-429] endpoint=" + endpoint
            + " status=" + resp.statusCode()
            + " quotaExceeded=" + quotaExceeded
            + " retryAfterHeader=" + retryHeader
            + " backoffSec=" + retrySec
            + " body=" + clippedBody);
    }

    @GetMapping("/state")
    public ResponseEntity<Map<String, Object>> getState(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = resolveSession(key);
        long nowMs = System.currentTimeMillis();
        long cooldownUntil = effectiveCooldownUntilMs(st, nowMs);
        boolean cooldownActive = nowMs < cooldownUntil;

        if (!st.stopped && st.accessToken != null && !st.accessToken.isBlank()) {
            boolean historyEmpty;
            synchronized (st.history) {
                historyEmpty = st.history.isEmpty();
            }
            boolean recentlyPlayedStale = (nowMs - st.lastRecentlyPlayedFetchMs) > RECENTLY_PLAYED_CACHE_MS;
            if (!cooldownActive && (historyEmpty || recentlyPlayedStale)) {
                List<Map<String, Object>> fetched = fetchRecentlyPlayedFromSpotify(st, st.accessToken);
                if (!fetched.isEmpty()) {
                    synchronized (st.history) {
                        st.history.clear();
                        for (Map<String, Object> item : fetched) {
                            st.history.addLast(item);
                        }
                    }
                }
            }
        }

        List<Map<String, Object>> recentList;
        synchronized (st.history) {
            recentList = new ArrayList<>(st.history);
        }

        Set<String> uniqueArtists = new HashSet<>();
        Map<String, Integer> artistCounts = new LinkedHashMap<>();
        Map<String, Integer> genreCounts = new LinkedHashMap<>();
        for (Map<String, Object> row : recentList) {
            String artist = String.valueOf(row.getOrDefault("artist", "")).trim();
            if (!artist.isEmpty()) {
                uniqueArtists.add(artist);
                artistCounts.merge(artist, 1, Integer::sum);
            }
            Object rawGenres = row.get("genres");
            if (rawGenres instanceof List<?> gList) {
                for (Object g : gList) {
                    String gn = String.valueOf(g).trim();
                    if (!gn.isEmpty()) {
                        genreCounts.merge(gn, 1, Integer::sum);
                    }
                }
            }
        }

        List<Map<String, Object>> topArtists = new ArrayList<>();
        artistCounts.entrySet().stream()
            .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
            .limit(6)
            .forEach(e -> topArtists.add(Map.of("name", e.getKey(), "count", e.getValue())));

        List<Map<String, Object>> genres = new ArrayList<>();
        genreCounts.entrySet().stream()
            .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
            .limit(6)
            .forEach(e -> genres.add(Map.of("name", e.getKey(), "count", e.getValue())));

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("total", recentList.size());
        stats.put("artists", uniqueArtists.size());
        stats.put("avgMinutes", "—");
        stats.put("days", recentList.isEmpty() ? 0 : 1);

        long remainingSec = cooldownActive ? Math.max(1L, (cooldownUntil - nowMs + 999L) / 1_000L) : 0L;
        boolean quotaExceeded = cooldownActive && (st.quotaExceeded || lastWasQuotaExceeded);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("sessionId", key);
        body.put("clientId", st.clientId);
        body.put("connected", st.connected);
        body.put("volume", st.volume);
        body.put("progressPct", 0);
        body.put("redirectUri", DEFAULT_REDIRECT_URI);
        body.put("stats", stats);
        body.put("genres", genres);
        body.put("recent", recentList);
        body.put("topArtists", topArtists);
        body.put("rateLimited", cooldownActive);
        body.put("quotaExceeded", quotaExceeded);
        body.put("retryAfterSeconds", remainingSec);
        body.put("lastSpotifyError", cooldownActive
            ? (st.lastErrorBody.isEmpty() ? lastSpotifyErrorSummary : st.lastErrorBody)
            : "");
        body.put("timestamp", Instant.now().toString());

        if (st.stopped) {
            body.put("state", "STOPPED");
            body.put("playing", false);
            body.put("status", "Tracking stopped.");
            return ResponseEntity.ok(body);
        }

        if (st.accessToken != null && !st.accessToken.isBlank()) {
            populateCurrentlyPlaying(st, body, nowMs, cooldownUntil, quotaExceeded);
        } else {
            body.put("state", "READY");
            body.put("playing", false);
            body.put("status", st.status);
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
        SessionState st = resolveSession(key);
        int volume = st.volume;
        if (payload != null && payload.get("volume") != null) {
            try {
                volume = Math.max(0, Math.min(100, Integer.parseInt(String.valueOf(payload.get("volume")))));
            } catch (NumberFormatException ignored) {
            }
        }
        st.volume = volume;

        boolean spotifySynced = false;
        String spotifyError = "";
        long nowMs = System.currentTimeMillis();
        if (st.accessToken != null && !st.accessToken.isBlank()
                && nowMs >= effectiveCooldownUntilMs(st, nowMs)) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.spotify.com/v1/me/player/volume?volume_percent=" + volume))
                    .header("Authorization", "Bearer " + st.accessToken)
                    .PUT(HttpRequest.BodyPublishers.noBody())
                    .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    spotifySynced = true;
                } else if (resp.statusCode() == 429) {
                    recordRateLimit(st, "/v1/me/player/volume", resp);
                    spotifyError = "HTTP 429 (Retry-After " + st.lastRetryAfterSec + "s)";
                } else {
                    spotifyError = "HTTP " + resp.statusCode();
                }
            } catch (Exception ex) {
                spotifyError = ex.getMessage();
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("volume", volume);
        out.put("spotifySynced", spotifySynced);
        if (!spotifyError.isEmpty()) {
            out.put("spotifyError", spotifyError);
        }
        return ResponseEntity.ok(out);
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopTracker(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SessionState st = resolveSession(key);
        st.stopped = true;
        st.status = "Tracking stopped.";
        return ResponseEntity.ok(Map.of("state", "STOPPED", "playing", false, "sessionId", key));
    }

    @PostMapping("/reset")
    public ResponseEntity<Map<String, Object>> resetSession(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        String key = (sessionId != null && !sessionId.isBlank()) ? sessionId : "default";
        SESSIONS.remove(key);
        SESSIONS.remove("default");
        return ResponseEntity.ok(Map.of("state", "READY", "playing", false, "connected", false, "sessionId", key));
    }

    @GetMapping("/history")
    public ResponseEntity<Map<String, Object>> getHistory(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId,
            @RequestParam(value = "offset", defaultValue = "0") int offset,
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "scope", defaultValue = "mine") String scope,
            @RequestParam(value = "q", defaultValue = "") String query) {
        SessionState st = resolveSession(sessionId);
        List<Map<String, Object>> all;
        if ("all".equalsIgnoreCase(scope)) {
            all = new ArrayList<>();
            for (SessionState s : SESSIONS.values()) {
                synchronized (s.history) {
                    all.addAll(s.history);
                }
            }
        } else {
            synchronized (st.history) {
                all = new ArrayList<>(st.history);
            }
        }
        long nowMs = System.currentTimeMillis();
        boolean recentlyPlayedStale = (nowMs - st.lastRecentlyPlayedFetchMs) > RECENTLY_PLAYED_CACHE_MS;
        if (all.isEmpty() && recentlyPlayedStale && st.accessToken != null && !st.accessToken.isBlank()
                && nowMs >= effectiveCooldownUntilMs(st, nowMs)) {
            all = fetchRecentlyPlayedFromSpotify(st, st.accessToken);
            synchronized (st.history) {
                if (st.history.isEmpty()) {
                    for (Map<String, Object> item : all) {
                        st.history.addLast(item);
                    }
                }
            }
        }
        if (query != null && !query.isBlank()) {
            String needle = query.trim().toLowerCase(Locale.ROOT);
            List<Map<String, Object>> filtered = new ArrayList<>();
            for (Map<String, Object> row : all) {
                String t = String.valueOf(row.getOrDefault("track", "")).toLowerCase(Locale.ROOT);
                String a = String.valueOf(row.getOrDefault("artist", "")).toLowerCase(Locale.ROOT);
                String al = String.valueOf(row.getOrDefault("album", "")).toLowerCase(Locale.ROOT);
                if (t.contains(needle) || a.contains(needle) || al.contains(needle)) {
                    filtered.add(row);
                }
            }
            all = filtered;
        }
        int from = Math.min(Math.max(0, offset), all.size());
        int to = Math.min(from + Math.max(1, limit), all.size());
        List<Map<String, Object>> page = all.subList(from, to);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", page);
        body.put("total", all.size());
        body.put("offset", offset);
        body.put("limit", limit);
        return ResponseEntity.ok(body);
    }

    @GetMapping(value = "/history.csv", produces = "text/csv")
    public ResponseEntity<String> exportHistoryCsv(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionId) {
        SessionState st = resolveSession(sessionId);
        List<Map<String, Object>> all;
        synchronized (st.history) {
            all = new ArrayList<>(st.history);
        }
        long nowMs = System.currentTimeMillis();
        boolean recentlyPlayedStale = (nowMs - st.lastRecentlyPlayedFetchMs) > RECENTLY_PLAYED_CACHE_MS;
        if (all.isEmpty() && recentlyPlayedStale && st.accessToken != null && !st.accessToken.isBlank()
                && nowMs >= effectiveCooldownUntilMs(st, nowMs)) {
            all = fetchRecentlyPlayedFromSpotify(st, st.accessToken);
        }
        StringBuilder sb = new StringBuilder("Track,Artist,Album,Played At,Duration,URL\n");
        for (Map<String, Object> r : all) {
            sb.append(csvCell(r.get("track"))).append(',')
              .append(csvCell(r.get("artist"))).append(',')
              .append(csvCell(r.get("album"))).append(',')
              .append(csvCell(r.get("playedAt"))).append(',')
              .append(csvCell(r.get("duration"))).append(',')
              .append(csvCell(r.get("url"))).append('\n');
        }
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"spotify-history.csv\"")
            .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
            .body(sb.toString());
    }

    private String csvCell(Object v) {
        String s = v == null ? "" : String.valueOf(v);
        return "\"" + s.replace("\"", "\"\"") + "\"";
    }

    private String formatDuration(long ms) {
        if (ms <= 0) return "";
        long totalSec = ms / 1000;
        return (totalSec / 60) + ":" + String.format(Locale.ROOT, "%02d", totalSec % 60);
    }

    private List<String> lookupGenresForArtist(SessionState st, String artistId, String artistName, String accessToken) {
        String cacheKey = (artistId != null && !artistId.isBlank())
            ? "sp:" + artistId
            : "it:" + (artistName == null ? "" : artistName.toLowerCase(Locale.ROOT));
        List<String> cached = ARTIST_GENRE_CACHE.get(cacheKey);
        if (cached != null) return cached;

        long nowMs = System.currentTimeMillis();
        if (artistId != null && !artistId.isBlank() && accessToken != null && !accessToken.isBlank()
                && nowMs >= effectiveCooldownUntilMs(st, nowMs)) {
            try {
                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.spotify.com/v1/artists/" + urlEncode(artistId)))
                    .header("Authorization", "Bearer " + accessToken)
                    .GET()
                    .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() == 429) {
                    recordRateLimit(st, "/v1/artists/" + artistId, resp);
                } else if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    JsonNode gNode = MAPPER.readTree(resp.body()).path("genres");
                    if (gNode.isArray() && gNode.size() > 0) {
                        List<String> out = new ArrayList<>();
                        for (int i = 0; i < Math.min(3, gNode.size()); i++) {
                            String g = gNode.get(i).asText("").trim();
                            if (!g.isEmpty()) out.add(g);
                        }
                        if (!out.isEmpty()) {
                            ARTIST_GENRE_CACHE.put(cacheKey, out);
                            return out;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        if (artistName != null && !artistName.isBlank()) {
            try {
                String url = "https://itunes.apple.com/search?entity=musicArtist&limit=1&term=" + urlEncode(artistName);
                HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET()
                    .build();
                HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
                if (resp.statusCode() >= 200 && resp.statusCode() < 300) {
                    JsonNode results = MAPPER.readTree(resp.body()).path("results");
                    if (results.isArray() && results.size() > 0) {
                        String genre = results.get(0).path("primaryGenreName").asText("").trim();
                        if (!genre.isEmpty()) {
                            List<String> out = List.of(genre);
                            ARTIST_GENRE_CACHE.put(cacheKey, out);
                            return out;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        ARTIST_GENRE_CACHE.put(cacheKey, List.of());
        return List.of();
    }

    private List<Map<String, Object>> fetchRecentlyPlayedFromSpotify(SessionState st, String accessToken) {
        st.lastRecentlyPlayedFetchMs = System.currentTimeMillis();
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://api.spotify.com/v1/me/player/recently-played?limit=50"))
                .header("Authorization", "Bearer " + accessToken)
                .GET()
                .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 429) {
                recordRateLimit(st, "/v1/me/player/recently-played", resp);
                return List.of();
            }
            if (resp.statusCode() >= 400) {
                System.err.println("[SPOTIFY-ERR] recently-played status=" + resp.statusCode() + " body=" + resp.body());
                return List.of();
            }
            JsonNode items = MAPPER.readTree(resp.body()).path("items");
            List<Map<String, Object>> out = new ArrayList<>();
            if (items.isArray()) {
                for (JsonNode entry : items) {
                    JsonNode track = entry.path("track");
                    JsonNode artists = track.path("artists");
                    String artistId = artists.isArray() && artists.size() > 0 ? artists.get(0).path("id").asText("") : "";
                    String artistName = artists.isArray() && artists.size() > 0
                        ? artists.get(0).path("name").asText("Unknown artist")
                        : "Unknown artist";
                    List<String> genres = lookupGenresForArtist(st, artistId, artistName, accessToken);

                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("track", track.path("name").asText("Unknown track"));
                    row.put("artist", artistName);
                    row.put("album", track.path("album").path("name").asText(""));
                    row.put("albumArt", track.path("album").path("images").isArray() && track.path("album").path("images").size() > 0
                        ? track.path("album").path("images").get(0).path("url").asText("")
                        : "");
                    row.put("playedAt", entry.path("played_at").asText(""));
                    row.put("duration", formatDuration(track.path("duration_ms").asLong(0)));
                    row.put("url", track.path("external_urls").path("spotify").asText(""));
                    row.put("genres", genres);
                    out.add(row);
                }
            }
            return out;
        } catch (Exception ex) {
            return List.of();
        }
    }

    private void applyCachedNowPlaying(SessionState st, Map<String, Object> body, long remainingSec, boolean quotaExceeded) {
        Map<String, Object> cached = st.cachedNowPlayingFields;
        if (cached != null) {
            body.putAll(cached);
        }
        body.put("state", "RATE_LIMITED");
        body.put("rateLimited", true);
        body.put("quotaExceeded", quotaExceeded);
        body.put("retryAfterSeconds", remainingSec);
        body.put("status", quotaExceeded
            ? "Spotify daily quota exceeded — paused for " + remainingSec + "s (cached view)."
            : "Spotify rate limit active — retrying in " + remainingSec + "s (cached view).");
    }

    private void populateCurrentlyPlaying(SessionState st, Map<String, Object> body, long nowMs, long cooldownUntilMs, boolean quotaExceeded) {
        if (nowMs < cooldownUntilMs) {
            long remainingSec = Math.max(1L, (cooldownUntilMs - nowMs + 999L) / 1_000L);
            applyCachedNowPlaying(st, body, remainingSec, quotaExceeded);
            return;
        }
        if (st.cachedNowPlayingFields != null && (nowMs - st.lastCurrentlyPlayingFetchMs) < CURRENT_PLAYING_CACHE_MS) {
            body.putAll(st.cachedNowPlayingFields);
            return;
        }

        st.lastCurrentlyPlayingFetchMs = nowMs;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create("https://api.spotify.com/v1/me/player/currently-playing"))
                .header("Authorization", "Bearer " + st.accessToken)
                .GET()
                .build();
            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 204 || resp.body() == null || resp.body().isBlank()) {
                Map<String, Object> snapshot = new LinkedHashMap<>();
                snapshot.put("state", "CONNECTED");
                snapshot.put("playing", false);
                snapshot.put("status", "Connected to Spotify. No active track playing right now.");
                st.cachedNowPlayingFields = snapshot;
                body.putAll(snapshot);
                return;
            }
            if (resp.statusCode() == 429) {
                recordRateLimit(st, "/v1/me/player/currently-playing", resp);
                long afterMs = System.currentTimeMillis();
                long remainingSec = Math.max(1L, (effectiveCooldownUntilMs(st, afterMs) - afterMs + 999L) / 1_000L);
                applyCachedNowPlaying(st, body, remainingSec, st.quotaExceeded);
                return;
            }
            if (resp.statusCode() >= 400) {
                System.err.println("[SPOTIFY-ERR] currently-playing status=" + resp.statusCode() + " body=" + resp.body());
                body.put("state", "ERROR");
                body.put("playing", false);
                body.put("status", "Spotify API returned HTTP " + resp.statusCode() + ".");
                return;
            }
            JsonNode root = MAPPER.readTree(resp.body());
            boolean isPlaying = root.path("is_playing").asBoolean(false);
            JsonNode item = root.path("item");
            String trackName = item.path("name").asText("No track detected");
            String trackId = item.path("id").asText("");
            JsonNode artists = item.path("artists");
            String artistId = artists.isArray() && artists.size() > 0 ? artists.get(0).path("id").asText("") : "";
            String artistName = artists.isArray() && artists.size() > 0
                ? artists.get(0).path("name").asText("Unknown artist")
                : "Unknown artist";
            String albumName = item.path("album").path("name").asText("");
            String albumArt = item.path("album").path("images").isArray() && item.path("album").path("images").size() > 0
                ? item.path("album").path("images").get(0).path("url").asText("")
                : "";
            String trackUrl = item.path("external_urls").path("spotify").asText("");
            long progressMs = root.path("progress_ms").asLong(0);
            long durationMs = item.path("duration_ms").asLong(0);
            int pct = durationMs > 0 ? (int) Math.min(100, (progressMs * 100) / durationMs) : 0;

            JsonNode deviceVol = root.path("device").path("volume_percent");
            if (deviceVol.isNumber()) {
                st.volume = deviceVol.asInt(st.volume);
            }

            List<String> genres = lookupGenresForArtist(st, artistId, artistName, st.accessToken);

            if (!trackId.isBlank() && !trackId.equals(st.lastTrackId)) {
                st.lastTrackId = trackId;
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("track", trackName);
                entry.put("artist", artistName);
                entry.put("album", albumName);
                entry.put("albumArt", albumArt);
                entry.put("playedAt", Instant.now().toString());
                entry.put("duration", formatDuration(durationMs));
                entry.put("url", trackUrl);
                entry.put("genres", genres);
                synchronized (st.history) {
                    st.history.addFirst(entry);
                    while (st.history.size() > 200) {
                        st.history.removeLast();
                    }
                }
            }

            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("state", isPlaying ? "LIVE" : "PAUSED");
            snapshot.put("playing", isPlaying);
            snapshot.put("track", trackName);
            snapshot.put("trackId", trackId);
            snapshot.put("artist", artistName);
            snapshot.put("album", albumName);
            snapshot.put("albumArt", albumArt);
            snapshot.put("volume", st.volume);
            snapshot.put("progressPct", pct);
            snapshot.put("genres", genres.stream().map(g -> Map.of("name", g, "count", 1)).toList());
            snapshot.put("status", isPlaying ? "Playing on Spotify" : "Paused on Spotify");
            st.cachedNowPlayingFields = snapshot;
            body.putAll(snapshot);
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
