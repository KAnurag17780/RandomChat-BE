package dev.randomchat.platform.auth.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * Request body for soft-deleting the authenticated user's account.
 * Requires current password confirmation.
 */
public record DeleteAccountRequest(
        @NotBlank(message = "Password is required")
        String password
) {}
