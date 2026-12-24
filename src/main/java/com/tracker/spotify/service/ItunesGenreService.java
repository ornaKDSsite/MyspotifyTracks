package com.tracker.spotify.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tracker.spotify.entity.TrackCapture;
import com.tracker.spotify.repository.TrackCaptureRepository;
import org.springframework.scheduling.annotation.Async;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.ArrayList;
import java.util.List;

@Service
public class ItunesGenreService {

    private final WebClient webClient;
    private final TrackCaptureRepository captureRepo;
    private final ObjectMapper mapper = new ObjectMapper();

    public ItunesGenreService(WebClient webClient, TrackCaptureRepository captureRepo) {
        this.webClient = webClient;
        this.captureRepo = captureRepo;
    }

    public List<String> lookupGenres(String track, String artist) {
        try {
            String term = (track + " " + artist).trim();
            String uri = UriComponentsBuilder.fromHttpUrl("https://itunes.apple.com/search")
                    .queryParam("term", term)
                    .queryParam("entity", "song")
                    .queryParam("limit", 3)
                    .build()
                    .toUriString();

            String raw = webClient.get().uri(uri).retrieve().bodyToMono(String.class).block();
            JsonNode results = mapper.readTree(raw).path("results");

            List<String> genres = new ArrayList<>();
            for (JsonNode node : results) {
                String g = node.path("primaryGenreName").asText("");
                if (!g.isBlank() && !g.equalsIgnoreCase("Music") && !genres.contains(g)) {
                    genres.add(g);
                }
            }
            return genres;
        } catch (Exception e) {
            return List.of();
        }
    }

    @Async
    public void enrichCaptureAsync(Long captureId) {
        captureRepo.findById(captureId).ifPresent(capture -> {
            List<String> genres = lookupGenres(capture.getTrack(), capture.getArtist());
            capture.setGenres(genres);
            capture.setGenreChecked(true);
            captureRepo.save(capture);
        });
    }

    @Scheduled(fixedDelay = 30_000)
    public void backfillPendingGenres() {
        List<TrackCapture> pending = captureRepo.findTop20ByGenreCheckedFalseOrderByCapturedAtDesc();
        for (TrackCapture capture : pending) {
            List<String> genres = lookupGenres(capture.getTrack(), capture.getArtist());
            capture.setGenres(genres);
            capture.setGenreChecked(true);
            captureRepo.save(capture);
        }
    }
}
