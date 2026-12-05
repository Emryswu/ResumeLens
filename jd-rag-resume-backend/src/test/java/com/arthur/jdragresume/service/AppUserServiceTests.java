package com.arthur.jdragresume.service;

import com.arthur.jdragresume.dto.user.UserRequest;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.repository.RefreshTokenRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.security.JwtProperties;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.*;

class AppUserServiceTests {
    private AppUser user;
    private AppUserService service;
    private int locked;
    private int saved;
    private int revoked;
    private int issued;

    @BeforeEach
    void setUp() {
        locked = 0;
        saved = 0;
        revoked = 0;
        issued = 0;
        user = new AppUser();
        ReflectionTestUtils.setField(user, "id", 7L);
        user.setUsername("arthur");
        user.setEmail("old@example.com");
        user.setDisplayName("Arthur");
        user.setPasswordHash("encoded-old-password");

        AppUserRepository repository = (AppUserRepository) Proxy.newProxyInstance(
                AppUserRepository.class.getClassLoader(), new Class<?>[]{AppUserRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByIdForUpdate" -> {
                        assertEquals(7L, args[0]);
                        locked++;
                        yield Optional.of(user);
                    }
                    case "save" -> {
                        saved++;
                        yield args[0];
                    }
                    case "findByUsername" -> "arthur".equalsIgnoreCase((String) args[0])
                            ? Optional.of(user) : Optional.empty();
                    case "existsByEmail" -> false;
                    default -> throw new AssertionError(method.getName());
                });
        RefreshTokenRepository tokenRepository = (RefreshTokenRepository) Proxy.newProxyInstance(
                RefreshTokenRepository.class.getClassLoader(), new Class<?>[]{RefreshTokenRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "revokeActiveForUser" -> {
                        assertEquals(7L, args[0]);
                        assertEquals("PASSWORD_CHANGED", args[2]);
                        revoked++;
                        yield 1;
                    }
                    case "save" -> {
                        issued++;
                        yield args[0];
                    }
                    default -> throw new AssertionError(method.getName());
                });
        PasswordEncoder encoder = new PasswordEncoder() {
            @Override
            public String encode(CharSequence rawPassword) {
                return "encoded-" + rawPassword;
            }
            @Override
            public boolean matches(CharSequence rawPassword, String encodedPassword) {
                return encode(rawPassword).equals(encodedPassword);
            }
        };
        CurrentUserService currentUser = new CurrentUserService(repository) {
            @Override
            public AppUser getCurrentUser() {
                return user;
            }
        };
        JwtProperties properties = new JwtProperties();
        properties.setRefreshExpirationDays(7);
        RefreshTokenService tokens = new RefreshTokenService(tokenRepository, properties,
                Clock.fixed(Instant.parse("2026-11-05T08:00:00Z"), ZoneOffset.UTC));
        service = new AppUserService(repository, encoder, currentUser, tokens, new SlidingWindowRateLimiter(() -> 1_000_000L));
    }

    @Test
    void changingEmailRequiresCorrectCurrentPassword() {
        for (String current : new String[]{null, "", "incorrect"}) {
            BusinessException error = assertThrows(BusinessException.class, () ->
                    service.updateMe(new UserRequest("arthur", "new@example.com", "New", null, current), "192.0.2.10"));
            assertEquals("CURRENT_PASSWORD_INVALID", error.getCode());
        }
        assertEquals("old@example.com", user.getEmail());
        assertEquals(0, saved);
    }

    @Test
    void changingPasswordRequiresCorrectCurrentPassword() {
        for (String current : new String[]{null, "", "incorrect"}) {
            BusinessException error = assertThrows(BusinessException.class, () ->
                    service.updateMe(new UserRequest("arthur", "old@example.com", "New", "new-secret", current), "192.0.2.10"));
            assertEquals("CURRENT_PASSWORD_INVALID", error.getCode());
        }
        assertEquals("encoded-old-password", user.getPasswordHash());
        assertEquals(0, revoked);
        assertEquals(0, issued);
    }

    @Test
    void successfulPasswordChangeRevokesExistingTokensAndIssuesNewSession() {
        var updated = service.updateMe(new UserRequest(
                "ARTHUR", "old@example.com", "New", "new-secret", "old-password"), "192.0.2.10");
        assertEquals("encoded-new-secret", user.getPasswordHash());
        assertEquals(1, user.getPasswordVersion());
        assertEquals(1, locked);
        assertEquals(1, saved);
        assertEquals(1, revoked);
        assertEquals(1, issued);
        assertNotNull(updated.refreshToken());
        assertEquals("New", updated.user().displayName());
    }

    @Test
    void concurrentPasswordChangesSerializeOnUserRowLockSoVersionsNeverCollide() throws Exception {
        record RowSnapshot(String passwordHash, int passwordVersion) {}
        AtomicReference<RowSnapshot> committed = new AtomicReference<>(new RowSnapshot("encoded-old-password", 0));
        ReentrantLock rowLock = new ReentrantLock(true);
        CountDownLatch firstInsideLock = new CountDownLatch(1);
        CountDownLatch secondAttemptedLock = new CountDownLatch(1);
        AtomicInteger lockOrder = new AtomicInteger();

        PasswordEncoder encoder = new PasswordEncoder() {
            @Override
            public String encode(CharSequence rawPassword) {
                return "encoded-" + rawPassword;
            }
            @Override
            public boolean matches(CharSequence rawPassword, String encodedPassword) {
                return encode(rawPassword).equals(encodedPassword);
            }
        };

        AppUserRepository lockingRepo = (AppUserRepository) Proxy.newProxyInstance(
                AppUserRepository.class.getClassLoader(), new Class<?>[]{AppUserRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "findByIdForUpdate" -> {
                        int ticket = lockOrder.incrementAndGet();
                        if (ticket == 2) {
                            secondAttemptedLock.countDown();
                        }
                        rowLock.lock();
                        if (ticket == 1) {
                            firstInsideLock.countDown();
                            assertTrue(secondAttemptedLock.await(5, TimeUnit.SECONDS),
                                    "second request should reach row lock while first holds it");
                        }
                        RowSnapshot snap = committed.get();
                        AppUser fresh = new AppUser();
                        ReflectionTestUtils.setField(fresh, "id", 7L);
                        fresh.setUsername("arthur");
                        fresh.setEmail("old@example.com");
                        fresh.setDisplayName("Arthur");
                        fresh.setPasswordHash(snap.passwordHash());
                        fresh.setPasswordVersion(snap.passwordVersion());
                        yield Optional.of(fresh);
                    }
                    case "save" -> {
                        AppUser savedEntity = (AppUser) args[0];
                        committed.set(new RowSnapshot(savedEntity.getPasswordHash(), savedEntity.getPasswordVersion()));
                        yield savedEntity;
                    }
                    case "existsByEmail" -> false;
                    default -> throw new AssertionError(method.getName());
                });

        RefreshTokenRepository tokenRepository = (RefreshTokenRepository) Proxy.newProxyInstance(
                RefreshTokenRepository.class.getClassLoader(), new Class<?>[]{RefreshTokenRepository.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "revokeActiveForUser" -> 1;
                    case "save" -> args[0];
                    default -> throw new AssertionError(method.getName());
                });

        CurrentUserService staleCurrentUser = new CurrentUserService(lockingRepo) {
            @Override
            public AppUser getCurrentUser() {
                // Return an unlocked stale snapshot (version 0, old password) to verify updateMe re-reads under lock.
                AppUser stale = new AppUser();
                ReflectionTestUtils.setField(stale, "id", 7L);
                stale.setUsername("arthur");
                stale.setEmail("old@example.com");
                stale.setDisplayName("Arthur");
                stale.setPasswordHash("encoded-old-password");
                stale.setPasswordVersion(0);
                return stale;
            }
        };

        JwtProperties properties = new JwtProperties();
        properties.setRefreshExpirationDays(7);
        RefreshTokenService tokens = new RefreshTokenService(tokenRepository, properties,
                Clock.fixed(Instant.parse("2026-11-05T08:00:00Z"), ZoneOffset.UTC));
        AppUserService concurrentService = new AppUserService(
                lockingRepo, encoder, staleCurrentUser, tokens, new SlidingWindowRateLimiter(() -> 1_000_000L));

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = pool.submit(() -> {
                try {
                    concurrentService.updateMe(
                            new UserRequest("arthur", "old@example.com", "Arthur", "secret-1", "old-password"),
                            "192.0.2.10");
                    return "OK";
                } finally {
                    if (rowLock.isHeldByCurrentThread()) rowLock.unlock();
                }
            });
            assertTrue(firstInsideLock.await(5, TimeUnit.SECONDS));
            Future<String> second = pool.submit(() -> {
                try {
                    concurrentService.updateMe(
                            new UserRequest("arthur", "old@example.com", "Arthur", "secret-2", "old-password"),
                            "192.0.2.11");
                    return "OK";
                } catch (BusinessException ex) {
                    return ex.getCode();
                } finally {
                    if (rowLock.isHeldByCurrentThread()) rowLock.unlock();
                }
            });

            assertEquals("OK", first.get(5, TimeUnit.SECONDS));
            assertEquals("CURRENT_PASSWORD_INVALID", second.get(5, TimeUnit.SECONDS));
            assertEquals("encoded-secret-1", committed.get().passwordHash());
            assertEquals(1, committed.get().passwordVersion());

            // A subsequent valid password change with the new password advances version strictly to 2.
            try {
                concurrentService.updateMe(
                        new UserRequest("arthur", "old@example.com", "Arthur", "secret-2", "secret-1"),
                        "192.0.2.12");
            } finally {
                if (rowLock.isHeldByCurrentThread()) rowLock.unlock();
            }
            assertEquals("encoded-secret-2", committed.get().passwordHash());
            assertEquals(2, committed.get().passwordVersion());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void emailUpdateNormalizesAndKeepsRefreshSession() {
        var updated = service.updateMe(new UserRequest(
                "ARTHUR", " New@Example.COM ", "New", null, "old-password"), "192.0.2.10");
        assertEquals("new@example.com", user.getEmail());
        assertEquals("encoded-old-password", user.getPasswordHash());
        assertEquals(0, user.getPasswordVersion());
        assertNull(updated.refreshToken());
        assertEquals(0, revoked);
    }

    @Test
    void profileOnlyUpdateNeedsNoPasswordAndCaseDifferenceIsNotRename() {
        service.updateMe(new UserRequest("ARTHUR", "old@example.com", "New", null, null), "192.0.2.10");
        assertEquals("arthur", user.getUsername());
        assertEquals("New", user.getDisplayName());
    }

    @Test
    void actualUsernameRenameIsRejected() {
        BusinessException error = assertThrows(BusinessException.class, () ->
                service.updateMe(new UserRequest("arthur-renamed", "old@example.com", "New", null, null), "192.0.2.10"));
        assertEquals("USERNAME_IMMUTABLE", error.getCode());
        assertEquals(0, saved);
    }
}
