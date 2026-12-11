package com.example.psnisignin

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/** Exercises the normal provider routes with local responses for Entra and Graph. */
internal class TeamsFeatureChecks {
    private val tenant = "11111111-1111-1111-1111-111111111111"
    private val client = "22222222-2222-2222-2222-222222222222"
    private val hostTeam = "33333333-3333-3333-3333-333333333333"
    private val channelTeam = "44444444-4444-4444-4444-444444444444"
    private val sender = "55555555-5555-5555-5555-555555555555"
    private val alex = "66666666-6666-6666-6666-666666666666"
    private val zoe = "77777777-7777-7777-7777-777777777777"
    private val channel = "19:channel@thread.tacv2"
    private val chat = "19:chat@unq.gbl.spaces"
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    @Volatile private var secondPageFails = false
    private var waitingForCode = true

    data class Response(val body: String, val status: Int = 200)

    fun respond(url: URL, body: String, authorization: String?): Response {
        val path = Uri.decode(url.path)
        requests += path to body
        if (url.host == "login.microsoftonline.com") {
            check(path.startsWith("/$tenant/oauth2/v2.0/") && body.contains("client_id=$client"))
            return when {
                path.endsWith("/devicecode") -> {
                    check(body.contains("offline_access") && body.contains("TeamMember.Read.All"))
                    Response("""{"device_code":"test-device","expires_in":60,"interval":1,"user_code":"TEST","verification_uri":"https://microsoft.com/devicelogin"}""")
                }
                path.endsWith("/token") && body.contains("refresh_token=original-token") ->
                    Response("""{"access_token":"renewed-access","expires_in":3600,"refresh_token":"rotated-token"}""")
                path.endsWith("/token") && body.contains("device_code=test-device") -> {
                    if (waitingForCode) {
                        waitingForCode = false
                        Response("""{"error":"authorization_pending"}""", 400)
                    } else Response("""{"access_token":"first-access","expires_in":3600,"refresh_token":"original-token"}""")
                }
                else -> error("Unexpected Entra request: $path")
            }
        }
        check(url.host == "graph.microsoft.com")
        check(authorization == if (path.endsWith("/me")) "Bearer first-access" else "Bearer renewed-access")
        return when (path) {
            "/v1.0/me" -> Response("""{"id":"$sender","displayName":"Reception"}""")
            "/v1.0/teams/$hostTeam/members" -> when {
                url.query == null -> Response(
                    """{"value":[{"userId":"$sender"},{"userId":"$zoe","displayName":"Zoe"}],"@odata.nextLink":"${TeamsApi.GRAPH}/teams/$hostTeam/members?page=2"}"""
                )
                secondPageFails -> Response("""{"error":{"code":"TooManyRequests"}}""", 429)
                else -> Response("""{"value":[{"userId":"$alex","displayName":"Alex","roles":["guest"]}]}""")
            }
            "/v1.0/chats" -> Response("""{"id":"$chat"}""", 201)
            "/v1.0/chats/$chat/messages", "/v1.0/teams/$channelTeam/channels/$channel/messages" ->
                Response("""{"id":"posted"}""", 201)
            else -> error("Unexpected Graph request: $path")
        }
    }

    fun run(
        context: Context, db: DatabaseManager, logger: AppLogger, directory: File,
        await: (() -> Boolean) -> Unit
    ) {
        context.getSharedPreferences("teams_account", Context.MODE_PRIVATE).edit().clear().commit()
        val connection = TeamsConnection(tenant, client)
        val settings = TeamsSettings(true, "Channel", connection, hostTeam, channelTeam, channel)
        val account = TeamsAccount(context)
        val grant = account.authorize(connection) { url, code ->
            check(url == "https://microsoft.com/devicelogin" && code == "TEST")
        }
        account.link(grant)
        val stored = context.getSharedPreferences("teams_account", Context.MODE_PRIVATE)
        check(!stored.getString("session", "").orEmpty().contains("original-token"))
        val integration = NotificationIntegration(context)
        AppConfig.saveTeamsSettings(settings)
        AppConfig.initialize(context)
        check(AppConfig.notificationProvider == NotificationProvider.TEAMS && AppConfig.teamsSettings == settings)
        check(integration.teams.account.identity(connection)?.displayName == "Reception")
        check(integration.teams.account.identity(connection.copy(clientId = hostTeam)) == null)

        val cached = listOf(NotificationRecipient(alex, "Alex", isGuest = true), NotificationRecipient(zoe, "Zoe"))
        integration.refreshUsersAsync(db, logger)
        await { integration.cachedRecipients(db) == cached }
        check(!stored.getString("session", "").orEmpty().contains("rotated-token"))
        secondPageFails = true
        integration.refreshUsersAsync(db, logger)
        await { File(directory, "error.txt").readText().contains("TEAMS_CACHE_REFRESH_FAILED") }
        check(integration.cachedRecipients(db) == cached)
        check(integration.teams.cacheScope(settings.copy(hostTeamId = channelTeam)) != integration.teams.cacheScope(settings))

        val audit = File(directory, "audit.txt")
        val other = NotificationRecipient(null, "Other")
        val initial = requests.size
        integration.notifySuccessfulSignInAsync("Test", "Visitor", "12:00", "Meeting", other, logger)
        await { audit.readText().contains("teams-notification-success") }
        val channelRequest = requests.drop(initial).single()
        check(channelRequest.first == "/v1.0/teams/$channelTeam/channels/$channel/messages")
        check(JSONObject(channelRequest.second).getJSONObject("body").getString("content") ==
            "Visitor Test Visitor signed in at 12:00. Reason: Meeting. Visiting: Other.")

        AppConfig.saveTeamsSettings(settings.copy(target = "Individuals"))
        val beforeChat = requests.size
        integration.notifySuccessfulSignInAsync("Test", "Visitor", "12:00", null, other, logger)
        integration.notifySuccessfulSignInAsync("Test", "Visitor", "12:00", null, cached.first(), logger)
        await { audit.readText().contains("target=Individuals; destination=/chats/") }
        val direct = requests.drop(beforeChat)
        check(direct.map { it.first } == listOf("/v1.0/chats", "/v1.0/chats/$chat/messages"))
        val participants = JSONObject(direct.first().second).getJSONArray("members")
        check(participants.getJSONObject(0).getString("user@odata.bind").endsWith("('$sender')"))
        check(participants.getJSONObject(1).getString("user@odata.bind").endsWith("('$alex')"))
        check(participants.getJSONObject(1).getJSONArray("roles").getString(0) == "guest")

        AppConfig.saveAdmin(true, "C123", "test-token", "@hosts", "Channel")
        check(AppConfig.notificationProvider == NotificationProvider.SLACK)
        check(integration.cachedRecipients(db).isEmpty())
        check(AppConfig.teamsSettings == settings.copy(target = "Individuals"))
        integration.teams.account.disconnect()
        check(TeamsAccount(context).identity(connection) == null)
    }
}
