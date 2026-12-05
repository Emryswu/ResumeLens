package com.arthur.jdragresume.service;

import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.entity.RefreshToken;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.repository.RefreshTokenRepository;
import com.arthur.jdragresume.security.JwtProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RefreshTokenServiceTests {
    private RepositoryState repositoryState;
    private RefreshTokenService refreshTokenService;
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-05T08:00:00Z"), ZoneOffset.UTC);

    @BeforeEach
    void setUp() {
        repositoryState = new RepositoryState();
        RefreshTokenRepository repository = (RefreshTokenRepository) Proxy.newProxyInstance(
                RefreshTokenRepository.class.getClassLoader(),
                new Class<?>[]{RefreshTokenRepository.class},
                repositoryState
        );
        JwtProperties properties = new JwtProperties();
        properties.setRefreshExpirationDays(7);
        refreshTokenService = new RefreshTokenService(repository, properties, clock);
    }

    @Test
    void storesOnlyHashAndRotatesTheRefreshToken() {
        AppUser user = new AppUser();
        user.setUsername("arthur");

        RefreshTokenService.IssuedRefreshToken issued = refreshTokenService.issue(user);
        RefreshToken current = repositoryState.saved.getFirst();

        assertNotEquals(issued.value(), current.getTokenHash());
        assertEquals(64, current.getTokenHash().length());
        assertEquals(LocalDateTime.of(2026, 11, 12, 8, 0), current.getExpiresAt());

        repositoryState.saved.clear();
        repositoryState.found = Optional.of(current);
        RefreshTokenService.RotatedRefreshToken rotated = refreshTokenService.rotate(issued.value());

        assertEquals(user, rotated.user());
        assertNotEquals(issued.value(), rotated.refreshToken().value());
        assertNotNull(current.getRevokedAt());
        assertNotNull(current.getReplacedByHash());
        assertTrue(current.getReplacedByHash().matches("[0-9a-f]{64}"));
        assertNull(current.getRevokeReason());
        assertEquals(2, repositoryState.saved.size());
        assertEquals(current.getFamilyId(), repositoryState.saved.getFirst().getFamilyId());
    }

    @Test
    void logoutRevokeSetsRevokeReasonAndLeavesReplacedByHashNull() {
        RefreshToken active = new RefreshToken();
        active.setFamilyId("logout-family");
        active.setTokenHash("active-hash");
        active.setExpiresAt(LocalDateTime.of(2026, 11, 12, 8, 0));
        repositoryState.found = Optional.of(active);

        refreshTokenService.revoke("raw-logout-token");

        assertEquals(LocalDateTime.of(2026, 11, 5, 8, 0), active.getRevokedAt());
        assertEquals("LOGOUT", active.getRevokeReason());
        assertNull(active.getReplacedByHash());
    }

    @Test
    void expiredTokenRotateSetsExpiredRevokeReasonAndLeavesReplacedByHashNull() {
        RefreshToken expired = new RefreshToken();
        expired.setFamilyId("expired-family");
        expired.setTokenHash("expired-hash");
        expired.setExpiresAt(LocalDateTime.of(2026, 11, 5, 8, 0));
        repositoryState.found = Optional.of(expired);

        BusinessException error = assertThrows(
                BusinessException.class, () -> refreshTokenService.rotate("raw-expired-token")
        );

        assertEquals("REFRESH_TOKEN_EXPIRED", error.getCode());
        assertEquals(LocalDateTime.of(2026, 11, 5, 8, 0), expired.getRevokedAt());
        assertEquals("EXPIRED", expired.getRevokeReason());
        assertNull(expired.getReplacedByHash());
    }

    @Test
    void reusedTokenRevokesItsActiveFamily() {
        RefreshToken reused = new RefreshToken();
        reused.setFamilyId("family-1");
        reused.setTokenHash("ignored");
        reused.setRevokedAt(LocalDateTime.now().minusSeconds(1));
        repositoryState.found = Optional.of(reused);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> refreshTokenService.rotate("already-used-token")
        );

        assertEquals("REFRESH_TOKEN_REUSED", exception.getCode());
        assertEquals("family-1", repositoryState.revokedFamilyId);
        assertNotNull(repositoryState.familyRevokedAt);
    }

    @Test
    void passwordChangeRevokedTokenIsInvalidInsteadOfReused() {
        RefreshToken revoked = new RefreshToken();
        revoked.setFamilyId("previous-session");
        revoked.setRevokedAt(LocalDateTime.now(clock).minusSeconds(1));
        revoked.setRevokeReason("PASSWORD_CHANGED");
        repositoryState.found = Optional.of(revoked);

        BusinessException error = assertThrows(
                BusinessException.class, () -> refreshTokenService.rotate("previous-token")
        );
        assertEquals("REFRESH_TOKEN_INVALID", error.getCode());
        assertNull(revoked.getReplacedByHash());
        assertNull(repositoryState.revokedFamilyId);
    }

    @Test
    void cleanupDeletesOnlyOneBoundedBatch() {
        repositoryState.cleanupCandidateIds = List.of(11L, 12L, 13L);

        int deleted = refreshTokenService.cleanupExpiredAndRevokedTokens();

        assertEquals(3, deleted);
        assertEquals(List.of(11L, 12L, 13L), repositoryState.deletedIds);
        assertEquals(500, repositoryState.cleanupPageable.getPageSize());
        assertEquals(0, repositoryState.cleanupPageable.getPageNumber());
        assertNotNull(repositoryState.expiredBefore);
        assertNotNull(repositoryState.revokedBefore);
    }

    @Test
    void cleanupSkipsDeleteWhenNoTokenIsEligible() {
        int deleted = refreshTokenService.cleanupExpiredAndRevokedTokens();

        assertEquals(0, deleted);
        assertEquals(List.of(), repositoryState.deletedIds);
    }

    private static final class RepositoryState implements InvocationHandler {
        private final List<RefreshToken> saved = new ArrayList<>();
        private Optional<RefreshToken> found = Optional.empty();
        private String revokedFamilyId;
        private LocalDateTime familyRevokedAt;
        private List<Long> cleanupCandidateIds = List.of();
        private List<Long> deletedIds = List.of();
        private LocalDateTime expiredBefore;
        private LocalDateTime revokedBefore;
        private Pageable cleanupPageable;

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            return switch (method.getName()) {
                case "save" -> {
                    RefreshToken token = (RefreshToken) args[0];
                    saved.add(token);
                    yield token;
                }
                case "findByTokenHashForUpdate" -> found;
                case "revokeActiveFamily" -> {
                    revokedFamilyId = (String) args[0];
                    familyRevokedAt = (LocalDateTime) args[1];
                    yield 1;
                }
                case "findCleanupCandidateIds" -> {
                    expiredBefore = (LocalDateTime) args[0];
                    revokedBefore = (LocalDateTime) args[1];
                    cleanupPageable = (Pageable) args[3];
                    yield cleanupCandidateIds;
                }
                case "deleteAllByIdInBatch" -> {
                    @SuppressWarnings("unchecked")
                    List<Long> ids = (List<Long>) args[0];
                    deletedIds = List.copyOf(ids);
                    yield null;
                }
                case "toString" -> "RefreshTokenRepositoryTestDouble";
                default -> throw new UnsupportedOperationException("Unexpected repository call: " + method.getName());
            };
        }
    }
}
