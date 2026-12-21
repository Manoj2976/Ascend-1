package com.ascend.web;

import com.ascend.dto.AuthDtos.AuthResponse;
import com.ascend.dto.AuthDtos.LoginRequest;
import com.ascend.dto.AuthDtos.LoginResponse;
import com.ascend.dto.AuthDtos.ResendLoginOtpRequest;
import com.ascend.dto.AuthDtos.VerifyLoginOtpRequest;
import com.ascend.dto.AuthDtos.MessageResponse;
import com.ascend.dto.AuthDtos.RegisterRequest;
import com.ascend.dto.AuthDtos.RegisterResponse;
import com.ascend.dto.AuthDtos.ResendVerificationRequest;
import com.ascend.dto.AuthDtos.VerifyEmailRequest;
import com.ascend.dto.AuthDtos.ForgotPasswordRequest;
import com.ascend.dto.AuthDtos.ResetPasswordRequest;
import com.ascend.security.AuthRateLimiter;
import com.ascend.security.AuthRateLimiter.Bucket;
import com.ascend.service.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/**
 * Auth endpoints. All of them are rate limited per IP and per account
 * (see {@link AuthRateLimiter}); registration stays open and is protected
 * by those limits rather than being closed. Client IP comes from
 * {@link com.ascend.security.ClientIp}: Render appends to any client-sent
 * X-Forwarded-For, so that header is forgeable and must never key a limit.
 */
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {
    private final AuthService auth;
    private final AuthRateLimiter rateLimiter;

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public RegisterResponse register(@Valid @RequestBody RegisterRequest r, HttpServletRequest req) {
        rateLimiter.check(Bucket.REGISTER, com.ascend.security.ClientIp.of(req), r.email());
        RegisterResponse res = auth.register(r);
        rateLimiter.recordSuccess(Bucket.REGISTER, r.email());
        return res;
    }

    /** Step 1: email + password. May return otpRequired=true with no token. */
    @PostMapping("/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest r, HttpServletRequest req) {
        rateLimiter.check(Bucket.LOGIN, com.ascend.security.ClientIp.of(req), r.email());
        LoginResponse res = auth.login(r);
        rateLimiter.recordSuccess(Bucket.LOGIN, r.email());
        return res;
    }

    /** Step 2 (only when login OTP is enabled): emailed code -> JWT. */
    @PostMapping("/login/verify-otp")
    public AuthResponse verifyLoginOtp(@Valid @RequestBody(required = false) VerifyLoginOtpRequest r,
                                       HttpServletRequest req) {
        String email = r == null ? null : r.email();
        rateLimiter.check(Bucket.OTP_VERIFY, com.ascend.security.ClientIp.of(req), email);
        AuthResponse res = auth.verifyLoginOtp(email, r == null ? null : r.code());
        rateLimiter.recordSuccess(Bucket.OTP_VERIFY, email);
        rateLimiter.recordSuccess(Bucket.LOGIN, email);
        return res;
    }

    /** Resend the sign-in code; the password is re-checked server-side. */
    @PostMapping("/login/resend-otp")
    public MessageResponse resendLoginOtp(@Valid @RequestBody(required = false) ResendLoginOtpRequest r,
                                          HttpServletRequest req) {
        String email = r == null ? null : r.email();
        rateLimiter.check(Bucket.RESEND, com.ascend.security.ClientIp.of(req), email);
        return auth.resendLoginOtp(email, r == null ? null : r.password());
    }

    @PostMapping("/verify-email")
    public MessageResponse verifyEmail(@Valid @RequestBody(required = false) VerifyEmailRequest r,
                                       HttpServletRequest req) {
        String email = r == null ? null : r.email();
        rateLimiter.check(Bucket.OTP_VERIFY, com.ascend.security.ClientIp.of(req), email);
        MessageResponse res = auth.verifyEmail(email,
                r == null ? null : r.code(),
                r == null ? null : r.token());
        rateLimiter.recordSuccess(Bucket.OTP_VERIFY, email);
        return res;
    }

    /** Forgot password: generic 200 always (no account enumeration). */
    @PostMapping("/forgot-password")
    public MessageResponse forgotPassword(@Valid @RequestBody(required = false) ForgotPasswordRequest r,
                                          HttpServletRequest req) {
        String email = r == null ? null : r.email();
        rateLimiter.check(Bucket.PASSWORD_RESET_REQUEST, com.ascend.security.ClientIp.of(req), email);
        return auth.forgotPassword(email);
    }

    /** Redeem reset code/link + new password; existing sessions are invalidated. */
    @PostMapping("/reset-password")
    public MessageResponse resetPassword(@Valid @RequestBody ResetPasswordRequest r,
                                         HttpServletRequest req) {
        rateLimiter.check(Bucket.PASSWORD_RESET, com.ascend.security.ClientIp.of(req), r.email());
        MessageResponse res = auth.resetPassword(r.email(), r.code(), r.token(), r.newPassword());
        rateLimiter.recordSuccess(Bucket.PASSWORD_RESET, r.email());
        return res;
    }

    @PostMapping("/resend-verification")
    public MessageResponse resendVerification(@Valid @RequestBody(required = false) ResendVerificationRequest r,
                                              HttpServletRequest req) {
        String email = r == null ? null : r.email();
        rateLimiter.check(Bucket.RESEND, com.ascend.security.ClientIp.of(req), email);
        return auth.resendVerification(email);
    }
}
