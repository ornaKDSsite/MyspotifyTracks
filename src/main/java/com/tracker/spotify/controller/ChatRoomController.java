package com.tracker.spotify.controller;

import org.springframework.messaging.handler.annotation.MessageMapping;
import org.springframework.messaging.handler.annotation.SendTo;
import org.springframework.stereotype.Controller;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

@Controller
public class ChatRoomController {

    @MessageMapping("/chat.send")
    @SendTo("/topic/room")
    public Map<String, Object> broadcastMessage(Map<String, Object> payload) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("sender", payload.getOrDefault("sender", "Listener"));
        event.put("senderName", payload.getOrDefault("senderName", payload.getOrDefault("sender", "Listener")));
        event.put("text", payload.getOrDefault("text", ""));
        event.put("track", payload.getOrDefault("track", ""));
        event.put("trackId", payload.getOrDefault("trackId", ""));
        event.put("genre", payload.getOrDefault("genre", ""));
        event.put("channel", payload.getOrDefault("channel", "global"));
        event.put("type", payload.getOrDefault("type", "CHAT"));
        event.put("emoji", payload.getOrDefault("emoji", ""));
        event.put("reactionKey", payload.getOrDefault("reactionKey", ""));
        event.put("timestamp", Instant.now().toString());
        return event;
    }
}
