package cz.inknotes.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Credentials
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Login and account details. The app password is what Nextcloud issues via Login Flow v2. */
data class NextcloudAccount(val server: String, val loginName: String, val appPassword: String, val userId: String)

/**
 * Nextcloud-specific endpoints: Login Flow v2 (the user signs in in the browser and the app
 * receives an app password, never the real one), the user id, and WebDAV URLs.
 */
object NextcloudApi {

    const val USER_AGENT = "Digital Annals (Android)"

    data class LoginFlow(val loginUrl: String, val pollEndpoint: String, val token: String)

    private val json = Json { ignoreUnknownKeys = true }

    /** `cloud.example.com` -> `https://cloud.example.com`; strips trailing `/` and `/index.php`. */
    fun normalizeServer(input: String): String {
        var s = input.trim().trimEnd('/')
        if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
        s = s.removeSuffix("/index.php").trimEnd('/')
        return s.toHttpUrl().toString().trimEnd('/')
    }

    fun plainClient(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("User-Agent", USER_AGENT).build()) }
        .build()

    fun authedClient(loginName: String, appPassword: String, base: OkHttpClient = plainClient()): OkHttpClient {
        val auth = Credentials.basic(loginName, appPassword)
        return base.newBuilder()
            .addInterceptor { chain -> chain.proceed(chain.request().newBuilder().header("Authorization", auth).build()) }
            .build()
    }

    fun startLogin(client: OkHttpClient, server: String): LoginFlow {
        val req = Request.Builder().url("$server/index.php/login/v2").post(FormBody.Builder().build()).build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw RemoteException("Could not start login (HTTP ${r.code}). Is this a Nextcloud server?")
            val o = json.parseToJsonElement(r.body!!.string()).jsonObject
            val poll = o["poll"]!!.jsonObject
            return LoginFlow(
                loginUrl = o["login"]!!.jsonPrimitive.content,
                pollEndpoint = poll["endpoint"]!!.jsonPrimitive.content,
                token = poll["token"]!!.jsonPrimitive.content,
            )
        }
    }

    /** Returns (server, loginName, appPassword) once the user approved in the browser, else null. */
    fun pollLogin(client: OkHttpClient, flow: LoginFlow): Triple<String, String, String>? {
        val req = Request.Builder().url(flow.pollEndpoint).post(FormBody.Builder().add("token", flow.token).build()).build()
        client.newCall(req).execute().use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw RemoteException("Login failed (HTTP ${r.code})")
            val o = json.parseToJsonElement(r.body!!.string()).jsonObject
            return Triple(
                o["server"]!!.jsonPrimitive.content.trimEnd('/'),
                o["loginName"]!!.jsonPrimitive.content,
                o["appPassword"]!!.jsonPrimitive.content,
            )
        }
    }

    /** The user id used in WebDAV paths (can differ from the login name, e.g. e-mail logins). */
    fun userId(authed: OkHttpClient, server: String): String {
        val req = Request.Builder().url("$server/ocs/v2.php/cloud/user?format=json").header("OCS-APIRequest", "true").build()
        authed.newCall(req).execute().use { r ->
            if (r.code == 401) throw AuthException()
            if (!r.isSuccessful) throw RemoteException("Could not read user (HTTP ${r.code})")
            val o = json.parseToJsonElement(r.body!!.string()).jsonObject
            return o["ocs"]!!.jsonObject["data"]!!.jsonObject["id"]!!.jsonPrimitive.content
        }
    }

    /** WebDAV URL of [folder] (relative to the user's files root), with a trailing slash. */
    fun davUrl(server: String, userId: String, folder: String): HttpUrl {
        val b = "$server/remote.php/dav/files/".toHttpUrl().newBuilder()
        b.removePathSegment(b.build().pathSegments.size - 1)
        b.addPathSegment(userId)
        folder.split('/').filter { it.isNotEmpty() }.forEach { b.addPathSegment(it) }
        b.addPathSegment("")
        return b.build()
    }
}
