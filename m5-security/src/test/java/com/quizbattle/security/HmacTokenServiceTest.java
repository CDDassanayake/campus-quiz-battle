package com.quizbattle.security;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Optional;

class HmacTokenServiceTest {
    
    private static final String TEST_SECRET = "test-secret-key-32-chars-long";
    
    @Test
    void testIssueToken() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        String token = service.issueToken("alice");
        
        assertNotNull(token);
        assertFalse(token.isEmpty());
        assertTrue(token.contains("."));
    }
    
    @Test
    void testVerifyValidToken() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        String token = service.issueToken("alice");
        
        Optional<String> username = service.verify(token);
        assertTrue(username.isPresent());
        assertEquals("alice", username.get());
    }
    
    @Test
    void testVerifyNullToken() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        Optional<String> username = service.verify(null);
        assertFalse(username.isPresent());
    }
    
    @Test
    void testVerifyEmptyToken() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        Optional<String> username = service.verify("");
        assertFalse(username.isPresent());
    }
    
    @Test
    void testVerifyMalformedToken() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        Optional<String> username = service.verify("invalid-token");
        assertFalse(username.isPresent());
    }
    
    @Test
    void testVerifyTamperedToken() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        String token = service.issueToken("alice");
        
        // Deterministically tamper with the signature payload (index before trailing base64 padding bits)
        int tamperIndex = token.length() - 5;
        char originalChar = token.charAt(tamperIndex);
        char flipped = (originalChar == 'A') ? 'B' : 'A';
        String tampered = token.substring(0, tamperIndex) + flipped + token.substring(tamperIndex + 1);
        Optional<String> username = service.verify(tampered);
        assertFalse(username.isPresent());
    }
    
    @Test
    void testVerifyTokenFromDifferentSecret() {
        HmacTokenService service1 = new HmacTokenService(TEST_SECRET);
        HmacTokenService service2 = new HmacTokenService("different-secret");
        
        String token = service1.issueToken("alice");
        Optional<String> username = service2.verify(token);
        assertFalse(username.isPresent());
    }
    
    @Test
    void testIssueTokenNullUsername() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        assertThrows(IllegalArgumentException.class, () -> service.issueToken(null));
    }
    
    @Test
    void testIssueTokenEmptyUsername() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        assertThrows(IllegalArgumentException.class, () -> service.issueToken(""));
    }
    
    @Test
    void testCreateServiceNullSecret() {
        assertThrows(IllegalArgumentException.class, () -> new HmacTokenService(null));
    }
    
    @Test
    void testCreateServiceEmptySecret() {
        assertThrows(IllegalArgumentException.class, () -> new HmacTokenService(""));
    }
    
    @Test
    void testCreateServiceInvalidTtl() {
        assertThrows(IllegalArgumentException.class, () -> new HmacTokenService(TEST_SECRET, 0));
        assertThrows(IllegalArgumentException.class, () -> new HmacTokenService(TEST_SECRET, -1));
    }
    
    @Test
    void testTokenExpiry() throws Exception {
        HmacTokenService service = new HmacTokenService(TEST_SECRET, 1);

        // Issue a fresh token and verify it is accepted
        String freshToken = service.issueToken("alice");
        assertEquals(Optional.of("alice"), service.verify(freshToken));

        // Build an expired token signed with the same secret and format
        long expiredEpoch = java.time.Instant.now().getEpochSecond() - 5;
        String payload = "alice." + expiredEpoch;
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(
            TEST_SECRET.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
        var encoder = java.util.Base64.getUrlEncoder().withoutPadding();
        String sig = encoder.encodeToString(
            mac.doFinal(payload.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String expiredToken =
            encoder.encodeToString("alice".getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + "." + encoder.encodeToString(String.valueOf(expiredEpoch).getBytes(java.nio.charset.StandardCharsets.UTF_8))
            + "." + encoder.encodeToString(sig.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertTrue(service.verify(expiredToken).isEmpty());
    }
    
    @Test
    void testDifferentUsersGetDifferentTokens() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        
        String token1 = service.issueToken("alice");
        String token2 = service.issueToken("bob");
        
        assertNotEquals(token1, token2);
    }
    
    @Test
    void testSameUserGetsDifferentTokensEachTime() {
        HmacTokenService service = new HmacTokenService(TEST_SECRET);
        
        long firstSecond = java.time.Instant.now().getEpochSecond();
        String token1 = service.issueToken("alice");
        // Wait until the epoch second advances so expiry differs
        while (java.time.Instant.now().getEpochSecond() == firstSecond) {
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        String token2 = service.issueToken("alice");
        
        // Tokens should be different due to different expiry times
        assertNotEquals(token1, token2);
        
        // But both should verify correctly
        assertEquals("alice", service.verify(token1).orElse(null));
        assertEquals("alice", service.verify(token2).orElse(null));
    }
}
