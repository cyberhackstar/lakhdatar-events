package com.neelastack.lakhdatar.security;

import com.neelastack.lakhdatar.config.AppProperties;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JwtServiceTest {
    private static final UserPrincipal USER = new UserPrincipal(7L, "fixture@example.org", "ADMIN", true);

    private JwtService service(String secret, String issuer, String audience, long seconds) {
        AppProperties props = mock(AppProperties.class);
        when(props.jwt()).thenReturn(new AppProperties.Jwt(secret, Duration.ofSeconds(seconds),
                Duration.ofDays(1), issuer, audience));
        return new JwtService(props);
    }

    @Test void preservesIdentityAndMfaAcrossSupportedKeyLengths() {
        for (int length : new int[]{32, 48, 64, 80}) {
            var jwt = service("x".repeat(length), "old", "app", 120);
            assertEquals(USER, jwt.parse(jwt.issueAccessToken(USER)));
            var basic = new UserPrincipal(8L, "basic@example.org", "STAFF");
            assertEquals(basic, jwt.parse(jwt.issueAccessToken(basic)));
        }
    }

    @Test void rejectsExpiredMalformedAndUntrustedTokens() {
        String key = "x".repeat(48);
        var verifier = service(key, "old", "app", 120);
        assertNull(verifier.parse("bad"));
        assertNull(verifier.parse(null));
        assertNull(verifier.parse(service(key, "old", "app", -60).issueAccessToken(USER)));
        assertNull(verifier.parse(service(key, "other", "app", 60).issueAccessToken(USER)));
        assertNull(verifier.parse(service(key, "old", "other", 60).issueAccessToken(USER)));
        assertNull(verifier.parse(service("y".repeat(48), "old", "app", 60).issueAccessToken(USER)));
        assertThrows(IllegalStateException.class, () -> service("short", "old", "app", 60));
    }
}
