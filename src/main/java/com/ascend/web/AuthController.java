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
import com.ascend.service.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {
    private final AuthService auth;

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public RegisterResponse register(@Valid @RequestBody RegisterRequest r) {
        return auth.register(r);
    }

    /** Step 1: email + password. May return otpRequired=true with no token. */
    @PostMapping("/login")
    public LoginResponse login(@Valid @RequestBody LoginRequest r) {
        return auth.login(r);
    }

    /** Step 2 (only when login OTP is enabled): emailed code -> JWT. */
    @PostMapping("/login/verify-otp")
    public AuthResponse verifyLoginOtp(@RequestBody(required = false) VerifyLoginOtpRequest r) {
        return auth.verifyLoginOtp(r == null ? null : r.email(), r == null ? null : r.code());
    }

    /** Resend the sign-in code; the password is re-checked server-side. */
    @PostMapping("/login/resend-otp")
    public MessageResponse resendLoginOtp(@RequestBody(required = false) ResendLoginOtpRequest r) {
        return auth.resendLoginOtp(r == null ? null : r.email(), r == null ? null : r.password());
    }

    @PostMapping("/verify-email")
    public MessageResponse verifyEmail(@RequestBody(required = false) VerifyEmailRequest r) {
        return auth.verifyEmail(r == null ? null : r.email(),
                r == null ? null : r.code(),
                r == null ? null : r.token());
    }

    @PostMapping("/resend-verification")
    public MessageResponse resendVerification(@RequestBody(required = false) ResendVerificationRequest r) {
        return auth.resendVerification(r == null ? null : r.email());
    }
}
