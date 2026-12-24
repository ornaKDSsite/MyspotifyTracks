package com.tracker.spotify.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tracker.spotify.entity.TrackCapture;
import com.tracker.spotify.entity.UserSessionToken;
import com.tracker.spotify.repository.TrackCaptureRepository;
import com.tracker.spotify.repository.UserSessionTokenRepository;
import org.springframework.http.HttpHeaders;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

@Service
public class SpotifyPollingService {

    private final SpotifyAuthService authService;
    private final UserSessionTokenRepository tokenRepo;
    private final TrackCaptureRepository captureRepo;
    private final ItunesGenreService genreService;
    private final WebClient webClient;
    private final ObjectMapper mapper = new ObjectMapper();

    private static class UserPlaybackState {
        volatile String indicator = "READY";
        volatile String status = "Ready to connect Spotify.";
        volatile String error = null;
        volatile String spotifyDisplayName = "";
        volatile String currentTrackId = "";
        volatile String currentTrack = "No track detected";
        volatile String currentArtist = "";
        volatile String albumImage = null;
        volatile boolean isPlaying = false;
        volatile int progressPercent = 0;
        volatile Integer volumePercent = 50;
        volatile List<String> currentGenres = List.of();
        volatile String lastCapturedTrackId = null;
    }

    private final Map<String, UserPlaybackState> userStates = new ConcurrentHashMap<>();

    public SpotifyPollingService(SpotifyAuthService authService,
                                 UserSessionTokenRepository tokenRepo,
                                 TrackCaptureRepository captureRepo,
                                 ItunesGenreService genreService,
                                 WebClient webClient) {
        this.authService = authService;
        this.tokenRepo = tokenRepo;
        this.captureRepo = captureRepo;
        this.genreService = genreService;
        this.webClient = webClient;
    }

    @Scheduled(fixedDelay = 3000)
    public void pollAllConnectedUsers() {
        List<UserSessionToken> connectedUsers = tokenRepo.findByRefreshTokenIsNotNull();
        for (UserSessionToken userToken : connectedUsers) {
            pollSingleUser(userToken);
        }
    }

    private void pollSingleUser(UserSessionToken userToken) {
        String uid = userToken.getUserSessionId();
        UserPlaybackState st = userStates.computeIfAbsent(uid, k -> new UserPlaybackState());
        st.spotifyDisplayName = userToken.getDisplayName() != null ? userToken.getDisplayName() : "";

        try {
            String token = authService.getValidAccessToken(uid);
            if (token == null) return;

            String json = webClient.get()
                    .uri("https://api.spotify.com/v1/me/player")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block();

            if (json == null || json.isBlank()) {
                st.indicator = "WAITING";
                st.status = "Connected · Waiting for active playback.";
                st.isPlaying = false;
                st.error = null;
                return;
            }

            JsonNode root = mapper.readTree(json);
            st.isPlaying = root.path("is_playing").asBoolean(false);
            st.volumePercent = root.path("device").path("volume_percent").asInt(50);

            JsonNode item = root.path("item");
            if (item.isMissingNode() || item.isNull()) {
                st.indicator = "WAITING";
                st.status = "Connected · No active track.";
                return;
            }

            String trackId = item.path("id").asText("");
            String trackName = item.path("name").asText("Unknown Track");
            String artistNames = StreamSupport.stream(item.path("artists").spliterator(), false)
                    .map(a -> a.path("name").asText(""))
                    .filter(s -> !s.isBlank())
                    .collect(Collectors.joining(", "));

            String albumName = item.path("album").path("name").asText("");
            JsonNode images = item.path("album").path("images");
            String imageUrl = images.isArray() && !images.isEmpty() ? images.get(0).path("url").asText(null) : null;
            String spotifyUrl = item.path("external_urls").path("spotify").asText(null);

            long durationMs = item.path("duration_ms").asLong(0);
            long progressMs = root.path("progress_ms").asLong(0);

            st.currentTrackId = trackId;
            st.currentTrack = trackName;
            st.currentArtist = artistNames;
            st.albumImage = imageUrl;
            st.progressPercent = durationMs > 0 ? (int) Math.min(100, (progressMs * 100) / durationMs) : 0;
            st.indicator = "CONNECTED";
            st.status = st.isPlaying ? "Connected · Tracking live playback" : "Connected · Playback paused";
            st.error = null;

            if (st.isPlaying && !trackId.isBlank() && !trackId.equals(st.lastCapturedTrackId)) {
                st.lastCapturedTrackId = trackId;

                TrackCapture capture = new TrackCapture();
                capture.setUserSessionId(uid);
                capture.setListenerName(st.spotifyDisplayName);
                capture.setSpotifyTrackId(trackId);
                capture.setTrack(trackName);
                capture.setArtist(artistNames);
                capture.setAlbum(albumName);
                capture.setImage(imageUrl);
                capture.setSpotifyUrl(spotifyUrl);
                capture.setDurationMs(durationMs);
                capture.setCapturedAt(Instant.now());

                TrackCapture saved = captureRepo.save(capture);
                genreService.enrichCaptureAsync(saved.getId());
                st.currentGenres = genreService.lookupGenres(trackName, artistNames);
            }
        } catch (Exception e) {
            st.indicator = "RETRYING";
            st.error = e.getMessage();
        }
    }

    public int setVolume(String userSessionId, int volume) {
        int clamped = Math.max(0, Math.min(100, volume));
        String token = authService.getValidAccessToken(userSessionId);
        if (token == null) {
            throw new IllegalStateException("Connect Spotify before adjusting volume.");
        }

        webClient.put()
                .uri("https://api.spotify.com/v1/me/player/volume?volume_percent=" + clamped)
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve()
                .toBodilessEntity()
                .block();

        userStates.computeIfAbsent(userSessionId, k -> new UserPlaybackState()).volumePercent = clamped;
        return clamped;
    }

    public Map<String, Object> getStatusSnapshot(String userSessionId) {
        boolean connected = authService.isConnected(userSessionId);
        UserPlaybackState st = userStates.computeIfAbsent(userSessionId, k -> new UserPlaybackState());
        if (connected && st.spotifyDisplayName.isBlank()) {
            authService.getSessionToken(userSessionId).ifPresent(t -> {
                if (t.getDisplayName() != null) st.spotifyDisplayName = t.getDisplayName();
            });
        }

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("user_session_id", userSessionId);
        map.put("spotify_user", st.spotifyDisplayName);
        map.put("indicator", connected ? st.indicator : "READY");
        map.put("status", connected ? st.status : "Ready to connect Spotify.");
        map.put("error", st.error);
        map.put("running", connected);
        map.put("captures", captureRepo.countByUserSessionId(userSessionId));
        map.put("track_id", st.currentTrackId);
        map.put("track", st.currentTrack);
        map.put("artist", st.currentArtist);
        map.put("album_image", st.albumImage);
        map.put("is_playing", st.isPlaying);
        map.put("progress_percent", st.progressPercent);
        map.put("volume_percent", st.volumePercent);
        map.put("current_genres", st.currentGenres);
        return map;
    }

    public void resetUserState(String userSessionId) {
        authService.disconnect(userSessionId);
        userStates.remove(userSessionId);
    }
}
