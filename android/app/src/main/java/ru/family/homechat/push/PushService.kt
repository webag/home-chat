package ru.family.homechat.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.family.homechat.App
import ru.family.homechat.R
import ru.family.homechat.data.NicknameCache
import ru.family.homechat.data.Repo
import ru.family.homechat.ui.MainActivity
import java.util.UUID

class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        CoroutineScope(Dispatchers.IO).launch { Repo.registerPushToken(token) }
    }

    override fun onMessageReceived(m: RemoteMessage) {
        val d = m.data
        val chatId = d["chatId"] ?: return
        if (App.foreground && App.openChatId == chatId) return
        val group = d["group"] == "1"
        val sender = d["senderId"]?.let(NicknameCache::get) ?: d["sender"] ?: ""
        // In direct chats the title is the sender's name, so it gets the custom name too.
        val title = if (group) d["title"] ?: "" else sender
        Notifications.show(this, chatId, d["messageId"], title, sender, d["body"] ?: "", group)
    }
}

object Notifications {
    private const val CHANNEL = "messages"
    private const val ACTION_ID = "markReadActionId"
    private data class Line(val messageId: String?, val sender: String, val body: String)
    private class Conversation {
        val lines = mutableListOf<Line>()
        var actionId: String? = null
    }
    private var historyOwner: String? = null
    private val history = mutableMapOf<String, Conversation>()

    fun createChannel(ctx: Context) {
        val ch = NotificationChannel(CHANNEL, "Сообщения", NotificationManager.IMPORTANCE_HIGH)
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    @Synchronized
    fun show(ctx: Context, chatId: String, messageId: String?, title: String, sender: String, body: String, isGroup: Boolean) {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            && android.os.Build.VERSION.SDK_INT >= 33) return

        val recipient = Repo.uid ?: return
        if (recipient != historyOwner) {
            history.clear()
            historyOwner = recipient
        }
        val conversation = history.getOrPut(chatId) { Conversation() }
        val lines = conversation.lines
        lines += Line(messageId, sender, body)
        if (lines.size > 8) lines.removeAt(0)

        val style = NotificationCompat.MessagingStyle(Person.Builder().setName("Я").build())
            .setConversationTitle(if (isGroup) title else null)
            .setGroupConversation(isGroup)
        lines.forEach { line ->
            style.addMessage(line.body, System.currentTimeMillis(), Person.Builder().setName(line.sender).build())
        }

        val open = PendingIntent.getActivity(
            ctx, chatId.hashCode(),
            Intent(ctx, MainActivity::class.java).putExtra(MainActivity.EXTRA_CHAT, chatId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setColor(0xFF4F7DF3.toInt())
            .setStyle(style)
            .setContentTitle(title)
            .setContentText(body)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
        val messageIds = lines.mapNotNull(Line::messageId).distinct()
        conversation.actionId = null
        if (messageIds.isNotEmpty()) {
            val actionId = UUID.randomUUID().toString()
            conversation.actionId = actionId
            val markRead = MarkReadReceiver.pendingIntent(ctx, actionId, recipient, chatId, messageIds)
            notification
                .addExtras(Bundle().apply { putString(ACTION_ID, actionId) })
                .addAction(NotificationCompat.Action.Builder(0, ctx.getString(R.string.mark_as_read), markRead)
                    .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_MARK_AS_READ)
                    .build())
        }
        @Suppress("MissingPermission")
        NotificationManagerCompat.from(ctx).notify(chatId.hashCode(), notification.build())
    }

    @Synchronized
    fun clearAfterMarkRead(ctx: Context, chatId: String, actionId: String) {
        val conversation = history[chatId]
        val currentActionId = if (conversation != null) conversation.actionId else {
            ctx.getSystemService(NotificationManager::class.java).activeNotifications
                .firstOrNull { it.id == chatId.hashCode() }?.notification?.extras?.getString(ACTION_ID)
        }
        if (currentActionId == actionId) clear(ctx, chatId)
    }

    @Synchronized
    fun clear(ctx: Context, chatId: String) {
        history.remove(chatId)
        NotificationManagerCompat.from(ctx).cancel(chatId.hashCode())
    }
}
