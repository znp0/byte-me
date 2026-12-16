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

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.example.platform.checkout.CheckoutAdmissionGate;
import org.example.platform.security.BCryptPasswordHasher;
import org.example.platform.security.BulkheadPasswordHasher;
import org.example.platform.security.LocalRsaTokenIssuer;
import org.example.platform.security.LoginRateLimiter;
import org.example.service.PasswordHasher;
import org.example.service.TokenIssuer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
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
    PasswordHasher passwordHasher(
            @Value("${auth.password.bulkhead.enabled:true}") boolean bulkheadEnabled,
            @Value("${auth.password.bulkhead.max-concurrent:2}") int maxConcurrent,
            @Value("${auth.password.bulkhead.max-waiting:0}") int maxWaiting,
            @Value("${auth.password.bulkhead.acquire-timeout-ms:0}") long acquireTimeoutMs,
            @Value("${auth.password.bulkhead.retry-after-seconds:1}") long retryAfterSeconds) {
        PasswordHasher bcrypt = new BCryptPasswordHasher();
        if (!bulkheadEnabled) {
            return bcrypt;
        }
        return new BulkheadPasswordHasher(bcrypt, maxConcurrent, maxWaiting, acquireTimeoutMs, retryAfterSeconds);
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
    LoginRateLimiter loginRateLimiter(Clock clock, @Value("${auth.login.email-limit}") int email,
            @Value("${auth.login.ip-limit}") int ip, @Value("${auth.login.window-seconds}") long window) {
        return new LoginRateLimiter(clock, email, ip, window);
    }

    @Bean
    CheckoutAdmissionGate checkoutAdmissionGate(
            @Value("${order.checkout.admission.enabled:true}") boolean enabled,
            @Value("${order.checkout.admission.max-concurrent:8}") int maxConcurrent,
            @Value("${order.checkout.admission.max-waiting:32}") int maxWaiting,
            @Value("${order.checkout.admission.acquire-timeout-ms:2000}") long acquireTimeoutMs,
            @Value("${order.checkout.admission.retry-after-seconds:1}") long retryAfterSeconds,
            ObjectProvider<MeterRegistry> meterRegistry) {
        MeterRegistry registry = meterRegistry.getIfAvailable(SimpleMeterRegistry::new);
        if (!enabled) {
            return CheckoutAdmissionGate.disabled(registry);
        }
        return new CheckoutAdmissionGate(maxConcurrent, maxWaiting, acquireTimeoutMs, retryAfterSeconds, registry);
    }
}
