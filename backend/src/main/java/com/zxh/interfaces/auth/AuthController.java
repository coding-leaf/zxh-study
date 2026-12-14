package com.zxh.interfaces.auth;

import com.zxh.application.auth.AuthService;
import com.zxh.domain.auth.AuthenticatedUser;
import com.zxh.domain.auth.UserRole;
import com.zxh.interfaces.common.ApiResponse;
import com.zxh.interfaces.common.AuthContextHolder;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

@RestController
@RequestMapping("/api/v1/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/register")
    public ResponseEntity<ApiResponse<RegisterResponse>> register(@Valid @RequestBody RegisterRequest request) {
        AuthService.RegisteredUser registered = authService.register(
                new AuthService.RegisterCommand(request.username(), request.email(), request.password())
        );
        RegisterResponse body = new RegisterResponse(
                registered.userId(),
                registered.username(),
                registered.email(),
                registered.role()
        );
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.ok(body));
    }

    @PostMapping("/login")
    public ApiResponse<LoginResponse> login(@Valid @RequestBody LoginRequest request) {
        AuthService.LoginResult result = authService.login(
                new AuthService.LoginCommand(request.username(), request.password())
        );
        return ApiResponse.ok(new LoginResponse(
                result.accessToken(),
                result.expiresAt(),
                result.userId(),
                result.username(),
                result.role()
        ));
    }

    @PostMapping("/revoke")
    public ApiResponse<Void> revoke() {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        authService.revokeAllTokens(currentUser);
        return ApiResponse.ok();
    }

    @GetMapping("/me")
    public ApiResponse<MeResponse> me() {
        AuthenticatedUser currentUser = AuthContextHolder.requireCurrentUser();
        return ApiResponse.ok(new MeResponse(
                currentUser.userId(),
                currentUser.role(),
                currentUser.institutionId()
        ));
    }

    public record RegisterRequest(
            @NotBlank @Size(min = 3, max = 64) String username,
            @NotBlank @Email @Size(max = 128) String email,
            @NotBlank @Size(min = 8, max = 72) String password
    ) {
    }

    public record RegisterResponse(
            long userId,
            String username,
            String email,
            UserRole role
    ) {
    }

    public record LoginRequest(
            @NotBlank String username,
            @NotBlank String password
    ) {
    }

    public record LoginResponse(
            String accessToken,
            Instant expiresAt,
            long userId,
            String username,
            UserRole role
    ) {
    }

    public record MeResponse(
            long userId,
            UserRole role,
            Long institutionId
    ) {
    }
}
