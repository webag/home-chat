package ru.family.homechat.data

import android.content.Context
import android.util.AtomicFile
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ListenableWorker.Result
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import ru.family.homechat.push.NotifyWorker
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class Outgoing(
    val id: String,
    val chatId: String,
    val ownerUid: String,
    val name: String,
    val progress: Float = 0f,
    val error: String? = null,
    val uploading: Boolean = false,
    val canRetry: Boolean = false,
    val preparing: Boolean = false,
    val textOnlyRetry: Boolean = false,
    internal val batchId: String? = null,
    internal val position: Int = 0,
)

object Outbox {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val visible = MutableStateFlow<List<Outgoing>>(emptyList())
    private val actions = Mutex()
    private val unstagedText = ConcurrentHashMap<String, Entry>()
    val items = visible.asStateFlow()

    private lateinit var app: Context
    private val root by lazy { File(app.noBackupFilesDir, "outbox") }
    private val restored by lazy {
        scope.async {
            root.listFiles().orEmpty().filter(File::isDirectory).mapNotNull { dir ->
                read(dir.name) ?: run { dir.deleteRecursively(); null }
            }.sortedBy { it.created }.forEach { show(it) }
        }
    }

    @Synchronized
    fun initialize(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        Repo.auth.addAuthStateListener { auth ->
            val ownerUid = auth.currentUser?.uid ?: return@addAuthStateListener
            scope.launch {
                restored.await()
                items.value.filter { it.ownerUid == ownerUid && it.error == null }.forEach { row ->
                    val entry = read(row.id)?.takeIf { it.error == null } ?: return@forEach
                    try {
                        enqueue(entry)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        fail(entry, "Не удалось поставить сообщение в очередь")
                    }
                }
            }
        }
    }

    fun send(ctx: Context, chatId: String, peer: String?, text: String, attachments: List<Attachment>) {
        val ownerUid = Repo.auth.currentUser?.uid ?: return
        val caption = text.trim()
        if (caption.isEmpty() && attachments.isEmpty()) return
        initialize(ctx)
        scope.launch {
            restored.await()
            val files = if (attachments.isEmpty()) listOf(null) else attachments
            val batchId = if (files.size > 1) UUID.randomUUID().toString() else null
            val entries = files.mapIndexed { index, attachment ->
                val message = if (index == 0) caption else ""
                Entry(UUID.randomUUID().toString(), ownerUid, chatId, peer, message, attachment?.name ?: message,
                    batchId = batchId, position = index)
            }
            entries.forEach { show(it, preparing = true) }
            entries.zip(files).forEach { (entry, attachment) ->
                try {
                    val dir = directory(entry.id)
                    if (!dir.mkdirs()) throw IOException("Cannot create the outgoing directory")
                    val prepared = attachment?.let { Media.prepare(app, it, dir) }
                    val staged = if (prepared == null) entry else entry.copy(
                        name = prepared.name,
                        mime = prepared.mime,
                        type = prepared.type,
                        size = prepared.file.length(),
                        width = prepared.width,
                        height = prepared.height,
                        payload = prepared.file.name,
                        thumbnail = prepared.thumb?.name,
                    )
                    save(staged)
                    show(staged)
                    enqueue(staged)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val staged = read(entry.id)
                    if (staged == null) {
                        directory(entry.id).deleteRecursively()
                        if (entry.text.isNotEmpty()) unstagedText[entry.id] = entry
                        show(entry.copy(error = if (e is TooLargeException) "Файл больше 50 МБ" else
                            "Не удалось сохранить сообщение"), canRetry = entry.text.isNotEmpty(),
                            textOnlyRetry = attachment != null && entry.text.isNotEmpty())
                    } else {
                        fail(staged, "Не удалось поставить сообщение в очередь")
                    }
                }
            }
        }
    }

    fun retry(id: String) {
        val ownerUid = Repo.auth.currentUser?.uid ?: return
        scope.launch {
            actions.withLock {
                val staged = read(id)
                val entry = (staged ?: unstagedText[id])
                    ?.takeIf { it.ownerUid == ownerUid && (staged == null || it.error != null && it.retryable) }
                    ?: return@withLock
                val queued = if (staged == null) {
                    // Recover the text even when the attachment could not be staged.
                    entry.copy(name = entry.text, batchId = null, position = 0)
                } else entry.copy(error = null, failedAttempts = 0)
                try {
                    if (staged == null && !directory(id).mkdirs()) throw IOException("Cannot create outgoing directory")
                    save(queued)
                    unstagedText.remove(id)
                    show(queued)
                    enqueue(queued, ExistingWorkPolicy.REPLACE)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (unstagedText.containsKey(id)) {
                        directory(id).deleteRecursively()
                        show(entry.copy(error = "Не удалось сохранить сообщение"),
                            textOnlyRetry = items.value.any { it.id == id && it.textOnlyRetry })
                    } else {
                        fail(queued, "Не удалось поставить сообщение в очередь")
                    }
                }
            }
        }
    }

    fun dismiss(id: String) {
        val ownerUid = Repo.auth.currentUser?.uid ?: return
        scope.launch {
            actions.withLock {
                if (items.value.none { it.id == id && it.ownerUid == ownerUid && it.error != null }) return@withLock
                val entry = read(id)
                if (entry == null || entry.error != null) remove(id)
            }
        }
    }

    internal suspend fun deliver(id: String): Result {
        restored.await()
        var entry = read(id) ?: return Result.success()
        if (entry.error != null) return Result.success()
        val batch = entry.batchId
        val position = entry.position
        if (batch != null && position > 0) {
            // A file whose predecessor has failed can send while that failure awaits manual retry.
            val ready = withTimeoutOrNull(10_000) {
                items.first { rows -> rows.none { it.batchId == batch && it.position < position && it.error == null } }
            }
            if (ready == null) return Result.retry()
        }
        if (Repo.auth.currentUser?.uid != entry.ownerUid) return Result.retry()
        try {
            if (entry.payload != null && entry.path == null) {
                val source = File(directory(id), requireNotNull(entry.payload))
                if (!source.isFile) return fail(entry, "Сохранённый файл недоступен", canRetry = false)
                show(entry, uploading = true)
                val path = Api.upload(source, entry.name, entry.mime, expectedUid = entry.ownerUid) { progress ->
                    show(entry, uploading = true, progress = progress)
                }
                entry = entry.copy(path = path)
                save(entry)
            }
            val thumbnail = entry.thumbnail
            if (thumbnail != null && entry.thumbPath == null) {
                val file = File(directory(id), thumbnail)
                val thumbPath = try {
                    Api.upload(file, "thumb.webp", "image/webp", expectedUid = entry.ownerUid,
                        photoThumbnail = entry.type == "image")
                } catch (e: IOException) {
                    null
                }
                entry = entry.copy(thumbnail = null, thumbPath = thumbPath)
                save(entry)
            }
            show(entry)
            if (Repo.auth.currentUser?.uid != entry.ownerUid) return Result.retry()
            if (!entry.committed) {
                val ref = entry.path?.let {
                    FileRef(it, entry.name, entry.size, entry.mime, entry.width, entry.height, entry.thumbPath)
                }
                Repo.send(entry.chatId, entry.peer, entry.type, entry.text, ref, entry.ownerUid, entry.id).await()
                entry = entry.copy(committed = true)
                save(entry)
            }
            NotifyWorker.enqueue(entry.chatId, entry.id, entry.ownerUid).await()
            remove(id)
            return Result.success()
        } catch (e: CancellationException) {
            show(entry)
            throw e
        } catch (e: Exception) {
            show(entry)
            if (entry.committed || Repo.auth.currentUser?.uid != entry.ownerUid) return Result.retry()
            return when {
                e is ApiException && e.code == 413 -> fail(entry, "Файл больше 50 МБ", canRetry = false)
                e is ApiException && e.code == 507 -> fail(entry, "На сервере закончилось место")
                e is FirebaseFirestoreException &&
                    (e.code == FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                        e.code == FirebaseFirestoreException.Code.UNAUTHENTICATED) ->
                    fail(entry, "Не удалось отправить сообщение")
                entry.failedAttempts < 2 -> {
                    runCatching { save(entry.copy(failedAttempts = entry.failedAttempts + 1)) }
                    Result.retry()
                }
                else -> fail(entry, "Не удалось отправить. Проверь интернет.")
            }
        }
    }

    private suspend fun enqueue(entry: Entry, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val request = OneTimeWorkRequestBuilder<OutgoingWorker>()
            .setInputData(workDataOf("id" to entry.id))
            .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(app).enqueueUniqueWork("outbox-${entry.id}", policy, request).await()
    }

    private fun fail(entry: Entry, error: String, canRetry: Boolean = true): Result {
        val failed = entry.copy(error = error, retryable = canRetry)
        if (runCatching { save(failed) }.isFailure) return Result.retry()
        show(failed)
        return Result.failure()
    }

    private fun show(entry: Entry, uploading: Boolean = false, progress: Float = 0f, canRetry: Boolean = entry.retryable,
                     preparing: Boolean = false, textOnlyRetry: Boolean = false) {
        val row = Outgoing(entry.id, entry.chatId, entry.ownerUid, entry.name, progress, entry.error, uploading,
            entry.error != null && canRetry, preparing, textOnlyRetry, entry.batchId, entry.position)
        visible.update { rows ->
            if (rows.any { it.id == row.id }) rows.map { if (it.id == row.id) row else it } else rows + row
        }
    }

    private fun remove(id: String) {
        unstagedText.remove(id)
        val dir = directory(id)
        // Remove the entry before its files so an interrupted cleanup cannot cause another send.
        AtomicFile(File(dir, "entry.json")).delete()
        dir.deleteRecursively()
        visible.update { rows -> rows.filterNot { it.id == id } }
    }

    private fun directory(id: String) = File(root, id)

    private fun read(id: String): Entry? = try {
        val json = JSONObject(AtomicFile(File(directory(id), "entry.json")).readFully().toString(Charsets.UTF_8))
        Entry(
            id = id,
            ownerUid = json.getString("ownerUid"),
            chatId = json.getString("chatId"),
            peer = json.optString("peer").ifEmpty { null },
            text = json.getString("text"),
            name = json.getString("name"),
            mime = json.getString("mime"),
            type = json.getString("type"),
            size = json.getLong("size"),
            width = json.getInt("width"),
            height = json.getInt("height"),
            payload = json.optString("payload").ifEmpty { null },
            thumbnail = json.optString("thumbnail").ifEmpty { null },
            path = json.optString("path").ifEmpty { null },
            thumbPath = json.optString("thumbPath").ifEmpty { null },
            error = json.optString("error").ifEmpty { null },
            created = json.getLong("created"),
            retryable = json.optBoolean("retryable", true),
            committed = json.optBoolean("committed"),
            batchId = json.optString("batchId").ifEmpty { null },
            position = json.optInt("position"),
            failedAttempts = json.optInt("failedAttempts"),
        )
    } catch (e: Exception) {
        null
    }

    private fun save(entry: Entry) {
        val json = JSONObject()
            .put("ownerUid", entry.ownerUid)
            .put("chatId", entry.chatId)
            .put("peer", entry.peer)
            .put("text", entry.text)
            .put("name", entry.name)
            .put("mime", entry.mime)
            .put("type", entry.type)
            .put("size", entry.size)
            .put("width", entry.width)
            .put("height", entry.height)
            .put("payload", entry.payload)
            .put("thumbnail", entry.thumbnail)
            .put("path", entry.path)
            .put("thumbPath", entry.thumbPath)
            .put("error", entry.error)
            .put("created", entry.created)
            .put("retryable", entry.retryable)
            .put("committed", entry.committed)
            .put("batchId", entry.batchId)
            .put("position", entry.position)
            .put("failedAttempts", entry.failedAttempts)
        val file = AtomicFile(File(directory(entry.id), "entry.json"))
        val output = file.startWrite()
        try {
            output.write(json.toString().toByteArray())
            file.finishWrite(output)
        } catch (e: Exception) {
            file.failWrite(output)
            throw e
        }
    }

    private data class Entry(
        val id: String,
        val ownerUid: String,
        val chatId: String,
        val peer: String?,
        val text: String,
        val name: String,
        val mime: String = "",
        val type: String = "text",
        val size: Long = 0,
        val width: Int = 0,
        val height: Int = 0,
        val payload: String? = null,
        val thumbnail: String? = null,
        val path: String? = null,
        val thumbPath: String? = null,
        val error: String? = null,
        val created: Long = System.currentTimeMillis(),
        val retryable: Boolean = true,
        val committed: Boolean = false,
        val batchId: String? = null,
        val position: Int = 0,
        val failedAttempts: Int = 0,
    )
}

class OutgoingWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString("id") ?: return Result.failure()
        Outbox.initialize(applicationContext)
        return Outbox.deliver(id)
    }
}
