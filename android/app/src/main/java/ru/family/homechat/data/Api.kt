package ru.family.homechat.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class ApiException(val code: Int, message: String) : IOException(message)

/** Talks to our cloud function: member list, uploads, avatars, push trigger. Files are read from the storage directly. */
object Api {
    private val JSON = "application/json".toMediaType()

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.MINUTES)
        .readTimeout(5, TimeUnit.MINUTES)
        .build()

    private suspend fun idToken(expectedUid: String? = null): String {
        val user = Repo.auth.currentUser ?: throw ApiException(401, "not signed in")
        if (expectedUid != null && user.uid != expectedUid) throw ApiException(401, "account changed")
        return user.getIdToken(false).await().token ?: throw ApiException(401, "no token")
    }

    // Not the Authorization header: Yandex Cloud removes it before the function sees the request.
    private fun request(action: String, token: String? = null) = Request.Builder().url("${ServerConfig.api}?do=$action")
        .apply { if (token != null) header("X-Firebase-Token", token) }

    suspend fun members(): List<Member> = withContext(Dispatchers.IO) {
        http.newCall(request("members").build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, "members: ${r.code}")
            val arr = JSONArray(r.body!!.string())
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Member(o.getString("uid"), o.getString("name"), o.getString("email"), o.optString("color", "#90A4AE"),
                    o.optString("avatar").ifBlank { null })
            }
        }
    }

    /**
     * Uploads a file and returns its path (used in [FileRef.path]). The function checks the file and answers
     * with a signed form; the file itself goes straight to the storage, because functions can't take big bodies.
     */
    suspend fun upload(
        file: File,
        name: String,
        mime: String,
        expectedUid: String? = null,
        photoThumbnail: Boolean = false,
        onProgress: (Float) -> Unit = {},
    ): String =
        withContext(Dispatchers.IO) {
            val ask = JSONObject()
                .put("name", name)
                .put("size", file.length())
                .put("mime", mime)
                .put("kind", if (photoThumbnail) "photo_thumbnail" else "file")
            val form = http.newCall(request("upload", idToken(expectedUid)).post(ask.toString().toRequestBody(JSON)).build())
                .execute().use { r ->
                    if (!r.isSuccessful) throw ApiException(r.code, "upload: ${r.code}")
                    JSONObject(r.body!!.string())
                }

            val fields = form.getJSONObject("fields")
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            fields.keys().forEach { body.addFormDataPart(it, fields.getString(it)) }
            // The storage ignores every field after the file, so it goes last.
            body.addFormDataPart("file", "file", ProgressBody(file, mime.toMediaTypeOrNull(), onProgress))
            http.newCall(Request.Builder().url(form.getString("url")).post(body.build()).build()).execute().use { r ->
                if (!r.isSuccessful) throw storageError(r)
            }
            form.getString("path")
        }

    /** The storage answers 400 to everything; turn its error name into the codes [Outbox] knows. */
    private fun storageError(r: Response): ApiException {
        val error = r.body?.string().orEmpty()
        val code = when {
            "BucketMaxSizeExceeded" in error -> 507
            "EntityTooLarge" in error -> 413
            else -> r.code
        }
        return ApiException(code, "storage: ${r.code}")
    }

    /** Uploads a square WebP; the server stores it and updates users/{uid}.avatar itself. */
    suspend fun setAvatar(file: File) = withContext(Dispatchers.IO) {
        val req = request("avatar", idToken()).post(file.readBytes().toRequestBody("image/webp".toMediaType())).build()
        http.newCall(req).execute().use { r -> if (!r.isSuccessful) throw ApiException(r.code, "avatar: ${r.code}") }
    }

    suspend fun deleteAvatar() = withContext(Dispatchers.IO) {
        http.newCall(request("avatar", idToken()).delete().build()).execute()
            .use { r -> if (!r.isSuccessful) throw ApiException(r.code, "avatar: ${r.code}") }
    }

    /** Returns HTTP status code. */
    suspend fun notify(chatId: String, messageId: String): Int = withContext(Dispatchers.IO) {
        val json = JSONObject().put("chatId", chatId).put("messageId", messageId).toString()
        http.newCall(request("notify", idToken()).post(json.toRequestBody(JSON)).build()).execute().use { it.code }
    }

    suspend fun download(url: String, dest: File) = withContext(Dispatchers.IO) {
        http.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, "download: ${r.code}")
            dest.parentFile?.mkdirs()
            dest.outputStream().use { r.body!!.byteStream().copyTo(it) }
        }
    }

    private class ProgressBody(val file: File, val type: MediaType?, val onProgress: (Float) -> Unit) : RequestBody() {
        override fun contentType() = type
        override fun contentLength() = file.length()
        override fun writeTo(sink: BufferedSink) {
            val total = file.length().coerceAtLeast(1)
            var sent = 0L
            file.source().use { src ->
                while (true) {
                    val n = src.read(sink.buffer, 64 * 1024)
                    if (n == -1L) break
                    sink.flush()
                    sent += n
                    onProgress(sent.toFloat() / total)
                }
            }
        }
    }
}
