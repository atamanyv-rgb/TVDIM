package ua.streamcast.tv

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

data class TvChannel(
    val id: String,
    val number: Int,
    val name: String,
    val group: String,
    val resolution: String,
    val streamUrl: String
)

data class PortalPayload(
    val serverName: String,
    val clientName: String,
    val resolvedToken: String,
    val resolvedBaseUrl: String,
    val channels: List<TvChannel>
)

object ApiClient {

    fun buildOkHttpClient(allowSelfSigned: Boolean): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)

        if (allowSelfSigned) {
            val trustAll = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
            builder.sslSocketFactory(sslContext.socketFactory, trustAll)
            builder.hostnameVerifier { _, _ -> true }
        }

        return builder.build()
    }

    /**
     * Extracts (baseUrl, token) from a full Portal URL (?watch=TOKEN) or M3U URL (/playlist/TOKEN.m3u).
     */
    fun parsePortalOrM3uLink(rawLink: String): Pair<String, String>? {
        val trimmed = rawLink.trim()
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) return null
        val uri = Uri.parse(trimmed)
        val scheme = uri.scheme ?: return null
        val authority = uri.authority ?: return null
        val baseUrl = "$scheme://$authority"

        val watchToken = uri.getQueryParameter("watch")?.trim()
        if (!watchToken.isNullOrEmpty()) {
            return baseUrl to watchToken
        }

        val path = uri.path.orEmpty()
        val match = Regex("/playlist/([^/]+?)(?:\\.m3u8?)?$", RegexOption.IGNORE_CASE).find(path)
        if (match != null) {
            return baseUrl to match.groupValues[1]
        }

        return null
    }

    suspend fun fetchPortalByToken(
        baseUrl: String,
        token: String,
        allowSelfSigned: Boolean
    ): Result<PortalPayload> = withContext(Dispatchers.IO) {
        try {
            val client = buildOkHttpClient(allowSelfSigned)
            val cleanBase = baseUrl.trimEnd('/')
            val req = Request.Builder()
                .url("$cleanBase/api/portal/${Uri.encode(token.trim())}")
                .get()
                .build()

            client.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    return@withContext Result.failure(Exception("Сервер повернув помилку HTTP ${res.code}"))
                }
                val json = JSONObject(body)
                if (!json.optBoolean("valid", false)) {
                    val reason = json.optString("reason", "Доступ заборонено або токен недійсний")
                    return@withContext Result.failure(Exception(reason))
                }
                val channelsArr = json.optJSONArray("channels")
                val list = mutableListOf<TvChannel>()
                if (channelsArr != null) {
                    for (i in 0 until channelsArr.length()) {
                        val obj = channelsArr.getJSONObject(i)
                        val rawStream = obj.optString("streamUrl")
                        val streamUrl = if (rawStream.startsWith("http")) {
                            rawStream
                        } else {
                            "$cleanBase$rawStream"
                        }
                        list.add(
                            TvChannel(
                                id = obj.optString("id"),
                                number = obj.optInt("number", i + 1),
                                name = obj.optString("name", "Канал ${i + 1}"),
                                group = obj.optString("group", "Загальні"),
                                resolution = obj.optString("resolution", "FHD"),
                                streamUrl = streamUrl
                            )
                        )
                    }
                }
                Result.success(
                    PortalPayload(
                        serverName = json.optString("serverName", "StreamCast IPTV"),
                        clientName = json.optString("clientName", ""),
                        resolvedToken = token.trim(),
                        resolvedBaseUrl = cleanBase,
                        channels = list
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Logs in via Xtream credentials (/get.php) and parses the #EXTM3U lines to extract token & channels.
     */
    suspend fun fetchViaXtream(
        baseUrl: String,
        username: String,
        password: String,
        allowSelfSigned: Boolean
    ): Result<PortalPayload> = withContext(Dispatchers.IO) {
        try {
            val client = buildOkHttpClient(allowSelfSigned)
            val cleanBase = baseUrl.trimEnd('/')
            val m3uReq = Request.Builder()
                .url(
                    "$cleanBase/get.php?username=${Uri.encode(username.trim())}&password=${
                        Uri.encode(password.trim())
                    }&type=m3u_plus"
                )
                .get()
                .build()

            client.newCall(m3uReq).execute().use { res ->
                val text = res.body?.string().orEmpty()
                if (!res.isSuccessful || !text.contains("#EXTM3U")) {
                    return@withContext Result.failure(Exception("Невірний логін або пароль (HTTP ${res.code})"))
                }
                val tokenMatch = Regex("/live/([^/]+)/").find(text)
                if (tokenMatch != null) {
                    return@withContext fetchPortalByToken(cleanBase, tokenMatch.groupValues[1], allowSelfSigned)
                }
                Result.failure(Exception("Не вдалося визначити токен підписки"))
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
