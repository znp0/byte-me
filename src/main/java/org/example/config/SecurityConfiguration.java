package org.example.config;
import jakarta.servlet.DispatcherType;
import java.util.List;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.http.HttpMethod;
import org.springframework.core.env.Environment;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.*;
import org.springframework.core.annotation.Order;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.example.platform.security.*;
import org.example.common.ApiError;
import org.example.shared.api.Role;
import org.example.shared.api.AuthenticatedUser;
@Configuration
public class SecurityConfiguration {
    private static final String[] DOCS = {
            "/openapi.yaml", "/swagger-ui.html", "/swagger-ui/**",
            "/v3/api-docs", "/v3/api-docs/swagger-config", "/v3/api-docs.yaml"
    };

    @Bean @Order(1) SecurityFilterChain publicAuth(HttpSecurity http,LoginRateLimiter limiter,ObjectMapper json) throws Exception {
        var paths = PathPatternRequestMatcher.withDefaults();
        return http.securityMatchers(routes -> routes.requestMatchers(
                paths.matcher(HttpMethod.POST, "/api/auth/register"),
                paths.matcher(HttpMethod.POST, "/api/auth/token")))
          .csrf(csrf->csrf.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
          .authorizeHttpRequests(auth->auth.anyRequest().permitAll())
          .addFilterBefore(new LoginIpFilter(limiter,json),UsernamePasswordAuthenticationFilter.class).build();
    }
    @Bean @Order(2)
    SecurityFilterChain protectedApi(HttpSecurity http, ObjectMapper json, Environment environment) throws Exception {
        http.headers(headers -> headers.contentSecurityPolicy(csp -> csp.policyDirectives(
                "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'")));
        http.authorizeHttpRequests(auth -> {
            if (!environment.matchesProfiles("prod")) {
                auth.requestMatchers(HttpMethod.GET, DOCS).permitAll();
            }
            auth.dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.GET, "/actuator/health").permitAll()
                .requestMatchers(HttpMethod.GET, "/actuator/metrics/hikaricp.connections.pending",
                        "/actuator/metrics/http.server.requests").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/foods", "/api/foods/search", "/api/foods/{id}").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/foods").hasRole("ADMIN")
                .requestMatchers(HttpMethod.PUT, "/api/foods/{id}").hasRole("ADMIN")
                .requestMatchers(HttpMethod.DELETE, "/api/foods/{id}").hasRole("ADMIN")
                .requestMatchers(HttpMethod.GET, "/api/cart").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.POST, "/api/cart/items").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.PUT, "/api/cart/items/{cartItemId}").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.DELETE, "/api/cart/items/{cartItemId}").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.POST, "/api/orders").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.DELETE, "/api/orders/{orderId}").hasRole("CUSTOMER")
                .requestMatchers(HttpMethod.POST, "/api/orders/{orderId}/confirm").hasRole("EMPLOYEE")
                .requestMatchers(HttpMethod.PUT, "/api/orders/{orderId}/status").hasRole("EMPLOYEE")
                .requestMatchers(HttpMethod.GET, "/api/orders", "/api/orders/{orderId}")
                    .hasAnyRole("CUSTOMER", "EMPLOYEE")
                .anyRequest().denyAll();
        });
        return http.csrf(csrf->csrf.disable()).sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
          .oauth2ResourceServer(resource->resource.jwt(jwt->jwt.jwtAuthenticationConverter(token->{
              Role role=Role.valueOf(token.getClaimAsString("role"));
              return UsernamePasswordAuthenticationToken.authenticated(new AuthenticatedUser(token.getSubject(),role),"",
                  List.of(new SimpleGrantedAuthority("ROLE_"+role.name())));
          })).authenticationEntryPoint((r,s,e)->{
              s.setStatus(401);s.setContentType("application/json");s.setHeader("WWW-Authenticate","Bearer");s.setHeader("Cache-Control","no-store");
              json.writeValue(s.getOutputStream(),new ApiError(401,"UNAUTHENTICATED","Cần token hợp lệ.",r.getRequestURI()));
          }).accessDeniedHandler((r,s,e)->{
              s.setStatus(403);s.setContentType("application/json");s.setHeader("Cache-Control","no-store");
              json.writeValue(s.getOutputStream(),new ApiError(403,"FORBIDDEN","Không có quyền truy cập.",r.getRequestURI()));
          })).build();
    }
}
