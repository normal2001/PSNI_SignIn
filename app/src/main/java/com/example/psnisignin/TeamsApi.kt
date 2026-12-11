package com.example.psnisignin

import android.net.Uri
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

internal object TeamsApi {
    const val GRAPH = "https://graph.microsoft.com/v1.0"

    class RequestFailure(val code: String, status: Int) : IOException("Microsoft API returned HTTP $status ($code)")

    fun identity(connection: TeamsConnection, endpoint: String, fields: Map<String, String>): JSONObject {
        val body = (fields + ("client_id" to connection.clientId)).entries.joinToString("&") {
            "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}"
        }
        return request(
            URL("https://login.microsoftonline.com/${connection.tenantId}/oauth2/v2.0/$endpoint"),
            "application/x-www-form-urlencoded", body
        )
    }

    fun graph(address: String, token: String, body: JSONObject? = null): JSONObject {
        val url = URL(address)
        // Pagination links carry the same bearer token. Only follow links to Graph.
        require(url.protocol == "https" && url.authority == "graph.microsoft.com" &&
            url.path.startsWith("/v1.0/")) { "Unexpected Microsoft Graph URL" }
        return request(url, "application/json", body?.toString(), token)
    }

    fun segment(value: String): String = Uri.encode(value)

    private fun request(url: URL, contentType: String, body: String?, token: String? = null): JSONObject {
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 15_000
            connection.setRequestProperty("Accept", "application/json")
            if (token != null) connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "$contentType; charset=utf-8")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val status = connection.responseCode
            if (status in 200..299) {
                val response = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                return try {
                    JSONObject(response)
                } catch (_: JSONException) {
                    throw IOException("Microsoft API returned invalid JSON.")
                }
            }
            val error = connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            val code = runCatching {
                val value = JSONObject(error.orEmpty()).opt("error")
                if (value is JSONObject) value.optString("code") else value as? String
            }.getOrNull()?.takeIf { it.matches(Regex("[a-zA-Z0-9_.-]{1,100}")) }
            throw RequestFailure(code ?: "unknown_error", status)
        } finally {
            connection.disconnect()
        }
    }
}
