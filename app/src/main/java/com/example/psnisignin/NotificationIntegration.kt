package com.example.psnisignin

import android.content.Context
import java.util.concurrent.CopyOnWriteArraySet

/** Routes visitor lookups and notifications through the provider saved in Admin Settings. */
internal class NotificationIntegration(context: Context) {
    internal val teams = TeamsIntegration(context)

    fun refreshUsersAsync(database: DatabaseManager, logger: AppLogger) {
        when (AppConfig.notificationProvider) {
            NotificationProvider.SLACK -> SlackIntegration.refreshUsersAsync(database, logger)
            NotificationProvider.TEAMS -> teams.refreshUsersAsync(AppConfig.teamsSettings, database, logger)
        }
        cacheListeners.forEach { it() }
    }

    fun cachedRecipients(database: DatabaseManager): List<NotificationRecipient> {
        val scope = when (AppConfig.notificationProvider) {
            NotificationProvider.SLACK -> SlackIntegration.cacheScope().takeIf {
                AppConfig.SLACK_NOTIFICATIONS_ENABLED && AppConfig.SLACK_USER_GROUP.isNotBlank()
            }
            NotificationProvider.TEAMS -> teams.cacheScope(AppConfig.teamsSettings)
        }
        return scope?.let(database::cachedRecipients).orEmpty()
    }

    fun notifySuccessfulSignInAsync(
        firstName: String, lastName: String, timestamp: String, reason: String?,
        recipient: NotificationRecipient, logger: AppLogger
    ) {
        when (AppConfig.notificationProvider) {
            NotificationProvider.SLACK ->
                SlackIntegration.notifySuccessfulSignInAsync(firstName, lastName, timestamp, reason, recipient, logger)
            NotificationProvider.TEAMS -> teams.notifyAsync(
                AppConfig.teamsSettings, recipient, visitorNotification(firstName, lastName, timestamp, reason, recipient), logger
            )
        }
    }

    companion object {
        val cacheListeners = CopyOnWriteArraySet<() -> Unit>()
    }
}

internal fun visitorNotification(
    firstName: String, lastName: String, timestamp: String, reason: String?, recipient: NotificationRecipient
): String = buildString {
    append("Visitor $firstName $lastName signed in at $timestamp.")
    if (!reason.isNullOrBlank()) append(" Reason: $reason.")
    append(" Visiting: ${recipient.displayName}.")
}
