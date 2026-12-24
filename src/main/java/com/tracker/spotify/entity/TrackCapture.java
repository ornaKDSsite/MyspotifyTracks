package com.tracker.spotify.entity;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@Entity
@Table(name = "track_captures", indexes = {
    @Index(name = "idx_captured_at", columnList = "capturedAt DESC"),
    @Index(name = "idx_user_captured", columnList = "userSessionId, capturedAt DESC")
})
public class TrackCapture {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(length = 128)
    private String userSessionId;

    private String listenerName;

    @Column(nullable = false)
    private String spotifyTrackId;

    @Column(nullable = false)
    private String track;

    @Column(nullable = false)
    private String artist;

    private String album;

    @Column(length = 512)
    private String image;

    @Column(length = 512)
    private String spotifyUrl;

    private Long durationMs;

    @Column(nullable = false)
    private Instant capturedAt;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "track_genres", joinColumns = @JoinColumn(name = "capture_id"))
    @Column(name = "genre")
    private List<String> genres = new ArrayList<>();

    private boolean genreChecked = false;

    public Long getId() { return id; }
    public String getUserSessionId() { return userSessionId; }
    public void setUserSessionId(String userSessionId) { this.userSessionId = userSessionId; }
    public String getListenerName() { return listenerName; }
    public void setListenerName(String listenerName) { this.listenerName = listenerName; }
    public String getSpotifyTrackId() { return spotifyTrackId; }
    public void setSpotifyTrackId(String spotifyTrackId) { this.spotifyTrackId = spotifyTrackId; }
    public String getTrack() { return track; }
    public void setTrack(String track) { this.track = track; }
    public String getArtist() { return artist; }
    public void setArtist(String artist) { this.artist = artist; }
    public String getAlbum() { return album; }
    public void setAlbum(String album) { this.album = album; }
    public String getImage() { return image; }
    public void setImage(String image) { this.image = image; }
    public String getSpotifyUrl() { return spotifyUrl; }
    public void setSpotifyUrl(String spotifyUrl) { this.spotifyUrl = spotifyUrl; }
    public Long getDurationMs() { return durationMs; }
    public void setDurationMs(Long durationMs) { this.durationMs = durationMs; }
    public Instant getCapturedAt() { return capturedAt; }
    public void setCapturedAt(Instant capturedAt) { this.capturedAt = capturedAt; }
    public List<String> getGenres() { return genres; }
    public void setGenres(List<String> genres) { this.genres = genres; }
    public boolean isGenreChecked() { return genreChecked; }
    public void setGenreChecked(boolean genreChecked) { this.genreChecked = genreChecked; }
}
