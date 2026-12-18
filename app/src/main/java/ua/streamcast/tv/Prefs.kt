package ua.streamcast.tv

import android.content.Context

data class SavedSession(
    val serverUrl: String,
    val token: String,
    val allowSelfSigned: Boolean,
    val lastChannelId: String
)

class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("streamcast_tv_prefs", Context.MODE_PRIVATE)

    fun saveSession(serverUrl: String, token: String, allowSelfSigned: Boolean) {
        prefs.edit()
            .putString("server_url", serverUrl.trimEnd('/'))
            .putString("token", token.trim())
            .putBoolean("allow_self_signed", allowSelfSigned)
            .apply()
    }

    fun getSession(): SavedSession? {
        val server = prefs.getString("server_url", null)?.trim().orEmpty()
        val token = prefs.getString("token", null)?.trim().orEmpty()
        if (server.isEmpty() || token.isEmpty()) return null
        return SavedSession(
            serverUrl = server,
            token = token,
            allowSelfSigned = prefs.getBoolean("allow_self_signed", true),
            lastChannelId = prefs.getString("last_channel_id", "").orEmpty()
        )
    }

    fun saveLastChannelId(channelId: String) {
        prefs.edit().putString("last_channel_id", channelId).apply()
    }

    fun clearSession() {
        prefs.edit().remove("token").remove("last_channel_id").apply()
    }
}
