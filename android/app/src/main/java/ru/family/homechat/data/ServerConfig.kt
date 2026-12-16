package ru.family.homechat.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import ru.family.homechat.App
import ru.family.homechat.BuildConfig

/** [api]: the cloud function, called as `api?do=<action>`. [files]: public base URL of the storage bucket. */
data class Server(val api: String, val files: String)

/**
 * Addresses of our backend. They live in server.json in the GitHub repo ("api" and "files"): editing that
 * file switches every installed app, no new release needed. The last known ones are kept on the phone;
 * BuildConfig has only the first-run defaults. The "server" key there is for app versions made for the VPS.
 */
object ServerConfig {
    private val prefs get() = App.instance.getSharedPreferences("server", Context.MODE_PRIVATE)
    private val _server = MutableStateFlow(
        Server(prefs.getString("api", null) ?: BuildConfig.API, prefs.getString("files", null) ?: BuildConfig.FILES)
    )
    val flow: StateFlow<Server> = _server
    val api: String get() = _server.value.api
    val files: String get() = _server.value.files

    /** Re-reads server.json; returns true if an address changed. Network errors keep the current ones. */
    suspend fun refresh(): Boolean = withContext(Dispatchers.IO) {
        val fresh = runCatching {
            Api.http.newCall(Request.Builder().url(BuildConfig.SERVER_CONFIG).build()).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val json = JSONObject(r.body!!.string())
                Server(json.optString("api").trimEnd('/'), json.optString("files").trimEnd('/'))
            }
        }.getOrNull()
        if (fresh == null || !valid(fresh.api) || !valid(fresh.files) || fresh == _server.value) return@withContext false
        prefs.edit().putString("api", fresh.api).putString("files", fresh.files).apply()
        _server.value = fresh
        true
    }

    private fun valid(url: String) = url.startsWith("https://") && url.length <= 200
}
