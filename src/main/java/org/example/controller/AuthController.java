package org.example.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.example.dto.*;
import org.example.service.*;
import org.example.platform.security.LoginRateLimiter;

@Tag(name = "Auth")
@ApiResponse(responseCode = "400", ref = "#/components/responses/BadRequest")
@ApiResponse(responseCode = "415", ref = "#/components/responses/UnsupportedMediaType")
@ApiResponse(responseCode = "500", ref = "#/components/responses/InternalServerError")
@RestController
public class AuthController {
    private final RegisterService register;
    private final LoginService login;
    private final LoginRateLimiter limiter;

    public AuthController(RegisterService register, LoginService login, LoginRateLimiter limiter) {
        this.register = register;
        this.login = login;
        this.limiter = limiter;
    }

    @Operation(operationId = "registerCustomer", summary = "Đăng ký tài khoản CUSTOMER",
            description = """
                    Tạo CUSTOMER/ACTIVE, không cấp JWT. fullName/email/phone được trim; email chuyển về chữ
                    thường. Password giữ nguyên và confirmPassword phải khớp chính xác, nếu không trả 400
                    PASSWORD_MISMATCH. Email hoặc phone đã dùng trả 409 ACCOUNT_CONFLICT; đầu vào sai trả 400
                    VALIDATION_ERROR.
                    """)
    @ApiResponse(responseCode = "201", description = "Tạo thành công", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", schema = @Schema(type = "string", example = "no-store")))
    @ApiResponse(responseCode = "409", ref = "#/components/responses/Conflict")
    @PostMapping(path = "/api/auth/register", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<AccountRecord> register(@RequestBody RegisterRequest request) {
        var result = register.register(new RegisterCommand(request.fullName(), request.email(), request.phone(), request.password(), request.confirmPassword()));
        return ResponseEntity.status(201).cacheControl(CacheControl.noStore()).body(result);
    }

    @Operation(operationId = "issueAccessToken", summary = "Đăng nhập và cấp Bearer JWT",
            description = """
                    Email được trim và chuyển về chữ thường; password giữ nguyên. Sai email hoặc password trả 401
                    INVALID_CREDENTIALS; chỉ sau khi password đúng mới kiểm tra trạng thái tài khoản,
                    INACTIVE/LOCKED trả 403 ACCOUNT_NOT_ACTIVE. Quota mặc định 100 request/IP và 10
                    request/email đã chuẩn hóa trong cửa sổ 900 giây, cấu hình được qua auth.login (hỗ trợ
                    auth.login.store=memory cho single-node hoặc redis cho multi-replica và
                    auth.login.trusted-proxies để lấy IP thật an toàn sau reverse proxy). Quota IP tính
                    trước khi đọc body; quota email tính sau khi email/password hợp lệ về định dạng; cả đăng nhập
                    thành công và sai credentials đều tiêu quota. Vượt quota trả 429 LOGIN_RATE_LIMITED và Retry-After. JWT RS256 có TTL mặc định 5400 giây (auth.ttl-seconds); chưa có
                    refresh/logout/revocation.
                    """)
    @ApiResponse(responseCode = "200", description = "Thành công", useReturnTypeSchema = true,
            headers = @Header(name = "Cache-Control", schema = @Schema(type = "string", example = "no-store")))
    @ApiResponse(responseCode = "401", ref = "#/components/responses/Unauthorized")
    @ApiResponse(responseCode = "403", ref = "#/components/responses/Forbidden")
    @ApiResponse(responseCode = "429", ref = "#/components/responses/TooManyRequests")
    @PostMapping(path = "/api/auth/token", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<TokenResponse> login(@RequestBody LoginRequest request) {
        String email = AuthValidation.email(request.email());
        AuthValidation.password(request.password(), "password", 1);
        limiter.email(email);
        var result = login.login(new LoginCommand(email, request.password()));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new TokenResponse(result.token().value(), "Bearer", result.token().expiresIn(), result.user()));
    }
}
