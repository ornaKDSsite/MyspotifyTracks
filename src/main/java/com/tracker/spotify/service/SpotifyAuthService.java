package com.tracker.spotify.service;

import com.tracker.spotify.entity.AppSetting;
import com.tracker.spotify.entity.UserSessionToken;
import com.tracker.spotify.repository.AppSettingRepository;
import com.tracker.spotify.repository.UserSessionTokenRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.reactive.function.BodyInserters;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class SpotifyAuthService {

    private final AppSettingRepository settingsRepo;
    private final UserSessionTokenRepository tokenRepo;
    private final WebClient webClient;

    @Value("${spotify.redirect-uri}")
    private String configuredRedirectUri;

    @Value("${spotify.client-id:}")
    private String envClientId;

    // state -> PendingOAuth(userSessionId, codeVerifier, redirectUri)
    private final Map<String, PendingOAuth> pendingStates = new ConcurrentHashMap<>();

    private record PendingOAuth(String userSessionId, String codeVerifier, String redirectUri, Instant createdAt) {}

    public SpotifyAuthService(AppSettingRepository settingsRepo,
                              UserSessionTokenRepository tokenRepo,
                              WebClient webClient) {
        this.settingsRepo = settingsRepo;
        this.tokenRepo = tokenRepo;
        this.webClient = webClient;
    }

    public String getClientId() {
        String dbVal = settingsRepo.findById("client_id").map(AppSetting::getSettingValue).orElse("");
        if (!dbVal.isBlank()) return dbVal;
        return envClientId != null ? envClientId.trim() : "";
    }

    public void saveClientId(String clientId) {
        if (clientId != null && !clientId.isBlank()) {
            settingsRepo.save(new AppSetting("client_id", clientId.trim()));
        }
    }

    public String resolveRedirectUri(String dynamicCallbackUrl) {
        if (configuredRedirectUri != null && !configuredRedirectUri.isBlank()
                && !configuredRedirectUri.contains("127.0.0.1")) {
            return configuredRedirectUri.trim();
        }
        if (dynamicCallbackUrl != null && !dynamicCallbackUrl.isBlank()) {
            return dynamicCallbackUrl;
        }
        return configuredRedirectUri;
    }

    public String createAuthorizationUrl(String userSessionId, String dynamicCallbackUrl) {
        String clientId = getClientId();
        if (clientId.isBlank()) {
            throw new IllegalStateException("Please enter your Spotify Client ID first.");
        }
        if (userSessionId == null || userSessionId.isBlank()) {
            throw new IllegalStateException("Missing browser session ID.");
        }

        byte[] verifierBytes = new byte[64];
        new SecureRandom().nextBytes(verifierBytes);
        String codeVerifier = Base64.getUrlEncoder().withoutPadding().encodeToString(verifierBytes);

        byte[] stateBytes = new byte[24];
        new SecureRandom().nextBytes(stateBytes);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(stateBytes);

        String redirectUri = resolveRedirectUri(dynamicCallbackUrl);
        pendingStates.put(state, new PendingOAuth(userSessionId, codeVerifier, redirectUri, Instant.now()));

        String challenge = generateCodeChallenge(codeVerifier);
        String scopes = "user-read-currently-playing user-read-playback-state user-modify-playback-state user-read-private";

        return UriComponentsBuilder.fromHttpUrl("https://accounts.spotify.com/authorize")
                .queryParam("response_type", "code")
                .queryParam("client_id", clientId)
                .queryParam("scope", scopes)
                .queryParam("redirect_uri", redirectUri)
                .queryParam("state", state)
                .queryParam("code_challenge_method", "S256")
                .queryParam("code_challenge", challenge)
                .build()
                .toUriString();
    }

    @SuppressWarnings("unchecked")
    public String exchangeCodeForToken(String code, String state) {
        PendingOAuth pending = state != null ? pendingStates.remove(state) : null;
        if (pending == null) {
            throw new IllegalStateException("Invalid or expired OAuth state. Please click CONNECT again.");
        }

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", getClientId());
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", pending.redirectUri());
        form.add("code_verifier", pending.codeVerifier());

        Map<String, Object> response = webClient.post()
                .uri("https://accounts.spotify.com/api/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form))
                .retrieve()
                .bodyToMono(Map.class)
                .block();

        UserSessionToken entity = tokenRepo.findById(pending.userSessionId()).orElseGet(UserSessionToken::new);
        entity.setUserSessionId(pending.userSessionId());
        applyTokenResponse(entity, response);
        enrichSpotifyProfile(entity);
        tokenRepo.save(entity);
        return pending.userSessionId();
    }

    @SuppressWarnings("unchecked")
    public synchronized String getValidAccessToken(String userSessionId) {
        if (userSessionId == null || userSessionId.isBlank()) return null;

        Optional<UserSessionToken> opt = tokenRepo.findById(userSessionId);
        if (opt.isEmpty()) return null;

        UserSessionToken entity = opt.get();
        if (entity.getAccessToken() != null
                && entity.getTokenExpiresAt() != null
                && Instant.now().isBefore(entity.getTokenExpiresAt().minusSeconds(30))) {
            return entity.getAccessToken();
        }

        if (entity.getRefreshToken() == null || entity.getRefreshToken().isBlank()) {
            return null;
        }

        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", getClientId());
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", entity.getRefreshToken());

        Map<String, Object> response = webClient.post()
                .uri("https://accounts.spotify.com/api/token")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(BodyInserters.fromFormData(form))
                .retrieve()
                .bodyToMono(Map.class)
                .block();

        applyTokenResponse(entity, response);
        tokenRepo.save(entity);
        return entity.getAccessToken();
    }

    public boolean isConnected(String userSessionId) {
        if (userSessionId == null || userSessionId.isBlank()) return false;
        return tokenRepo.findById(userSessionId)
                .map(t -> t.getRefreshToken() != null && !t.getRefreshToken().isBlank())
                .orElse(false);
    }

    public Optional<UserSessionToken> getSessionToken(String userSessionId) {
        if (userSessionId == null || userSessionId.isBlank()) return Optional.empty();
        return tokenRepo.findById(userSessionId);
    }

    public void disconnect(String userSessionId) {
        if (userSessionId != null && !userSessionId.isBlank()) {
            tokenRepo.deleteById(userSessionId);
        }
    }

    private void applyTokenResponse(UserSessionToken entity, Map<String, Object> response) {
        if (response == null || !response.containsKey("access_token")) {
            throw new IllegalStateException("Spotify token exchange failed.");
        }
        entity.setAccessToken((String) response.get("access_token"));
        int expiresIn = ((Number) response.getOrDefault("expires_in", 3600)).intValue();
        entity.setTokenExpiresAt(Instant.now().plusSeconds(expiresIn));
        entity.setUpdatedAt(Instant.now());

        if (response.containsKey("refresh_token")) {
            entity.setRefreshToken((String) response.get("refresh_token"));
        }
    }

    @SuppressWarnings("unchecked")
    private void enrichSpotifyProfile(UserSessionToken entity) {
        try {
            Map<String, Object> me = webClient.get()
                    .uri("https://api.spotify.com/v1/me")
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + entity.getAccessToken())
                    .retrieve()
                    .bodyToMono(Map.class)
                    .block();
            if (me != null) {
                entity.setSpotifyUserId((String) me.getOrDefault("id", ""));
                String name = (String) me.get("display_name");
                entity.setDisplayName((name != null && !name.isBlank()) ? name : entity.getSpotifyUserId());
            }
        } catch (Exception ignored) {
        }
    }

    private String generateCodeChallenge(String verifier) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
