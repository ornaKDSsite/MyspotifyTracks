package com.tracker.spotify.controller;

import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.SendTo;
import org.springframework.stereotype.Controller;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Map;

@Controller
public class ChatRoomController {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneOffset.UTC);

    @MessageMapping("chat.send")
    @SendTo("/topic/chat")
    public Map<String, Object> broadcastMessage(Map<String, Object> payload) {
        Instant now = Instant.now();
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sessionId", payload.getOrDefault("sessionId", ""));
        event.put("sender", payload.getOrDefault("sender", "Listener"));
        event.put("senderName", payload.getOrDefault("senderName", payload.getOrDefault("sender", "Listener")));
        event.put("text", payload.getOrDefault("text", ""));
        event.put("track", payload.getOrDefault("track", ""));
        event.put("trackId", payload.getOrDefault("trackId", ""));
        event.put("genre", payload.getOrDefault("genre", ""));
        event.put("channel", payload.getOrDefault("channel", "global"));
        event.put("type", payload.getOrDefault("type", "CHAT"));
        event.put("time", TIME_FMT.format(now));
        event.put("timestamp", now.toString());
        return event;
    }

    @MessageMapping("presence.join")
    @SendTo("/topic/presence")
    public Map<String, Object> broadcastPresence(Map<String, Object> payload) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sessionId", payload.getOrDefault("sessionId", ""));
        event.put("name", payload.getOrDefault("name", payload.getOrDefault("sender", "Listener")));
        event.put("track", payload.getOrDefault("track", "No track detected"));
        event.put("trackId", payload.getOrDefault("trackId", ""));
        event.put("genre", payload.getOrDefault("genre", ""));
        event.put("left", Boolean.TRUE.equals(payload.get("left")));
        event.put("timestamp", Instant.now().toString());
        return event;
    }

    @MessageMapping("reaction.send")
    @SendTo("/topic/reactions")
    public Map<String, Object> broadcastReaction(Map<String, Object> payload) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sessionId", payload.getOrDefault("sessionId", ""));
        event.put("channel", payload.getOrDefault("channel", "global"));
        event.put("reaction", payload.getOrDefault("reaction", "heart"));
        event.put("emoji", payload.getOrDefault("emoji", "❤️"));
        event.put("timestamp", Instant.now().toString());
        return event;
    }
}
