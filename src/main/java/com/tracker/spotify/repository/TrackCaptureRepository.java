package com.tracker.spotify.repository;

import com.tracker.spotify.entity.TrackCapture;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface TrackCaptureRepository extends JpaRepository<TrackCapture, Long> {

    long countByUserSessionId(String userSessionId);

    List<TrackCapture> findTop10ByUserSessionIdOrderByCapturedAtDesc(String userSessionId);

    List<TrackCapture> findTop20ByGenreCheckedFalseOrderByCapturedAtDesc();

    @Query("""
        SELECT t FROM TrackCapture t
        WHERE (:uid = '' OR t.userSessionId = :uid)
          AND (:q = '' OR
               LOWER(t.track) LIKE LOWER(CONCAT('%', :q, '%')) OR
               LOWER(t.artist) LIKE LOWER(CONCAT('%', :q, '%')) OR
               LOWER(COALESCE(t.album, '')) LIKE LOWER(CONCAT('%', :q, '%')))
        ORDER BY t.capturedAt DESC
    """)
    Page<TrackCapture> searchUserHistory(@Param("uid") String userSessionId, @Param("q") String query, Pageable pageable);

    @Query("SELECT COUNT(DISTINCT t.artist) FROM TrackCapture t WHERE t.userSessionId = :uid")
    long countDistinctArtistsByUser(@Param("uid") String userSessionId);

    @Query("SELECT COUNT(DISTINCT t.spotifyTrackId) FROM TrackCapture t WHERE t.userSessionId = :uid")
    long countDistinctTracksByUser(@Param("uid") String userSessionId);

    @Query("SELECT AVG(t.durationMs) FROM TrackCapture t WHERE t.userSessionId = :uid AND t.durationMs > 0")
    Double getAverageDurationMsByUser(@Param("uid") String userSessionId);

    @Query("SELECT COUNT(DISTINCT CAST(t.capturedAt AS date)) FROM TrackCapture t WHERE t.userSessionId = :uid")
    long countDistinctDaysByUser(@Param("uid") String userSessionId);

    @Query("SELECT t.artist, COUNT(t) as cnt FROM TrackCapture t WHERE t.userSessionId = :uid GROUP BY t.artist ORDER BY cnt DESC")
    List<Object[]> findTopArtistsByUser(@Param("uid") String userSessionId, Pageable pageable);

    @Query("SELECT g, COUNT(g) as cnt FROM TrackCapture t JOIN t.genres g WHERE t.userSessionId = :uid GROUP BY g ORDER BY cnt DESC")
    List<Object[]> findTopGenresByUser(@Param("uid") String userSessionId, Pageable pageable);

    @Query("SELECT COUNT(DISTINCT t) FROM TrackCapture t WHERE t.userSessionId = :uid AND SIZE(t.genres) > 0")
    long countTracksWithGenresByUser(@Param("uid") String userSessionId);

    @Query("SELECT COUNT(g) FROM TrackCapture t JOIN t.genres g WHERE t.userSessionId = :uid")
    long countTotalGenreTagsByUser(@Param("uid") String userSessionId);
}
