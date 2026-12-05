package ru.family.homechat.push

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.google.firebase.Timestamp
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import ru.family.homechat.data.Repo

private const val CHAT_ID = "chatId"
private const val MESSAGE_IDS = "messageIds"
private const val RECIPIENT = "recipient"
private const val READ_SECONDS = "readSeconds"
private const val READ_NANOS = "readNanos"

class MarkReadReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val actionId = intent.data?.schemeSpecificPart ?: return
        val chatId = intent.getStringExtra(CHAT_ID) ?: return
        val messageIds = intent.getStringArrayExtra(MESSAGE_IDS) ?: return
        val recipient = intent.getStringExtra(RECIPIENT) ?: return
        if (recipient != Repo.uid) return

        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val request = OneTimeWorkRequestBuilder<MarkReadWorker>()
                    .setInputData(workDataOf(CHAT_ID to chatId, MESSAGE_IDS to messageIds, RECIPIENT to recipient))
                    .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                    .build()
                val operation = WorkManager.getInstance(app).enqueue(request)
                val queued = runCatching { withTimeoutOrNull(8_000) { operation.await() } }.getOrNull()
                if (queued != null && recipient == Repo.uid) {
                    Notifications.clearAfterMarkRead(app, chatId, actionId)
                }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        fun pendingIntent(
            context: Context, actionId: String, recipient: String, chatId: String, messageIds: List<String>,
        ): PendingIntent {
            val intent = Intent(context, MarkReadReceiver::class.java)
                .setData(Uri.fromParts("homechat-mark-read", actionId, null))
                .putExtra(CHAT_ID, chatId)
                .putExtra(MESSAGE_IDS, messageIds.toTypedArray())
                .putExtra(RECIPIENT, recipient)
            return PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        }
    }
}

class MarkReadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val chatId = inputData.getString(CHAT_ID) ?: return Result.failure()
        val recipient = inputData.getString(RECIPIENT) ?: return Result.failure()
        if (recipient != Repo.uid) return Result.success()

        return try {
            val seconds = inputData.getLong(READ_SECONDS, Long.MIN_VALUE)
            if (seconds != Long.MIN_VALUE) {
                Repo.markReadThrough(chatId, recipient, Timestamp(seconds, inputData.getInt(READ_NANOS, 0)))
            } else {
                val messageIds = inputData.getStringArray(MESSAGE_IDS) ?: return Result.failure()
                Repo.markNotificationRead(chatId, messageIds.toList(), recipient)
            }
            Result.success()
        } catch (e: FirebaseFirestoreException) {
            when (e.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED,
                FirebaseFirestoreException.Code.UNAUTHENTICATED,
                FirebaseFirestoreException.Code.INVALID_ARGUMENT -> Result.failure()
                else -> if (runAttemptCount >= 8) Result.failure() else Result.retry()
            }
        }
    }

    companion object {
        fun enqueueVisibleRead(context: Context, chatId: String, recipient: String, at: Timestamp) {
            val request = OneTimeWorkRequestBuilder<MarkReadWorker>()
                .setInputData(workDataOf(CHAT_ID to chatId, RECIPIENT to recipient,
                    READ_SECONDS to at.seconds, READ_NANOS to at.nanoseconds))
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
