package ru.family.homechat.data

import com.google.android.gms.tasks.Task
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.SetOptions
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.Transaction
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await

object Repo {
    val auth: FirebaseAuth get() = FirebaseAuth.getInstance()
    private val db get() = FirebaseFirestore.getInstance()
    val uid: String? get() = auth.currentUser?.uid

    suspend fun signIn(email: String, pin: String) {
        auth.signInWithEmailAndPassword(email, pin).await()
        registerPushToken()
    }

    suspend fun signOut() {
        val me = uid ?: return
        runCatching {
            val token = FirebaseMessaging.getInstance().token.await()
            db.collection("users").document(me).update("fcmTokens", FieldValue.arrayRemove(token)).await()
        }
        NicknameCache.clear()
        auth.signOut()
    }

    suspend fun registerPushToken(token: String? = null) {
        val me = uid ?: return
        runCatching {
            val t = token ?: FirebaseMessaging.getInstance().token.await()
            db.collection("users").document(me).update("fcmTokens", FieldValue.arrayUnion(t)).await()
        }
    }

    fun members(): Flow<List<Member>> = callbackFlow {
        val reg = db.collection("users").orderBy("order").addSnapshotListener { snap, _ ->
            snap ?: return@addSnapshotListener
            trySend(snap.documents.map {
                Member(it.id, it.getString("name") ?: "?", it.getString("email") ?: "", it.getString("color") ?: "#90A4AE",
                    it.getString("avatar"))
            })
        }
        awaitClose { reg.remove() }
    }

    /** The viewer's own names for contacts; the doc is readable by its owner only (see firestore.rules). */
    private fun contactsDoc(me: String) = db.collection("users").document(me).collection("private").document("contacts")

    @Suppress("UNCHECKED_CAST")
    fun nicknames(me: String): Flow<Map<String, String>> = callbackFlow {
        val reg = contactsDoc(me).addSnapshotListener { snap, _ ->
            snap ?: return@addSnapshotListener
            trySend((snap.get("names") as? Map<String, String>).orEmpty().filterValues { it.isNotBlank() })
        }
        awaitClose { reg.remove() }
    }

    /** Owner-only doc with per-user chat state, kept apart from readBy so senders' read ticks don't change. */
    private fun stateDoc(me: String) = db.collection("users").document(me).collection("private").document("state")

    /** Chats the viewer marked as unread by hand. */
    fun markedUnread(me: String): Flow<Set<String>> = callbackFlow {
        val reg = stateDoc(me).addSnapshotListener { snap, _ ->
            snap ?: return@addSnapshotListener
            trySend((snap.get("unread") as? Map<*, *>).orEmpty().keys.filterIsInstance<String>().toSet())
        }
        awaitClose { reg.remove() }
    }

    fun setMarkedUnread(chatId: String, unread: Boolean) {
        val me = uid ?: return
        val value: Any = if (unread) true else FieldValue.delete()
        stateDoc(me).set(mapOf("unread" to mapOf(chatId to value)), SetOptions.merge())
    }

    /** A blank [name] removes the custom name, bringing back the member's real one. */
    fun setNickname(uid: String, name: String) {
        val me = this.uid ?: return
        val value: Any = name.trim().ifBlank { FieldValue.delete() }
        contactsDoc(me).set(mapOf("names" to mapOf(uid to value)), SetOptions.merge())
    }

    fun chats(me: String): Flow<List<Chat>> = callbackFlow {
        val reg = db.collection("chats").whereArrayContains("members", me).addSnapshotListener { snap, _ ->
            snap ?: return@addSnapshotListener
            trySend(snap.documents.map(Chat::from))
        }
        awaitClose { reg.remove() }
    }

    fun images(chatId: String): Flow<List<Message>> = callbackFlow {
        val reg = db.collection("chats").document(chatId).collection("messages")
            .whereEqualTo("type", "image")
            .addSnapshotListener { snap, _ ->
                snap ?: return@addSnapshotListener
                trySend(snap.documents.map(Message::from).filter { it.file != null })
            }
        awaitClose { reg.remove() }
    }.map { images -> images.sortedWith(compareBy(Message::timestamp, Message::id)) }

    /**
     * The outbox retries with the same ID. A committed message keeps its original
     * timestamp and must not overwrite the preview of a newer message on retry.
     */
    fun send(
        chatId: String, peer: String?, type: String, text: String, file: FileRef?, sender: String, messageId: String,
    ): Task<Void> {
        val chatRef = db.collection("chats").document(chatId)
        val msgRef = chatRef.collection("messages").document(messageId)
        val msg = buildMap<String, Any> {
            put("senderId", sender); put("type", type); put("text", text)
            put("createdAt", FieldValue.serverTimestamp())
            file?.let { put("file", it.toMap()) }
        }
        val chat = buildMap<String, Any> {
            put("lastMessage", messageSummary(messageId, sender, type, text, file, FieldValue.serverTimestamp()))
            put("updatedAt", FieldValue.serverTimestamp())
            if (peer != null) { put("type", "direct"); put("members", listOf(sender, peer).sorted()) }
        }
        return db.runTransaction<Void> { transaction ->
            check(uid == sender) { "Account changed" }
            // The first direct message cannot be read until its chat exists.
            if (transaction.get(chatRef).exists() && transaction.get(msgRef).exists()) return@runTransaction null
            transaction.set(chatRef, chat, SetOptions.merge())
            transaction.set(msgRef, msg)
            null
        }
    }

    private fun messageSummary(
        id: String, sender: String, type: String, text: String, file: FileRef?, at: Any,
    ): Map<String, Any> {
        val preview = when (type) {
            "image" -> "📷 " + text.ifBlank { "Фото" }
            "video" -> "🎬 " + text.ifBlank { "Видео" }
            "file" -> "📎 " + (file?.name ?: "Файл")
            else -> text
        }
        return mapOf("messageId" to id, "senderId" to sender, "text" to preview.take(200), "at" to at)
    }

    fun markRead(chatId: String) {
        val me = uid ?: return
        db.collection("chats").document(chatId).update("readBy.$me", FieldValue.serverTimestamp())
    }

    suspend fun markReadThrough(chatId: String, recipient: String, at: Timestamp) {
        val chat = db.collection("chats").document(chatId)
        val field = FieldPath.of("readBy", recipient)
        db.runTransaction<Unit> { transaction ->
            if (uid != recipient) return@runTransaction
            val snapshot = transaction.get(chat)
            val read = snapshot.get(field) as? Timestamp
            if (snapshot.exists() && (read == null || at > read)) transaction.update(chat, field, at)
        }.await()
    }

    suspend fun markNotificationRead(chatId: String, messageIds: List<String>, recipient: String) {
        val chat = db.collection("chats").document(chatId)
        val readField = FieldPath.of("readBy", recipient)
        db.runTransaction<Unit> { transaction ->
            if (uid != recipient) return@runTransaction
            val chatSnapshot = transaction.get(chat)
            if (!chatSnapshot.exists()) return@runTransaction

            // Pushes can arrive out of order. Use the newest message that was shown.
            val readThrough = messageIds.mapNotNull { id ->
                transaction.get(chat.collection("messages").document(id)).getTimestamp("createdAt")
            }.maxOrNull() ?: return@runTransaction
            val alreadyRead = chatSnapshot.get(readField) as? Timestamp
            if (alreadyRead == null || readThrough > alreadyRead) {
                transaction.update(chat, readField, readThrough)
            }
            transaction.set(stateDoc(recipient), mapOf("unread" to mapOf(chatId to FieldValue.delete())), SetOptions.merge())
        }.await()
    }

    suspend fun delete(chatId: String, messageId: String, sender: String) {
        check(uid == sender) { "Account changed" }
        val chat = db.collection("chats").document(chatId)
        val thread = chat.collection("messages")
        val target = thread.document(messageId)
        repeat(3) {
            val newest = thread.orderBy("createdAt", Query.Direction.DESCENDING).limit(2)
                .get(Source.SERVER).await().documents
            val deleted = db.runTransaction { transaction ->
                check(uid == sender) { "Account changed" }
                val summary = transaction.get(chat)
                val message = transaction.get(target)
                if (!message.exists()) return@runTransaction true

                val previewId = summary.getString("lastMessage.messageId")
                val isPreview = previewId == messageId || (previewId == null &&
                    summary.getString("lastMessage.senderId") == sender &&
                    summary.getTimestamp("lastMessage.at") == message.getTimestamp("createdAt"))
                if (isPreview) {
                    // Retry the query if the newest messages changed between the query and transaction.
                    if (newest.firstOrNull()?.id != messageId) return@runTransaction false
                    val prior = newest.getOrNull(1)?.let { transaction.get(it.reference) }
                    if (prior != null && !prior.exists()) return@runTransaction false
                    setPreview(transaction, chat, prior)
                }
                transaction.delete(target)
                true
            }.await()
            if (deleted) return
        }
        error("Chat changed while deleting the message")
    }

    /** Repairs stale summaries written by older clients when the chat is next opened. */
    suspend fun repairMissingPreview(chatId: String, stale: LastMessage) {
        val sender = uid ?: return
        val staleAt = stale.timestamp ?: return
        val chat = db.collection("chats").document(chatId)
        val latest = chat.collection("messages").orderBy("createdAt", Query.Direction.DESCENDING).limit(1)
            .get(Source.SERVER).await().documents.firstOrNull()
        if (latest?.getTimestamp("createdAt")?.let { it >= staleAt } == true) return

        db.runTransaction<Unit> { transaction ->
            if (uid != sender) return@runTransaction
            val current = transaction.get(chat)
            if (current.getTimestamp("lastMessage.at") != staleAt ||
                current.getString("lastMessage.senderId") != stale.senderId) return@runTransaction
            val previous = latest?.let { transaction.get(it.reference) }
            if (previous != null && !previous.exists()) return@runTransaction
            setPreview(transaction, chat, previous)
        }.await()
    }

    private fun setPreview(transaction: Transaction, chat: DocumentReference, document: DocumentSnapshot?) {
        val at = document?.getTimestamp("createdAt")
        if (document == null || at == null) {
            transaction.update(chat, mapOf("lastMessage" to FieldValue.delete(), "updatedAt" to FieldValue.delete()))
        } else {
            val message = Message.from(document)
            val preview = messageSummary(message.id, message.senderId, message.type, message.text, message.file, at)
            transaction.update(chat, mapOf("lastMessage" to preview, "updatedAt" to at))
        }
    }
}
