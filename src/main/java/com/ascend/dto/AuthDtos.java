package com.ascend.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public final class AuthDtos {
    private AuthDtos() {}

    public record RegisterRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 8, max = 100) String password,
            @Size(max = 80) String name) {
    }

    public record LoginRequest(@NotBlank @Size(max = 254) String email, @NotBlank @Size(max = 100) String password) {
    }

    public record AuthResponse(String token, String email, String name) {
    }

    /**
     * Login step 1 result. When login OTP is disabled this carries the JWT
     * (otpRequired=false), exactly as before. When it is enabled and the
     * password was correct, token/name are null and otpRequired=true: no JWT
     * exists until POST /api/auth/login/verify-otp succeeds.
     */
    public record LoginResponse(String token, String email, String name,
                                boolean otpRequired, String message) {
    }

    // No validation annotations: anything missing/wrong gets the same generic
    // INVALID_OR_EXPIRED_TOKEN answer.
    public record VerifyLoginOtpRequest(@Size(max = 254) String email, @Size(max = 32) String code) {
    }

    /** Resending a sign-in code re-checks the password first. */
    public record ResendLoginOtpRequest(@Size(max = 254) String email, @Size(max = 100) String password) {
    }

    /** Register no longer logs you in: the account must verify its email first. */
    public record RegisterResponse(boolean verificationRequired, String email, String message) {
    }

    // OTP is primary: {email, code}. The emailed link's {token} is also accepted.
    // No validation annotations: anything missing/wrong gets the same generic
    // INVALID_OR_EXPIRED_TOKEN answer.
    public record VerifyEmailRequest(@Size(max = 254) String email, @Size(max = 32) String code, @Size(max = 512) String token) {
    }

    // No @Email here either: resend always answers the same generic 200,
    // whatever address is sent, so it cannot be used to probe accounts.
    public record ResendVerificationRequest(@Size(max = 254) String email) {
    }

    // No @Email: forgot-password always answers the same generic 200,
    // whatever address is sent, so it cannot be used to probe accounts.
    public record ForgotPasswordRequest(@Size(max = 254) String email) {
    }

    /**
     * Redeem a reset challenge: {email, code, newPassword} is primary; the
     * emailed link's {token, newPassword} also works. The new password gets
     * exactly the registration validation (8-100 chars); it is checked
     * before the code is redeemed, so a weak password never burns a code.
     */
    public record ResetPasswordRequest(@Size(max = 254) String email, @Size(max = 32) String code, @Size(max = 512) String token,
                                       @NotBlank @Size(min = 8, max = 100) String newPassword) {
    }

    public record MessageResponse(String message) {
    }
}
