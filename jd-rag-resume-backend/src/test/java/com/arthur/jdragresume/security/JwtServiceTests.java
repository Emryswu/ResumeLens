package com.arthur.jdragresume.security;

import com.arthur.jdragresume.agent.MutableClock;
import com.arthur.jdragresume.entity.AppUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JwtServiceTests {
    private static final String SECRET = "0123456789abcdef0123456789abcdef";
    private final ObjectMapper mapper = new ObjectMapper();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-05T12:00:00Z"));

    private JwtService jwtService(long expirationMinutes) {
        JwtProperties properties = new JwtProperties();
        properties.setSecret(SECRET);
        properties.setExpirationMinutes(expirationMinutes);
        properties.setRefreshExpirationDays(7);
        return new JwtService(properties, mapper, clock);
    }

    private static AppUser user(long id, String username) {
        AppUser user = new AppUser();
        ReflectionTestUtils.setField(user, "id", id);
        user.setUsername(username);
        return user;
    }

    @Test
    void validRoundTripExtractsUsernameUserIdAndPasswordVersion() {
        JwtService service = jwtService(15);
        AppUser appUser = user(42L, "arthur");
        String token = service.generateToken(appUser);

        assertTrue(service.isTokenValid(token));
        assertEquals("arthur", service.extractUsername(token));
        assertEquals(42L, service.extractUserId(token));
        assertEquals(0, service.extractPasswordVersion(token));

        appUser.incrementPasswordVersion();
        String updatedToken = service.generateToken(appUser);
        assertEquals(1, service.extractPasswordVersion(updatedToken));
    }

    @Test
    void missingOrInvalidPasswordVersionReturnsNull() throws Exception {
        JwtService service = jwtService(15);
        long exp = clock.instant().plusSeconds(900).getEpochSecond();

        Map<String, Object> missingPv = new LinkedHashMap<>();
        missingPv.put("sub", "arthur");
        missingPv.put("uid", 42L);
        missingPv.put("exp", exp);
        assertNull(service.extractPasswordVersion(signRaw(missingPv)));

        Map<String, Object> negativePv = new LinkedHashMap<>();
        negativePv.put("sub", "arthur");
        negativePv.put("uid", 42L);
        negativePv.put("pv", -1);
        negativePv.put("exp", exp);
        assertNull(service.extractPasswordVersion(signRaw(negativePv)));

        Map<String, Object> stringPv = new LinkedHashMap<>();
        stringPv.put("sub", "arthur");
        stringPv.put("uid", 42L);
        stringPv.put("pv", "1");
        stringPv.put("exp", exp);
        assertNull(service.extractPasswordVersion(signRaw(stringPv)));

        Map<String, Object> floatPv = new LinkedHashMap<>();
        floatPv.put("sub", "arthur");
        floatPv.put("uid", 42L);
        floatPv.put("pv", 1.5);
        floatPv.put("exp", exp);
        assertNull(service.extractPasswordVersion(signRaw(floatPv)));
    }

    @Test
    void rejectsTamperedSignatureAndTamperedPayload() {
        JwtService service = jwtService(15);
        String token = service.generateToken(user(42L, "arthur"));
        String[] parts = token.split("\\.");
        assertEquals(3, parts.length);

        char last = parts[2].charAt(parts[2].length() - 1);
        char flipped = last == 'A' ? 'B' : 'A';
        String tamperedSig = parts[0] + "." + parts[1] + "." + parts[2].substring(0, parts[2].length() - 1) + flipped;
        assertFalse(service.isTokenValid(tamperedSig));

        String forgedPayload = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"sub\":\"admin\",\"uid\":1,\"exp\":9999999999}".getBytes(StandardCharsets.UTF_8));
        assertFalse(service.isTokenValid(parts[0] + "." + forgedPayload + "." + parts[2]));
    }

    @Test
    void rejectsExpiredTokenAtAndPastExpiryBoundary() {
        JwtService service = jwtService(15);
        String token = service.generateToken(user(42L, "arthur"));

        clock.advance(Duration.ofMinutes(15).minusSeconds(1));
        assertTrue(service.isTokenValid(token), "token remains valid 1 second before exp");

        clock.advance(Duration.ofSeconds(1));
        assertFalse(service.isTokenValid(token), "token expires when current second equals exp");

        clock.advance(Duration.ofSeconds(30));
        assertFalse(service.isTokenValid(token));
    }

    @Test
    void rejectsMalformedSegmentCounts() {
        JwtService service = jwtService(15);
        for (String malformed : new String[] {"", "single", "header.payload", "a.b.", "a.b.c.d", "not-base64.?.sig"}) {
            assertFalse(service.isTokenValid(malformed), malformed);
            assertThrows(IllegalArgumentException.class, () -> service.extractUserId(malformed), malformed);
            assertThrows(IllegalArgumentException.class, () -> service.extractUsername(malformed), malformed);
        }
    }

    @Test
    void missingOrNonNumericOrNonPositiveUidReturnsNullUserId() throws Exception {
        JwtService service = jwtService(15);
        long exp = clock.instant().plusSeconds(900).getEpochSecond();

        Map<String, Object> missingUid = new LinkedHashMap<>();
        missingUid.put("sub", "arthur");
        missingUid.put("exp", exp);
        String missingToken = signRaw(missingUid);
        assertTrue(service.isTokenValid(missingToken));
        assertNull(service.extractUserId(missingToken));

        Map<String, Object> stringUid = new LinkedHashMap<>();
        stringUid.put("sub", "arthur");
        stringUid.put("uid", "42");
        stringUid.put("exp", exp);
        String stringToken = signRaw(stringUid);
        assertTrue(service.isTokenValid(stringToken));
        assertNull(service.extractUserId(stringToken));

        Map<String, Object> zeroUid = new LinkedHashMap<>();
        zeroUid.put("sub", "arthur");
        zeroUid.put("uid", 0);
        zeroUid.put("exp", exp);
        assertNull(service.extractUserId(signRaw(zeroUid)));
    }

    @Test
    void rejectsShortAndBlankJwtSecrets() {
        Validator validator = Validation.buildDefaultValidatorFactory().getValidator();
        for (String badSecret : new String[] {null, "", "   ", "31-bytes-secret-0123456789abcde"}) {
            JwtProperties properties = new JwtProperties();
            properties.setSecret(badSecret);
            properties.setExpirationMinutes(15);
            properties.setRefreshExpirationDays(7);
            assertFalse(validator.validate(properties).isEmpty(), "must reject secret: " + badSecret);
        }
    }

    private String signRaw(Map<String, Object> payload) throws Exception {
        var encoder = Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String body = encoder.encodeToString(mapper.writeValueAsBytes(payload));
        String unsigned = header + "." + body;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String sig = encoder.encodeToString(mac.doFinal(unsigned.getBytes(StandardCharsets.UTF_8)));
        return unsigned + "." + sig;
    }
}
