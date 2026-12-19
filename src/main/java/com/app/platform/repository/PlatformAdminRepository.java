package com.app.platform.repository;

import com.app.platform.model.PlatformAdmin;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface PlatformAdminRepository extends JpaRepository<PlatformAdmin, Long> {

    /** Case-insensitive (lower(email) = lower(?)): consistent with login lowercasing; V5 enforces lower(email) uniqueness. */
    Optional<PlatformAdmin> findByEmailIgnoreCase(String email);

    boolean existsByEmailIgnoreCase(String email);

    /** Row lock (SELECT ... FOR UPDATE): two concurrent password changes of one admin serialise on it (API-RD-07). */
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select a from PlatformAdmin a where a.id = :id")
    Optional<PlatformAdmin> lockById(@org.springframework.data.repository.query.Param("id") Long id);

    /**
     * LAUNCH-01 (PLAT-03 AC1): logout revokes every token of the admin by bumping {@code token_version}, but only when the
     * presented token is still current ({@code tv} = the stored version); a stale token changes nothing. @return rows changed
     */
    @org.springframework.data.jpa.repository.Modifying
    @org.springframework.data.jpa.repository.Query("update PlatformAdmin a set a.tokenVersion = a.tokenVersion + 1 "
            + "where a.id = :id and a.tokenVersion = :tv")
    int revokeTokens(@org.springframework.data.repository.query.Param("id") Long id,
                     @org.springframework.data.repository.query.Param("tv") int tokenVersion);
}
