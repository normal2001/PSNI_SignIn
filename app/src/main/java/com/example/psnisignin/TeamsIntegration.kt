package com.example.psnisignin

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.Executors

internal class TeamsIntegration(context: Context) {
    val account = TeamsAccount(context)
    private val executor = Executors.newSingleThreadExecutor()

    fun cacheScope(settings: TeamsSettings): String? =
        account.identity(settings.connection)?.let { cacheScope(settings, it) }

    private fun cacheScope(settings: TeamsSettings, identity: TeamsAccount.Identity): String? =
        if (settings.enabled && settings.hostTeamId.isNotBlank()) {
            "teams:${identity.connection.tenantId}:${identity.connection.clientId}:${identity.userId}:${settings.hostTeamId}"
        } else null

    fun refreshUsersAsync(settings: TeamsSettings, database: DatabaseManager, logger: AppLogger) {
        val identity = account.identity(settings.connection) ?: return
        val scope = cacheScope(settings, identity) ?: return
        executor.execute {
            try {
                val users = teamMembers(settings.hostTeamId, identity)
                database.replaceRecipients(scope, users)
                logger.audit("teams-cache-refreshed", "users=${users.size}")
                NotificationIntegration.cacheListeners.forEach { it() }
            } catch (e: Exception) {
                logger.error("TEAMS_CACHE_REFRESH_FAILED", "Could not refresh Teams users; previous cache retained", e)
            }
        }
    }

    private fun teamMembers(teamId: String, identity: TeamsAccount.Identity): List<NotificationRecipient> {
        val token = account.accessToken(identity)
        val users = linkedMapOf<String, NotificationRecipient>()
        val pages = mutableSetOf<String>()
        var next = "${TeamsApi.GRAPH}/teams/${TeamsApi.segment(teamId)}/members"
        while (next.isNotBlank()) {
            if (!pages.add(next)) throw IOException("Microsoft Graph repeated a team members page.")
            val page = TeamsApi.graph(next, token)
            val members = page.getJSONArray("value")
            for (index in 0 until members.length()) {
                val member = members.getJSONObject(index)
                val id = member.optString("userId").takeUnless { member.isNull("userId") }.orEmpty()
                val tenant = member.optString("tenantId").takeUnless { member.isNull("tenantId") }.orEmpty()
                if (id.isBlank() || id.equals(identity.userId, ignoreCase = true) ||
                    (tenant.isNotBlank() && !tenant.equals(identity.connection.tenantId, ignoreCase = true))) continue
                val roles = member.optJSONArray("roles") ?: JSONArray()
                val isGuest = (0 until roles.length()).any { roles.optString(it) == "guest" }
                val name = member.optString("displayName").trim().takeUnless { member.isNull("displayName") }.orEmpty()
                    .ifBlank { id }
                users[id] = NotificationRecipient(id, name, isGuest)
            }
            next = page.optString("@odata.nextLink").takeUnless { page.isNull("@odata.nextLink") }.orEmpty()
        }
        return users.values.toList()
    }

    fun notifyAsync(settings: TeamsSettings, recipient: NotificationRecipient, message: String, logger: AppLogger) {
        if (!settings.enabled) {
            logger.audit("teams-notification-skipped", "reason=disabled")
            return
        }
        if (settings.sendsToIndividuals && recipient.userId == null) {
            logger.audit("teams-notification-skipped", "reason=other; target=Individuals")
            return
        }
        val identity = account.identity(settings.connection)
        executor.execute {
            try {
                if (identity == null) throw IOException("Connect a Microsoft Teams account in Admin Settings.")
                val token = account.accessToken(identity)
                logger.audit("teams-notification-attempt", "target=${settings.target}")
                val destination = if (settings.sendsToIndividuals) {
                    val chatId = oneOnOneChat(token, identity, recipient)
                    "/chats/${TeamsApi.segment(chatId)}"
                } else {
                    "/teams/${TeamsApi.segment(settings.channelTeamId)}/channels/${TeamsApi.segment(settings.channelId)}"
                }
                val body = JSONObject().put("body", JSONObject().put("contentType", "text").put("content", message))
                val receipt = TeamsApi.graph("${TeamsApi.GRAPH}$destination/messages", token, body)
                logger.audit(
                    "teams-notification-success",
                    "target=${settings.target}; destination=$destination; message_id=${receipt.getString("id")}"
                )
            } catch (e: Exception) {
                logger.error("TEAMS_NOTIFICATION_FAILED", "Could not deliver Teams notification (target=${settings.target})", e)
            }
        }
    }

    private fun oneOnOneChat(token: String, identity: TeamsAccount.Identity, recipient: NotificationRecipient): String {
        val members = JSONArray()
            .put(chatMember(identity.userId, "owner"))
            .put(chatMember(requireNotNull(recipient.userId), if (recipient.isGuest) "guest" else "owner"))
        val chat = JSONObject().put("chatType", "oneOnOne").put("members", members)
        return TeamsApi.graph("${TeamsApi.GRAPH}/chats", token, chat).getString("id")
    }

    private fun chatMember(id: String, role: String): JSONObject = JSONObject()
        .put("@odata.type", "#microsoft.graph.aadUserConversationMember")
        .put("roles", JSONArray().put(role))
        .put("user@odata.bind", "${TeamsApi.GRAPH}/users('${TeamsApi.segment(id)}')")
}
