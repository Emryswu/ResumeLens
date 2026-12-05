package com.arthur.jdragresume.service;

import com.arthur.jdragresume.dto.user.UserRequest;
import com.arthur.jdragresume.dto.user.UserResponse;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.BusinessException;
import com.arthur.jdragresume.exception.ErrorCode;
import com.arthur.jdragresume.exception.ResourceNotFoundException;

import java.util.Locale;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter.Key;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AppUserService {
    private static final long PASSWORD_WINDOW_MS = 15 * 60_000L;
    private static final int PASSWORD_IP_MAX = 50;
    private static final int PASSWORD_USER_MAX_FAILURES = 5;

    private final AppUserRepository appUserRepository;
    private final PasswordEncoder passwordEncoder;
    private final CurrentUserService currentUserService;
    private final RefreshTokenService refreshTokenService;
    private final SlidingWindowRateLimiter rateLimiter;

    public AppUserService(
            AppUserRepository appUserRepository,
            PasswordEncoder passwordEncoder,
            CurrentUserService currentUserService,
            RefreshTokenService refreshTokenService,
            SlidingWindowRateLimiter rateLimiter
    ) {
        this.appUserRepository = appUserRepository;
        this.passwordEncoder = passwordEncoder;
        this.currentUserService = currentUserService;
        this.refreshTokenService = refreshTokenService;
        this.rateLimiter = rateLimiter;
    }

    @Transactional(readOnly = true)
    public UserResponse findMe() {
        return UserResponse.from(currentUserService.getCurrentUser());
    }

    @Transactional
    public UpdatedUser updateMe(UserRequest request, String ip) {
        Long userId = currentUserService.getCurrentUserId();
        AppUser user = appUserRepository.findByIdForUpdate(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "current user no longer exists"));
        boolean passwordChanged = request.password() != null && !request.password().isBlank();
        String email = request.email().trim().toLowerCase(Locale.ROOT);
        boolean emailChanged = user.getEmail() == null || !user.getEmail().equalsIgnoreCase(email);
        if (emailChanged || passwordChanged) {
            Key ipKey = new Key("profile-password", ip, null);
            Key userKey = new Key("profile-password", null, "user:" + user.getId());
            if (!rateLimiter.tryAcquire(ipKey, PASSWORD_IP_MAX, PASSWORD_WINDOW_MS)
                    || !rateLimiter.tryAcquire(userKey, PASSWORD_USER_MAX_FAILURES, PASSWORD_WINDOW_MS)) {
                throw new BusinessException("AUTH_RATE_LIMITED", "尝试次数过多，请稍后再试");
            }
            if (request.currentPassword() == null || request.currentPassword().isBlank()
                    || !passwordEncoder.matches(request.currentPassword(), user.getPasswordHash())) {
                throw new BusinessException("CURRENT_PASSWORD_INVALID", "当前密码不正确，请重新输入");
            }
            rateLimiter.release(userKey);
        }
        String username = request.username().trim();
        if (user.getUsername() == null || !user.getUsername().trim().equalsIgnoreCase(username)) {
            throw new BusinessException("USERNAME_IMMUTABLE", "用户名不能修改");
        }
        if (emailChanged && appUserRepository.existsByEmail(email)) {
            throw new BusinessException("ACCOUNT_CONFLICT", "该邮箱已被其他账号使用");
        }
        user.setEmail(email);
        user.setDisplayName(request.displayName());
        if (passwordChanged) {
            user.setPasswordHash(passwordEncoder.encode(request.password()));
            user.incrementPasswordVersion();
        }
        AppUser savedUser = appUserRepository.save(user);
        if (passwordChanged) {
            refreshTokenService.revokeAllForUser(savedUser.getId());
            return new UpdatedUser(UserResponse.from(savedUser), refreshTokenService.issue(savedUser));
        }
        return new UpdatedUser(UserResponse.from(savedUser), null);
    }

    @Transactional(readOnly = true)
    public AppUser getEntity(Long id) {
        return appUserRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("user", id));
    }

    public record UpdatedUser(UserResponse user, RefreshTokenService.IssuedRefreshToken refreshToken) {
    }
}
