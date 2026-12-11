package com.example.psnisignin

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Delegated Graph credentials for the kiosk's Microsoft work or school account. */
internal class TeamsAccount(context: Context) {
    private val preferences = context.getSharedPreferences("teams_account", Context.MODE_PRIVATE)
    @Volatile private var linked = loadAccount()

    internal class Identity(val connection: TeamsConnection, val userId: String, val displayName: String) {
        @Volatile var reconnectRequired = false
    }

    internal class Grant(
        val identity: Identity,
        val accessToken: String,
        val refreshToken: String,
        val expiresAt: Long
    )

    private class Session(
        val identity: Identity,
        var encryptedRefreshToken: String,
        var accessToken: String = "",
        var expiresAt: Long = 0
    )

    fun identity(connection: TeamsConnection): Identity? =
        linked?.identity?.takeIf { it.connection == connection }

    /** Run on an interruptible worker. Display the code only to the local administrator. */
    fun authorize(connection: TeamsConnection, presentCode: (url: String, code: String) -> Unit): Grant {
        require(connection.validationError() == null)
        val challenge = TeamsApi.identity(connection, "devicecode", mapOf("scope" to SCOPES))
        val deadline = SystemClock.elapsedRealtime() + challenge.getLong("expires_in") * 1_000
        var interval = challenge.getLong("interval").coerceAtLeast(1) * 1_000
        val fields = mapOf(
            "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
            "device_code" to challenge.getString("device_code")
        )
        val verificationUrl = challenge.getString("verification_uri")
        if (Uri.parse(verificationUrl).scheme != "https") throw IOException("Microsoft returned an invalid sign-in URL.")
        presentCode(verificationUrl, challenge.getString("user_code"))
        while (SystemClock.elapsedRealtime() + interval < deadline) {
            Thread.sleep(interval)
            val tokens = try {
                TeamsApi.identity(connection, "token", fields)
            } catch (e: TeamsApi.RequestFailure) {
                when (e.code) {
                    "authorization_pending" -> Unit
                    "slow_down" -> interval += 5_000
                    "authorization_declined" -> throw IOException("Microsoft sign-in was declined.")
                    "expired_token" -> break
                    else -> throw e
                }
                continue
            }
            val accessToken = tokens.getString("access_token")
            val expiresAt = expiry(tokens)
            val me = TeamsApi.graph("${TeamsApi.GRAPH}/me?\$select=id,displayName", accessToken)
            val identity = Identity(connection, me.getString("id"), me.optString("displayName"))
            return Grant(identity, accessToken, tokens.getString("refresh_token"), expiresAt)
        }
        throw IOException("Microsoft sign-in expired. Start a new sign-in.")
    }

    @Synchronized
    fun link(grant: Grant) {
        val session = Session(grant.identity, encrypt(grant.refreshToken), grant.accessToken, grant.expiresAt)
        persist(session)
        linked = session
    }

    @Synchronized
    fun disconnect() {
        if (!preferences.edit().remove("session").commit()) throw IOException("Could not remove the Teams session.")
        linked = null
    }

    /** Graph requests are serialized by the integration's worker. */
    fun accessToken(identity: Identity): String {
        val session = linked?.takeIf { it.identity === identity && !identity.reconnectRequired }
            ?: throw IOException("Connect a Microsoft Teams account in Admin Settings.")
        if (SystemClock.elapsedRealtime() < session.expiresAt) return session.accessToken
        val refreshToken = try {
            decrypt(session.encryptedRefreshToken)
        } catch (_: Exception) {
            identity.reconnectRequired = true
            throw IOException("Reconnect the Microsoft Teams account in Admin Settings.")
        }
        val tokens = try {
            TeamsApi.identity(identity.connection, "token", mapOf(
                "grant_type" to "refresh_token", "refresh_token" to refreshToken, "scope" to SCOPES
            ))
        } catch (e: TeamsApi.RequestFailure) {
            if (e.code in setOf("invalid_grant", "interaction_required", "consent_required")) {
                identity.reconnectRequired = true
                throw IOException("Reconnect the Microsoft Teams account in Admin Settings.")
            }
            throw e
        }
        val accessToken = tokens.getString("access_token")
        val replacement = tokens.optString("refresh_token").takeIf { it.isNotBlank() }?.let(::encrypt)
        synchronized(this) {
            if (linked !== session) throw IOException("Microsoft Teams account changed.")
            if (replacement != null) {
                val updated = Session(identity, replacement)
                persist(updated)
                session.encryptedRefreshToken = replacement
            }
            session.accessToken = accessToken
            session.expiresAt = expiry(tokens)
        }
        return accessToken
    }

    private fun expiry(tokens: JSONObject): Long =
        SystemClock.elapsedRealtime() + (tokens.getLong("expires_in") - 60).coerceAtLeast(0) * 1_000

    private fun loadAccount(): Session? = runCatching {
        val stored = JSONObject(preferences.getString("session", null) ?: return null)
        val connection = TeamsConnection(stored.getString("tenant"), stored.getString("client"))
        val identity = Identity(connection, stored.getString("user"), stored.optString("name"))
        Session(identity, stored.getString("refresh"))
    }.getOrNull()

    private fun persist(session: Session) {
        val identity = session.identity
        val stored = JSONObject()
            .put("tenant", identity.connection.tenantId)
            .put("client", identity.connection.clientId)
            .put("user", identity.userId)
            .put("name", identity.displayName)
            .put("refresh", session.encryptedRefreshToken)
        if (!preferences.edit().putString("session", stored.toString()).commit()) {
            throw IOException("Could not save the Teams session.")
        }
    }

    private fun encrypt(token: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key(create = true))
        val ciphertext = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(cipher.iv + ciphertext, Base64.NO_WRAP)
    }

    private fun decrypt(token: String): String {
        val bytes = Base64.decode(token, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(create = false), GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        return cipher.doFinal(bytes, 12, bytes.size - 12).toString(Charsets.UTF_8)
    }

    private fun key(create: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        check(create) { "Teams session encryption key is unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    private companion object {
        const val KEY_ALIAS = "teams_refresh_token"
        const val SCOPES = "offline_access https://graph.microsoft.com/User.Read " +
            "https://graph.microsoft.com/TeamMember.Read.All https://graph.microsoft.com/ChannelMessage.Send " +
            "https://graph.microsoft.com/Chat.Create https://graph.microsoft.com/ChatMessage.Send"
    }
}
