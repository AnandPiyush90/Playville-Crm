package com.playville.crm.auth.service;

import com.playville.crm.service.BranchEmailService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;

@Slf4j
@Service
@RequiredArgsConstructor
public class PasswordResetMailService {

    private final BranchEmailService branchEmailService;

    @Value("${app.frontend.base-url:http://localhost:4200}")
    private String frontendBaseUrl;

    @Value("${app.password-reset.ttl-minutes:15}")
    private int tokenTtlMinutes;

    /**
     * Runs on a background thread so the forgot-password response never depends on whether an account
     * exists or whether its branch email is configured. Failures are logged for staff to fix, never returned.
     */
    @Async
    public void sendPasswordResetEmail(Integer branchId, String email, String token) {
        if (branchId == null) {
            log.warn("Password reset email not sent: staff account has no branch to send from");
            return;
        }
        try {
            branchEmailService.send(branchId, email, "Reset your PlayVille CRM password", buildBody(token), null);
        } catch (Exception e) {
            log.warn("Password reset email could not be sent for branch {}: {}", branchId, e.getMessage());
        }
    }

    private String buildBody(String token) {
        String resetUrl = UriComponentsBuilder.fromUriString(frontendBaseUrl)
            .path("/reset-password")
            .queryParam("token", token)
            .build()
            .toUriString();

        return "Hello,\n\n"
                + "We received a request to reset the password for your PlayVille CRM account.\n\n"
                + "Reset your password using this secure link:\n"
                + resetUrl + "\n\n"
                + "This link expires in " + tokenTtlMinutes + " minutes and can be used only once.\n\n"
                + "If you did not request a password reset, you can safely ignore this email. "
                + "Your password will not change unless the link is used.\n\n"
                + "Regards,\n"
                + "PlayVille CRM Support";
    }
}
