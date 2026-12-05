package com.arthur.jdragresume.security;

import com.arthur.jdragresume.entity.AppUser;
import com.arthur.jdragresume.repository.AppUserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = JwtAuthenticationFilterTests.ProtectedProbeController.class)
@Import({
        SecurityConfig.class,
        JwtAuthenticationFilter.class,
        SecurityProblemSupport.class,
        JwtService.class,
        JwtAuthenticationFilterTests.ProtectedProbeController.class,
        JwtAuthenticationFilterTests.TestBeans.class
})
@TestPropertySource(properties = {
        "app.jwt.secret=test-secret-for-password-version-filter-0123456789",
        "app.jwt.expiration-minutes=15",
        "app.jwt.refresh-expiration-days=7",
        "app.security.trusted-origins=http://localhost:3000"
})
class JwtAuthenticationFilterTests {
    private static final String SECRET = "test-secret-for-password-version-filter-0123456789";

    @Autowired private MockMvc mvc;
    @Autowired private JwtService jwtService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private AtomicReference<AppUser> storedUser;

    @BeforeEach
    void resetUser() {
        AppUser user = new AppUser();
        ReflectionTestUtils.setField(user, "id", 7L);
        user.setUsername("arthur");
        user.setPasswordHash("encoded-old");
        user.setPasswordVersion(0);
        storedUser.set(user);
    }

    @Test
    void tokenIssuedBeforePasswordChangeIsRejectedWith401WhileNewTokenSucceeds() throws Exception {
        String oldToken = jwtService.generateToken(storedUser.get());

        mvc.perform(get("/test/protected-probe").header("Authorization", "Bearer " + oldToken))
                .andExpect(status().isOk())
                .andExpect(content().string("ok"));

        storedUser.get().setPasswordHash("encoded-new");
        storedUser.get().incrementPasswordVersion();

        mvc.perform(get("/test/protected-probe").header("Authorization", "Bearer " + oldToken))
                .andExpect(status().isUnauthorized());

        String newToken = jwtService.generateToken(storedUser.get());
        mvc.perform(get("/test/protected-probe").header("Authorization", "Bearer " + newToken))
                .andExpect(status().isOk())
                .andExpect(content().string("ok"));
    }

    @Test
    void tokenMissingPasswordVersionClaimIsRejectedWith401() throws Exception {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", "arthur");
        payload.put("uid", 7L);
        payload.put("exp", Instant.now().plusSeconds(900).getEpochSecond());
        String header = encoder.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String body = encoder.encodeToString(objectMapper.writeValueAsBytes(payload));
        String unsigned = header + "." + body;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = encoder.encodeToString(mac.doFinal(unsigned.getBytes(StandardCharsets.UTF_8)));

        mvc.perform(get("/test/protected-probe").header("Authorization", "Bearer " + unsigned + "." + sig))
                .andExpect(status().isUnauthorized());
    }

    @RestController
    static class ProtectedProbeController {
        @GetMapping("/test/protected-probe")
        String ok() {
            return "ok";
        }
    }

    @TestConfiguration
    static class TestBeans {
        @Bean
        java.time.Clock clock() {
            return java.time.Clock.systemUTC();
        }

        @Bean
        AtomicReference<AppUser> storedUser() {
            return new AtomicReference<>();
        }

        @Bean
        AppUserRepository appUserRepository(AtomicReference<AppUser> storedUser) {
            return (AppUserRepository) Proxy.newProxyInstance(
                    AppUserRepository.class.getClassLoader(),
                    new Class<?>[]{AppUserRepository.class},
                    (proxy, method, args) -> switch (method.getName()) {
                        case "findById" -> {
                            AppUser user = storedUser.get();
                            yield user != null && Long.valueOf(7L).equals(args[0]) ? Optional.of(user) : Optional.empty();
                        }
                        case "toString" -> "FakeAppUserRepository";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> throw new UnsupportedOperationException(method.getName());
                    }
            );
        }
    }
}
