package com.tracker.spotify.repository;

import com.tracker.spotify.entity.UserSessionToken;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface UserSessionTokenRepository extends JpaRepository<UserSessionToken, String> {
    List<UserSessionToken> findByRefreshTokenIsNotNull();
}
