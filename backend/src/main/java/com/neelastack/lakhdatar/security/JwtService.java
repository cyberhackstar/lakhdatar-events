package com.neelastack.lakhdatar.security;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.JWTVerifier;
import com.neelastack.lakhdatar.config.AppProperties;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

@Service
public class JwtService {
    private final AppProperties.Jwt config;
    private final Algorithm algorithm;
    private final JWTVerifier verifier;

    public JwtService(AppProperties props) {
        config = props.jwt();
        if (config == null || config.secret() == null || config.secret().getBytes(StandardCharsets.UTF_8).length < 32)
            throw new IllegalStateException("JWT_SECRET must be at least 32 bytes");
        if (config.issuer() == null || config.issuer().isBlank() || config.audience() == null || config.audience().isBlank())
            throw new IllegalStateException("JWT_ISSUER and JWT_AUDIENCE are required");

        // Match the previous signer's key-length selection so existing sessions survive the rollout.
        byte[] key = config.secret().getBytes(StandardCharsets.UTF_8);
        algorithm = key.length >= 64 ? Algorithm.HMAC512(key)
                : key.length >= 48 ? Algorithm.HMAC384(key) : Algorithm.HMAC256(key);
        verifier = JWT.require(algorithm).withIssuer(config.issuer()).withAudience(config.audience())
                .withClaimPresence("exp").withClaimPresence("sub").build();
    }

    public String issueAccessToken(UserPrincipal principal) {
        Instant now = Instant.now();
        return JWT.create().withSubject(String.valueOf(principal.userId()))
                .withIssuer(config.issuer()).withAudience(config.audience())
                .withClaim("email", principal.email()).withClaim("role", principal.role())
                .withClaim("mfa", principal.mfaVerified())
                .withIssuedAt(now).withExpiresAt(now.plus(config.accessToken())).sign(algorithm);
    }

    public UserPrincipal parse(String token) {
        if (token == null || token.isBlank() || token.length() > 8192) return null;
        try {
            var claims = verifier.verify(token);
            if (claims.getExpiresAt() == null) return null;
            return new UserPrincipal(Long.valueOf(claims.getSubject()), claims.getClaim("email").asString(),
                    claims.getClaim("role").asString(), Boolean.TRUE.equals(claims.getClaim("mfa").asBoolean()));
        } catch (JWTVerificationException | IllegalArgumentException ex) {
            return null;
        }
    }
}
