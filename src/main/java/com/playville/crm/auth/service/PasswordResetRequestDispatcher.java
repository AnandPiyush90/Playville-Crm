package com.playville.crm.auth.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

/**
 * Runs forgot-password requests off the request thread. The HTTP response is then identical in body,
 * status and timing whether or not the email belongs to an account, because the account lookup,
 * token write and email all happen afterwards.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PasswordResetRequestDispatcher {

    private final PasswordResetService passwordResetService;

    @Async
    public void dispatch(String email, String ipAddress) {
        try {
            passwordResetService.requestPasswordReset(email, ipAddress);
        } catch (Exception e) {
            log.warn("Password reset request could not be processed: {}", e.getMessage());
        }
    }
}
