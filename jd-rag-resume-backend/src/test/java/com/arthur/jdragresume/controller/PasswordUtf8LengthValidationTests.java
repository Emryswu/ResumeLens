package com.arthur.jdragresume.controller;

import com.arthur.jdragresume.dto.auth.LoginRequest;
import com.arthur.jdragresume.dto.auth.RegisterRequest;
import com.arthur.jdragresume.dto.user.UserRequest;
import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.exception.GlobalExceptionHandler;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.arthur.jdragresume.security.CurrentUserService;
import com.arthur.jdragresume.security.JwtProperties;
import com.arthur.jdragresume.security.JwtService;
import com.arthur.jdragresume.security.SlidingWindowRateLimiter;
import com.arthur.jdragresume.service.AppUserService;
import com.arthur.jdragresume.service.AuthService;
import com.arthur.jdragresume.service.RefreshTokenService;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PasswordUtf8LengthValidationTests {
    private static final String CHINESE_25 = "密".repeat(25); // 25 UTF-16 chars, 75 UTF-8 bytes
    private static final String CHINESE_24 = "密".repeat(24); // 24 UTF-16 chars, 72 UTF-8 bytes
    private static final String EMOJI_19 = "😀".repeat(19);  // 38 UTF-16 chars, 76 UTF-8 bytes
    private static final String EMOJI_18 = "😀".repeat(18);  // 36 UTF-16 chars, 72 UTF-8 bytes
    private static final String ASCII_72 = "a".repeat(72);    // 72 UTF-16 chars, 72 UTF-8 bytes

    private MockMvc mockMvc;
    private AppUser existingUser;

    @BeforeEach
    void setUp() {
        PasswordEncoder passwordEncoder = new BCryptPasswordEncoder();
        AppUserRepository userRepository = mock(AppUserRepository.class);
        when(userRepository.existsByUsername(any())).thenReturn(false);
        when(userRepository.existsByEmail(any())).thenReturn(false);
        when(userRepository.save(any())).thenAnswer(invocation -> {
            AppUser saved = invocation.getArgument(0);
            if (saved.getId() == null) {
                ReflectionTestUtils.setField(saved, "id", 101L);
            }
            return saved;
        });

        existingUser = new AppUser();
        ReflectionTestUtils.setField(existingUser, "id", 7L);
        existingUser.setUsername("arthur");
        existingUser.setEmail("arthur@example.com");
        existingUser.setDisplayName("Arthur");
        existingUser.setPasswordHash(passwordEncoder.encode("secret123"));
        when(userRepository.findByIdForUpdate(7L)).thenReturn(java.util.Optional.of(existingUser));

        JwtProperties jwtProperties = new JwtProperties();
        jwtProperties.setSecret("0123456789abcdef0123456789abcdef");
        jwtProperties.setExpirationMinutes(15);
        jwtProperties.setRefreshExpirationDays(7);
        JwtService jwtService = new JwtService(jwtProperties, new com.fasterxml.jackson.databind.ObjectMapper(),
                Clock.system(ZoneId.of("Asia/Shanghai")));

        RefreshTokenService refreshTokenService = mock(RefreshTokenService.class);
        when(refreshTokenService.issue(any())).thenReturn(
                new RefreshTokenService.IssuedRefreshToken("refresh-tok", LocalDateTime.of(2026, 12, 12, 0, 0)));

        AuthService authService = new AuthService(userRepository, passwordEncoder, jwtService, jwtProperties, refreshTokenService);
        CurrentUserService currentUserService = mock(CurrentUserService.class);
        when(currentUserService.getCurrentUserId()).thenReturn(existingUser.getId());
        when(currentUserService.getCurrentUser()).thenReturn(existingUser);
        AppUserService appUserService = new AppUserService(userRepository, passwordEncoder, currentUserService,
                refreshTokenService, new SlidingWindowRateLimiter(() -> 1000L));

        ClientIpResolver ipResolver = new ClientIpResolver("");
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(() -> 1000L);
        mockMvc = MockMvcBuilders.standaloneSetup(
                        new AuthController(authService, jwtProperties, limiter, ipResolver, 100, 120, 20, 15, 8, 30),
                        new AppUserController(appUserService, jwtProperties, ipResolver))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void registerRejectsPasswordsOver72Utf8BytesWith400InsteadOf500() throws Exception {
        for (String tooLong : new String[] {CHINESE_25, EMOJI_19}) {
            mockMvc.perform(post("/api/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"username":"newuser","email":"new@example.com","displayName":"New","password":"%s"}
                                    """.formatted(tooLong)))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.data.password").exists());
        }
    }

    @Test
    void registerAllowsPasswordsUpTo72Utf8Bytes() throws Exception {
        for (String allowed : new String[] {CHINESE_24, EMOJI_18, ASCII_72}) {
            mockMvc.perform(post("/api/auth/register")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("""
                                    {"username":"newuser","email":"new@example.com","displayName":"New","password":"%s"}
                                    """.formatted(allowed)))
                    .andExpect(status().isCreated());
        }
    }

    @Test
    void updateMeRejectsPasswordsOver72Utf8BytesWith400InsteadOf500() throws Exception {
        mockMvc.perform(put("/api/users/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"arthur","email":"arthur@example.com","displayName":"Arthur","password":"%s","currentPassword":"secret123"}
                                """.formatted(CHINESE_25)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.data.password").exists());

        mockMvc.perform(put("/api/users/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"arthur","email":"arthur@example.com","displayName":"Arthur","password":"newpassword","currentPassword":"%s"}
                                """.formatted(CHINESE_25)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.data.currentPassword").exists());
    }

    @Test
    void updateMeAllows24ChineseCharPassword() throws Exception {
        mockMvc.perform(put("/api/users/me")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"arthur","email":"arthur@example.com","displayName":"Arthur","password":"%s","currentPassword":"secret123"}
                                """.formatted(CHINESE_24)))
                .andExpect(status().isOk());
    }

    @Test
    void loginRejectsPasswordsOver72Utf8BytesWith400() throws Exception {
        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"username":"arthur","password":"%s"}
                                """.formatted(CHINESE_25)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.data.password").exists());
    }

    @Test
    void beanValidationEnforcesUtf8ByteCeilingAcrossPasswordDtos() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        assertFalse(validator.validate(new RegisterRequest("arthur", "a@example.com", "Arthur", CHINESE_25)).isEmpty());
        assertTrue(validator.validate(new RegisterRequest("arthur", "a@example.com", "Arthur", CHINESE_24)).isEmpty());
        assertTrue(validator.validate(new RegisterRequest("arthur", "a@example.com", "Arthur", ASCII_72)).isEmpty());

        assertFalse(validator.validate(new UserRequest("arthur", "a@example.com", "Arthur", CHINESE_25, "secret123")).isEmpty());
        assertFalse(validator.validate(new UserRequest("arthur", "a@example.com", "Arthur", null, CHINESE_25)).isEmpty());
        assertTrue(validator.validate(new UserRequest("arthur", "a@example.com", "Arthur", CHINESE_24, "secret123")).isEmpty());
        assertTrue(validator.validate(new UserRequest("arthur", "a@example.com", "Arthur", null, null)).isEmpty());

        assertFalse(validator.validate(new LoginRequest("arthur", EMOJI_19)).isEmpty());
        assertTrue(validator.validate(new LoginRequest("arthur", EMOJI_18)).isEmpty());
    }
}
