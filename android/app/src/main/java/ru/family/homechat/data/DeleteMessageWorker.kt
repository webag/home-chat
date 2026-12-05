package ru.family.homechat.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import com.google.firebase.firestore.FirebaseFirestoreException

/** Commits an offline deletion with the matching chat-preview update once online. */
class DeleteMessageWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val chatId = inputData.getString("chatId") ?: return Result.failure()
        val messageId = inputData.getString("messageId") ?: return Result.failure()
        val sender = inputData.getString("sender") ?: return Result.failure()
        if (Repo.uid != sender) return Result.retry()
        return try {
            Repo.delete(chatId, messageId, sender)
            Result.success()
        } catch (error: FirebaseFirestoreException) {
            if (canRetry(error) && runAttemptCount < 8) Result.retry() else Result.failure()
        } catch (_: IllegalStateException) {
            if (runAttemptCount < 8) Result.retry() else Result.failure()
        }
    }

    companion object {
        private fun canRetry(error: FirebaseFirestoreException): Boolean = when (error.code) {
            FirebaseFirestoreException.Code.UNAVAILABLE,
            FirebaseFirestoreException.Code.ABORTED,
            FirebaseFirestoreException.Code.DEADLINE_EXCEEDED -> true
            else -> false
        }

        /** Returns true if the deletion was queued for synchronization. */
        suspend fun request(context: Context, chatId: String, messageId: String, sender: String): Boolean {
            try {
                Repo.delete(chatId, messageId, sender)
                return false
            } catch (error: FirebaseFirestoreException) {
                if (!canRetry(error)) throw error
            }
            val work = OneTimeWorkRequestBuilder<DeleteMessageWorker>()
                .setInputData(workDataOf("chatId" to chatId, "messageId" to messageId, "sender" to sender))
                .setConstraints(Constraints(requiredNetworkType = NetworkType.CONNECTED))
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork("delete/$sender/$chatId/$messageId", ExistingWorkPolicy.KEEP, work).await()
            return true
        }
    }
}
