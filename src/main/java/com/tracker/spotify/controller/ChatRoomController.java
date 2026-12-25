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

@Controller
public class ChatRoomController {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    private final SimpMessagingTemplate messagingTemplate;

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

    private String resolveRoomTopic(Map<String, Object> payload) {
        String channel = String.valueOf(payload.getOrDefault("channel", "global"))
                .trim().toLowerCase(Locale.ROOT);
        if ("track".equals(channel)) {
            Object trackKey = payload.get("trackId");
            if (trackKey == null || String.valueOf(trackKey).isBlank()) {
                trackKey = payload.get("track");
            }
            String slug = normalizeSlug(trackKey, "no-track");
            return "/topic/chat.track." + slug;
        }
        if ("genre".equals(channel)) {
            String slug = normalizeSlug(payload.get("genre"), "general");
            return "/topic/chat.genre." + slug;
        }
        return "/topic/chat.global";
    }

    @MessageMapping("chat.send")
    public void broadcastMessage(Map<String, Object> payload) {
        Instant now = Instant.now();
        String channel = String.valueOf(payload.getOrDefault("channel", "global"))
                .trim().toLowerCase(Locale.ROOT);
        if (!"track".equals(channel) && !"genre".equals(channel)) {
            channel = "global";
        }

        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sessionId", payload.getOrDefault("sessionId", ""));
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
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sessionId", payload.getOrDefault("sessionId", ""));
        event.put("name", payload.getOrDefault("name", payload.getOrDefault("sender", "Listener")));
        event.put("track", payload.getOrDefault("track", "No track detected"));
        event.put("trackId", payload.getOrDefault("trackId", ""));
        event.put("genre", payload.getOrDefault("genre", ""));
        event.put("left", Boolean.TRUE.equals(payload.get("left")));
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
