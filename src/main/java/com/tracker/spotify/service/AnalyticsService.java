package com.tracker.spotify.service;

import com.tracker.spotify.entity.TrackCapture;
import com.tracker.spotify.repository.TrackCaptureRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

import java.util.*;

@Service
public class AnalyticsService {

    private final TrackCaptureRepository captureRepo;

    public AnalyticsService(TrackCaptureRepository captureRepo) {
        this.captureRepo = captureRepo;
    }

    public Map<String, Object> buildDashboardStats(String userSessionId) {
        long total = captureRepo.countByUserSessionId(userSessionId);
        long artistCount = captureRepo.countDistinctArtistsByUser(userSessionId);
        long uniqueTracks = captureRepo.countDistinctTracksByUser(userSessionId);
        long days = captureRepo.countDistinctDaysByUser(userSessionId);
        Double avgMs = captureRepo.getAverageDurationMsByUser(userSessionId);
        String avgMinutes = (avgMs != null && avgMs > 0)
                ? String.format(Locale.US, "%.1f", avgMs / 60000.0)
                : null;

        List<Map<String, Object>> recent = captureRepo.findTop10ByUserSessionIdOrderByCapturedAtDesc(userSessionId).stream()
                .map(t -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("track", t.getTrack());
                    m.put("artist", t.getArtist());
                    m.put("image", t.getImage());
                    return m;
                }).toList();

        List<Object[]> rawArtists = captureRepo.findTopArtistsByUser(userSessionId, PageRequest.of(0, 6));
        long maxArtistCount = rawArtists.isEmpty() ? 1 : ((Number) rawArtists.get(0)[1]).longValue();
        List<Map<String, Object>> topArtists = rawArtists.stream().map(row -> {
            long cnt = ((Number) row[1]).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", row[0]);
            m.put("count", cnt);
            m.put("percent", Math.round((cnt * 100.0) / maxArtistCount));
            return m;
        }).toList();

        List<Object[]> rawGenres = captureRepo.findTopGenresByUser(userSessionId, PageRequest.of(0, 6));
        long maxGenreCount = rawGenres.isEmpty() ? 1 : ((Number) rawGenres.get(0)[1]).longValue();
        List<Map<String, Object>> genres = rawGenres.stream().map(row -> {
            long cnt = ((Number) row[1]).longValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("name", row[0]);
            m.put("count", cnt);
            m.put("percent", Math.round((cnt * 100.0) / maxGenreCount));
            return m;
        }).toList();

        Map<String, Object> dashboard = new LinkedHashMap<>();
        dashboard.put("total", total);
        dashboard.put("artist_count", artistCount);
        dashboard.put("avg_minutes", avgMinutes);
        dashboard.put("days", days);
        dashboard.put("unique_tracks", uniqueTracks);
        dashboard.put("recent", recent);
        dashboard.put("top_artists", topArtists);
        dashboard.put("genres", genres);
        dashboard.put("genre_tracks", captureRepo.countTracksWithGenresByUser(userSessionId));
        dashboard.put("genre_total", captureRepo.countTotalGenreTagsByUser(userSessionId));
        return dashboard;
    }

    public String exportHistoryCsv(String userSessionId) {
        StringBuilder sb = new StringBuilder("id,listener,track,artist,album,duration_ms,captured_at,genres,spotify_url\n");
        var page = captureRepo.searchUserHistory(userSessionId, "", PageRequest.of(0, 5000));
        for (TrackCapture t : page.getContent()) {
            sb.append(t.getId()).append(',')
              .append(csvEscape(t.getListenerName())).append(',')
              .append(csvEscape(t.getTrack())).append(',')
              .append(csvEscape(t.getArtist())).append(',')
              .append(csvEscape(t.getAlbum())).append(',')
              .append(t.getDurationMs() == null ? 0 : t.getDurationMs()).append(',')
              .append(t.getCapturedAt()).append(',')
              .append(csvEscape(String.join("; ", t.getGenres()))).append(',')
              .append(csvEscape(t.getSpotifyUrl())).append('\n');
        }
        return sb.toString();
    }

    private String csvEscape(String value) {
        if (value == null) return "\"\"";
        return "\"" + value.replace("\"", "\"\"") + "\"";
    }
}
