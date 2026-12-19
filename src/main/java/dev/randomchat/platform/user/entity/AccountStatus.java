package dev.randomchat.platform.user.entity;

/**
 * Account-level status for a user.
 * <p>
 * ACTIVE    — normal operational state
 * SUSPENDED — temporarily restricted by moderation
 * DISABLED  — permanently deactivated
 * DELETED   — soft-deleted by user request
 */
public enum AccountStatus {
    ACTIVE,
    SUSPENDED,
    DISABLED,
    DELETED
}
