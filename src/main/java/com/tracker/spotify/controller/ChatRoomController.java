package com.tracker.spotify.controller;

import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.stereotype.Controller;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Controller
public class ChatRoomController {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    private static final class ListenerPresence {
        final String sessionId;
        final String name;
        final String track;
        final String trackId;
        final String genre;
        final boolean playing;
        final long updatedAtMs;

        ListenerPresence(String sessionId, String name, String track, String trackId,
                         String genre, boolean playing, long updatedAtMs) {
            this.sessionId = sessionId;
            this.name = name;
            this.track = track;
            this.trackId = trackId;
            this.genre = genre;
            this.playing = playing;
            this.updatedAtMs = updatedAtMs;
        }
    }

    private final SimpMessagingTemplate messagingTemplate;
    private final ConcurrentHashMap<String, ListenerPresence> presenceBySession = new ConcurrentHashMap<>();

    public ChatRoomController(SimpMessagingTemplate messagingTemplate) {
        this.messagingTemplate = messagingTemplate;
    }

    private String normalizeSlug(Object raw, String fallback) {
        String s = raw == null ? "" : String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        s = s.replaceAll("[^a-z0-9._-]+", "-").replaceAll("^-+|-+$", "");
        if (s.length() > 64) {
            s = s.substring(0, 64);
        }
        return s.isEmpty() ? fallback : s;
    }

    private String resolveTrackKey(Map<String, Object> payload) {
        Object trackId = payload.get("trackId");
        if (trackId != null && !String.valueOf(trackId).isBlank()) {
            return normalizeSlug(trackId, "");
        }
        Object track = payload.get("track");
        if (track != null && !String.valueOf(track).isBlank()
                && !"no track detected".equalsIgnoreCase(String.valueOf(track).trim())) {
            return normalizeSlug(track, "");
        }
        return "";
    }

    private String resolveRoomTopic(Map<String, Object> payload) {
        String channel = String.valueOf(payload.getOrDefault("channel", "global"))
                .trim().toLowerCase(Locale.ROOT);
        if ("track".equals(channel)) {
            String slug = resolveTrackKey(payload);
            return "/topic/chat.track." + (slug.isEmpty() ? "no-track" : slug);
        }
        if ("genre".equals(channel)) {
            String slug = normalizeSlug(payload.get("genre"), "general");
            return "/topic/chat.genre." + slug;
        }
        return "/topic/chat.global";
    }

    private int countSimultaneousTrackListeners(String trackSlug) {
        if (trackSlug == null || trackSlug.isEmpty()) return 0;
        long cutoff = Instant.now().toEpochMilli() - 90_000L;
        int count = 0;
        for (ListenerPresence p : presenceBySession.values()) {
            if (p.updatedAtMs < cutoff) continue;
            if (!p.playing) continue;
            String pKey = !p.trackId.isBlank() ? normalizeSlug(p.trackId, "") : normalizeSlug(p.track, "");
            if (trackSlug.equals(pKey)) {
                count++;
            }
        }
        return count;
    }

    @MessageMapping("chat.send")
    public void broadcastMessage(Map<String, Object> payload) {
        Instant now = Instant.now();
        String sessionId = String.valueOf(payload.getOrDefault("sessionId", "")).trim();
        String channel = String.valueOf(payload.getOrDefault("channel", "global"))
                .trim().toLowerCase(Locale.ROOT);
        if (!"track".equals(channel) && !"genre".equals(channel)) {
            channel = "global";
        }

        boolean playing = Boolean.TRUE.equals(payload.get("playing"));
        String trackSlug = resolveTrackKey(payload);

        if ("track".equals(channel)) {
            ListenerPresence self = sessionId.isEmpty() ? null : presenceBySession.get(sessionId);
            boolean selfPlaying = (self != null) ? self.playing : playing;
            String selfKey = (self != null)
                    ? (!self.trackId.isBlank() ? normalizeSlug(self.trackId, "") : normalizeSlug(self.track, ""))
                    : trackSlug;
            int livePeers = countSimultaneousTrackListeners(selfKey);
            if (!selfPlaying || selfKey.isEmpty() || livePeers < 2) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("sessionId", sessionId);
                err.put("channel", "track");
                err.put("reason", !selfPlaying
                        ? "You must be actively playing this track to chat in Track room."
                        : "Track chat unlocks only when 2+ listeners are playing the same track simultaneously.");
                err.put("timestamp", now.toString());
                if (!sessionId.isEmpty()) {
                    messagingTemplate.convertAndSend("/topic/chat.track.error." + normalizeSlug(sessionId, "anon"), err);
                }
                return;
            }
        }

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sessionId", sessionId);
        event.put("sender", payload.getOrDefault("sender", "Listener"));
        event.put("senderName", payload.getOrDefault("senderName", payload.getOrDefault("sender", "Listener")));
        event.put("text", payload.getOrDefault("text", ""));
        event.put("track", payload.getOrDefault("track", ""));
        event.put("trackId", payload.getOrDefault("trackId", ""));
        event.put("genre", payload.getOrDefault("genre", ""));
        event.put("channel", channel);
        event.put("type", payload.getOrDefault("type", "CHAT"));
        event.put("time", TIME_FMT.format(now));
        event.put("timestamp", now.toString());

        String topic = resolveRoomTopic(payload);
        event.put("topic", topic);
        messagingTemplate.convertAndSend(topic, event);
    }

    @MessageMapping("presence.join")
    public void broadcastPresence(Map<String, Object> payload) {
        String sessionId = String.valueOf(payload.getOrDefault("sessionId", "")).trim();
        boolean left = Boolean.TRUE.equals(payload.get("left"));
        String name = String.valueOf(payload.getOrDefault("name", payload.getOrDefault("sender", "Listener")));
        String track = String.valueOf(payload.getOrDefault("track", "No track detected"));
        String trackId = String.valueOf(payload.getOrDefault("trackId", ""));
        String genre = String.valueOf(payload.getOrDefault("genre", ""));
        boolean playing = Boolean.TRUE.equals(payload.get("playing"));

        if (!sessionId.isEmpty()) {
            if (left) {
                presenceBySession.remove(sessionId);
            } else {
                presenceBySession.put(sessionId, new ListenerPresence(
                        sessionId, name, track, trackId, genre, playing, Instant.now().toEpochMilli()
                ));
            }
        }

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sessionId", sessionId);
        event.put("name", name);
        event.put("track", track);
        event.put("trackId", trackId);
        event.put("genre", genre);
        event.put("playing", playing);
        event.put("left", left);
        event.put("timestamp", Instant.now().toString());
        messagingTemplate.convertAndSend("/topic/presence", event);
    }

    @MessageMapping("reaction.send")
    public void broadcastReaction(Map<String, Object> payload) {
        String channel = String.valueOf(payload.getOrDefault("channel", "global"))
                .trim().toLowerCase(Locale.ROOT);
        if (!"track".equals(channel) && !"genre".equals(channel)) {
            channel = "global";
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sessionId", payload.getOrDefault("sessionId", ""));
        event.put("channel", channel);
        event.put("track", payload.getOrDefault("track", ""));
        event.put("trackId", payload.getOrDefault("trackId", ""));
        event.put("genre", payload.getOrDefault("genre", ""));
        event.put("reaction", payload.getOrDefault("reaction", "heart"));
        event.put("emoji", payload.getOrDefault("emoji", "❤️"));
        event.put("timestamp", Instant.now().toString());
        messagingTemplate.convertAndSend("/topic/reactions", event);
    }
}
