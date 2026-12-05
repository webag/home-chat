package ru.family.homechat.data

import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldPath
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.QuerySnapshot
import com.google.firebase.firestore.Source
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await

private const val PAGE_SIZE = 100

data class MessageHistoryState(
    val messages: List<Message>,
    val snapshotReceived: Boolean = false,
    val snapshotFromCache: Boolean = true,
    val canLoadOlder: Boolean = false,
    val loadingOlder: Boolean = false,
)

/** Owns the newest-page listener and older pages for one open chat. */
class MessageHistory internal constructor(
    chatId: String,
    private val uid: String,
    cache: List<Message>,
    private val chatExists: Flow<Boolean>,
    private val saveCache: (List<Message>) -> Unit,
) {
    private data class Entry(val document: DocumentSnapshot) {
        val message = Message.from(document)
        val timestamp = document.getTimestamp("createdAt", DocumentSnapshot.ServerTimestampBehavior.ESTIMATE)
        val cursor = document.takeIf { it.getTimestamp("createdAt") != null }
    }

    private val newestFirst = compareByDescending<Entry> { it.cursor == null && it.message.pending }
        .thenByDescending { it.timestamp }
        .thenByDescending { it.message.id }
    private val collection = FirebaseFirestore.getInstance().collection("chats").document(chatId).collection("messages")
    private val ordered = collection.orderBy("createdAt", Query.Direction.DESCENDING)
        .orderBy(FieldPath.documentId(), Query.Direction.DESCENDING)
    private val newestQuery = ordered.limit(PAGE_SIZE.toLong())
    private val mutableState = MutableStateFlow(MessageHistoryState(cache))
    val state: StateFlow<MessageHistoryState> = mutableState

    private val mutex = Mutex()
    private var scope: CoroutineScope? = null
    private var live = emptyList<Entry>()
    private val older = mutableMapOf<String, Entry>()
    private val deleted = mutableSetOf<String>()
    private var coverageTail: Entry? = null
    private var serverCursor: Entry? = null
    private var cacheCursor: Entry? = null
    private var serverEnd = false
    private var cacheEnd = false
    private var fromCache = true
    private var serverSnapshotReceived = false
    private var paged = false
    private var loading = false

    suspend fun listen() = coroutineScope {
        scope = this
        try {
            try {
                snapshots().collect(::acceptSnapshot)
            } catch (error: FirebaseFirestoreException) {
                if (error.code != FirebaseFirestoreException.Code.PERMISSION_DENIED || serverSnapshotReceived) {
                    return@coroutineScope
                }
                // A direct chat can be opened before its first send creates the parent document.
                chatExists.first { it }
                try {
                    snapshots().collect(::acceptSnapshot)
                } catch (_: FirebaseFirestoreException) {
                    return@coroutineScope
                }
            }
        } finally {
            scope = null
        }
    }

    private fun snapshots(): Flow<QuerySnapshot> = callbackFlow {
        val listener = newestQuery.addSnapshotListener(MetadataChanges.INCLUDE) { snapshot, error ->
            if (error != null) close(error)
            else if (snapshot != null) trySend(snapshot)
        }
        awaitClose { listener.remove() }
    }

    private suspend fun acceptSnapshot(snapshot: QuerySnapshot) = mutex.withLock {
        if (Repo.uid != uid) return@withLock
        val page = snapshot.documents.map(::Entry)
        val cached = snapshot.metadata.isFromCache
        if (cached && page.isEmpty() && !state.value.snapshotReceived && state.value.messages.isNotEmpty()) {
            return@withLock
        }
        val previousLive = live
        live = page
        fromCache = cached
        saveCache(page.map { it.message }.filterNot { it.id in deleted })
        val tail = page.lastOrNull { it.cursor != null }
        if (!cached) {
            serverSnapshotReceived = true
            val previousTail = coverageTail
            if (paged && previousTail != null && tail != null && newestFirst.compare(tail, previousTail) < 0) {
                retainDisplaced(previousLive, tail)
                publish(snapshotReceived = true)
                // A full newest page can push messages out of the listener. Fetch the interval
                // between the two tails to distinguish evictions from deletions and fill any gap.
                try {
                    repairBoundary(tail, previousTail)
                    coverageTail = tail
                } catch (_: FirebaseFirestoreException) {
                    // Keep the last known rows until a server snapshot can repair the boundary.
                }
            } else {
                coverageTail = tail
            }
            if (!paged) {
                serverEnd = page.size < PAGE_SIZE
            } else if (page.size < PAGE_SIZE && !snapshot.metadata.hasPendingWrites()) {
                older.clear()
                serverEnd = true
            }
            cacheEnd = false
            cacheCursor = null
            if (tail != null) older.values.removeAll { newestFirst.compare(it, tail) <= 0 }
        } else if (tail != null) {
            if (paged) {
                retainDisplaced(previousLive, tail)
            } else if (!serverSnapshotReceived) {
                coverageTail = tail
            }
        }
        publish(snapshotReceived = true)
    }

    private fun retainDisplaced(previousLive: List<Entry>, tail: Entry) {
        previousLive.filter { newestFirst.compare(it, tail) > 0 }.forEach { older[it.message.id] = it }
    }

    private suspend fun repairBoundary(newTail: Entry, previousTail: Entry) {
        var after = checkNotNull(newTail.cursor)
        val end = checkNotNull(previousTail.cursor)
        do {
            val page = ordered.startAfter(after).endAt(end).limit(PAGE_SIZE.toLong()).get(Source.SERVER).await()
            val entries = page.documents.map(::Entry)
            val last = entries.lastOrNull { it.cursor != null }
            val lastCursor = last?.cursor
            val boundary = if (entries.size < PAGE_SIZE) previousTail else last ?: previousTail
            replaceRange(Entry(after), boundary, entries)
            if (entries.size < PAGE_SIZE || lastCursor == null) break
            after = lastCursor
        } while (after.id != end.id)
    }

    private fun replaceRange(after: Entry, end: Entry, entries: List<Entry>) {
        older.values.removeAll { newestFirst.compare(it, after) > 0 && newestFirst.compare(it, end) <= 0 }
        entries.forEach { older[it.message.id] = it }
    }

    fun loadOlder() {
        val session = scope ?: return
        if (loading || !state.value.canLoadOlder || Repo.uid != uid) return
        loading = true
        publish()
        session.launch {
            try {
                mutex.withLock {
                    val tail = live.lastOrNull { it.cursor != null } ?: return@withLock
                    val cursor = if (fromCache) cacheCursor ?: serverCursor else serverCursor
                    val after = cursor?.takeIf { newestFirst.compare(it, tail) > 0 } ?: tail
                    val source = if (fromCache && cacheCursor != null) Source.CACHE else Source.DEFAULT
                    val page = ordered.startAfter(checkNotNull(after.cursor)).limit(PAGE_SIZE.toLong()).get(source).await()
                    if (Repo.uid != uid) return@withLock
                    val entries = page.documents.map(::Entry)
                    val last = entries.lastOrNull { it.cursor != null }
                    paged = true
                    if (page.metadata.isFromCache || fromCache) {
                        // Cached snapshots can omit rows. Keep this page for offline viewing and
                        // restart from a confirmed cursor when the listener reaches the server.
                        entries.forEach { older[it.message.id] = it }
                        cacheCursor = last ?: after
                        cacheEnd = entries.size < PAGE_SIZE
                        fromCache = true
                    } else {
                        if (last != null) replaceRange(after, last, entries)
                        serverCursor = last ?: after
                        serverEnd = entries.size < PAGE_SIZE
                        if (serverEnd) older.values.removeAll { newestFirst.compare(it, serverCursor ?: after) > 0 }
                    }
                }
            } catch (_: FirebaseFirestoreException) {
                // Leave the cursor in place so the same page can be retried.
            } finally {
                loading = false
                publish()
            }
        }
    }

    fun forget(messageId: String) {
        if (Repo.uid != uid) return
        deleted += messageId
        older.remove(messageId)
        saveCache(live.map { it.message }.filterNot { it.id in deleted })
        publish()
    }

    private fun publish(snapshotReceived: Boolean = state.value.snapshotReceived) {
        if (Repo.uid != uid) {
            mutableState.value = MessageHistoryState(emptyList())
            return
        }
        val messages = if (snapshotReceived) {
            (live + older.values).distinctBy { it.message.id }.sortedWith(newestFirst)
                .map { it.message }.filterNot { it.id in deleted }
        } else {
            state.value.messages
        }
        mutableState.value = MessageHistoryState(
            messages = messages,
            snapshotReceived = snapshotReceived,
            snapshotFromCache = fromCache,
            canLoadOlder = live.any { it.cursor != null } && if (fromCache) !cacheEnd else !serverEnd,
            loadingOlder = loading,
        )
    }
}
