package org.example.platform.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.util.Base64;
import java.util.Locale;

import org.example.platform.security.BCryptPasswordHasher;
import org.example.platform.security.ClientIpResolver;
import org.example.platform.security.InMemoryLoginRateLimitStore;
import org.example.platform.security.LocalRsaTokenIssuer;
import org.example.platform.security.LoginRateLimitStore;
import org.example.platform.security.LoginRateLimiter;
import org.example.platform.security.RedisLoginRateLimitStore;
import org.example.service.PasswordHasher;
import org.example.service.TokenIssuer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import com.nimbusds.jose.jwk.RSAKey;

@Configuration
public class AdapterConfiguration {
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    PasswordHasher passwordHasher() {
        return new BCryptPasswordHasher();
    }

    @Bean
    RSAKey rsaKey(@Value("${auth.private-key-file}") String privateFile,
            @Value("${auth.public-key-file}") String publicFile) throws Exception {
        var factory = KeyFactory.getInstance("RSA");
        var pub = (RSAPublicKey) factory.generatePublic(new X509EncodedKeySpec(pem(publicFile)));
        var priv = (RSAPrivateKey) factory.generatePrivate(new PKCS8EncodedKeySpec(pem(privateFile)));
        if (!pub.getModulus().equals(priv.getModulus()))
            throw new IllegalArgumentException("Cặp khóa RSA không khớp");
        return new RSAKey.Builder(pub).privateKey(priv).build();
    }

    private static byte[] pem(String file) throws Exception {
        return Base64.getDecoder()
                .decode(Files.readString(Path.of(file)).replaceAll("-----[^\\n]+-----", "").replaceAll("\\s", ""));
    }

    @Bean
    TokenIssuer tokenIssuer(RSAKey key, Clock clock, @Value("${auth.ttl-seconds}") long ttl) {
        return new LocalRsaTokenIssuer(key, clock, ttl);
    }

    @Bean
    JwtDecoder jwtDecoder(RSAKey key, Clock clock) throws Exception {
        var decoder = NimbusJwtDecoder.withPublicKey(key.toRSAPublicKey()).signatureAlgorithm(SignatureAlgorithm.RS256)
                .build();
        decoder.setJwtValidator(jwt -> {
            try {
                var issued = jwt.getIssuedAt();
                var expiry = jwt.getExpiresAt();
                var now = clock.instant();
                if (issued == null || expiry == null || issued.isAfter(now) || !expiry.isAfter(issued)
                        || !now.isBefore(expiry)
                        || jwt.getSubject() == null || jwt.getSubject().isBlank()
                        || !LocalRsaTokenIssuer.ISSUER.equals(jwt.getClaimAsString("iss"))
                        || !jwt.getAudience().contains(LocalRsaTokenIssuer.AUDIENCE)
                        || (jwt.getNotBefore() != null && now.isBefore(jwt.getNotBefore())))
                    throw new IllegalArgumentException();
                org.example.shared.api.Role.valueOf(jwt.getClaimAsString("role"));
                return OAuth2TokenValidatorResult.success();
            } catch (RuntimeException e) {
                return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token", "JWT không hợp lệ", null));
            }
        });
        return decoder;
    }

    @Bean
    LoginRateLimitStore loginRateLimitStore(
            Clock clock,
            @Value("${auth.login.store:memory}") String storeType,
            @Value("${auth.login.key-prefix:byteme:login:rl}") String keyPrefix,
            ObjectProvider<StringRedisTemplate> redisTemplate) {
        String normalized = storeType == null ? "memory" : storeType.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "memory" -> new InMemoryLoginRateLimitStore(clock);
            case "redis" -> {
                StringRedisTemplate template = redisTemplate.getIfAvailable();
                if (template == null) {
                    throw new IllegalStateException(
                            "auth.login.store=redis requires a configured StringRedisTemplate bean");
                }
                yield new RedisLoginRateLimitStore(template, keyPrefix);
            }
            default -> throw new IllegalArgumentException(
                    "Unsupported auth.login.store value: " + storeType + " (expected 'memory' or 'redis')");
        };
    }

    @Bean
    LoginRateLimiter loginRateLimiter(
            LoginRateLimitStore store,
            @Value("${auth.login.email-limit}") int email,
            @Value("${auth.login.ip-limit}") int ip,
            @Value("${auth.login.window-seconds}") long window) {
        return new LoginRateLimiter(store, email, ip, window);
    }

    @Bean
    ClientIpResolver clientIpResolver(@Value("${auth.login.trusted-proxies:}") String trustedProxies) {
        return ClientIpResolver.fromCsv(trustedProxies);
    }
}
