package com.oshinobu.core.backup

import com.oshinobu.core.optInt
import com.oshinobu.core.optLong
import com.oshinobu.core.optObjects
import com.oshinobu.core.optString
import com.oshinobu.core.storage.ChatStore
import com.oshinobu.core.storage.ChatSummary
import com.oshinobu.core.storage.MessageStatus
import com.oshinobu.core.storage.Session
import com.oshinobu.core.storage.StoredMessage
import com.oshinobu.core.string
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Перенос переписки на другой телефон тем же аккаунтом (client/BACKUP_FORMAT.md).
 *
 * В файл идут чаты и история; не идут ключи и сессии (на новом телефоне своё
 * устройство), неотправленные сообщения, пути к файлам старого телефона и то,
 * что приходит с сервера (мьюты, блокировки, "аккаунт удалён"). Медиа — ссылкой:
 * id файла на сервере и его ключ, сервер отдаёт файл любому устройству аккаунта.
 */
class ChatBackup(
    private val chats: ChatStore,
    private val session: Session,
    /** После импорта: подтянуть с сервера мьюты и блокировки новых чатов. */
    private val afterImport: suspend () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val iterations: Int = BackupFile.ITERATIONS,
) {
    data class ImportResult(val chats: Int, val messages: Int)

    /** Готовый файл .oshinobu. */
    suspend fun export(password: String): ByteArray {
        val login = session.login ?: error("not signed in")
        val payload = buildJsonObject {
            put("type", TYPE)
            put("created_at", now())
            put("owner_login", login)
            put("owner_account_id", session.accountId)
            put("chats", JsonArray(chats.exportChats().map { (chat, messages) -> chatJson(chat, messages) }))
        }
        return BackupFile.seal(payload.toString().toByteArray(Charsets.UTF_8), password, iterations)
    }

    /** Бросает [BackupException]; при успехе чаты уже объединены с местными. */
    suspend fun import(file: ByteArray, password: String): ImportResult {
        val payload = try {
            Json.parseToJsonElement(BackupFile.open(file, password).toString(Charsets.UTF_8)).jsonObject
        } catch (e: BackupException) {
            throw e
        } catch (_: Exception) {
            throw BackupException.Corrupted()
        }
        if (payload.optString("type") != TYPE) throw BackupException.Corrupted()
        val ownerLogin = payload.optString("owner_login") ?: throw BackupException.Corrupted()
        val ownerAccount = payload.optString("owner_account_id")
        val myAccount = session.accountId
        val sameAccount = if (ownerAccount != null && myAccount != null) ownerAccount == myAccount else ownerLogin == session.login
        if (!sameAccount) throw BackupException.WrongAccount(ownerLogin)

        val parsed = try {
            payload.optObjects("chats").map(::parseChat)
        } catch (_: Exception) {
            throw BackupException.Corrupted()
        }
        var added = 0
        var touched = 0
        for ((chat, messages) in parsed) {
            if (chat.peerLogin == ChatStore.LEGACY_NOTES_LOGIN) continue
            val n = chats.importChat(chat, messages.filter(::transferable).map(::stripLocal))
            added += n
            if (n > 0) touched++
        }
        afterImport()
        return ImportResult(touched, added)
    }

    private fun chatJson(chat: ChatSummary, messages: List<StoredMessage>) = buildJsonObject {
        put("login", chat.peerLogin)
        put("account_id", chat.lastKnownAccountId)
        put("device_id", chat.lastKnownDeviceId)
        put("unread", chat.unreadCount)
        put("chat_pinned_at", chat.chatPinnedAt)
        put("pinned_message_id", chat.pinnedMessageId)
        put("messages", JsonArray(messages.filter(::transferable).map { messageJson(stripLocal(it)) }))
    }

    private fun parseChat(j: JsonObject): Pair<ChatSummary, List<StoredMessage>> {
        val chat = ChatSummary(
            peerLogin = j.string("login"),
            lastMessage = "",
            lastTimestamp = 0,
            lastKnownAccountId = j.optString("account_id"),
            lastKnownDeviceId = j.optString("device_id"),
            unreadCount = (j.optInt("unread") ?: 0).coerceAtLeast(0),
            chatPinnedAt = j.optLong("chat_pinned_at"),
            pinnedMessageId = j.optString("pinned_message_id"),
        )
        val messages = j.optObjects("messages").map(StoredMessage::fromJson).filter { it.messageId.isNotEmpty() }
        return chat to messages
    }

    companion object {
        const val TYPE = "oshinobu-backup"

        /** Ключи StoredMessage, которые в файл не пишутся: шаг отправки и пути на старом телефоне. */
        private val LOCAL_KEYS = setOf("step", "local_preview", "local_source")

        private val UNSENT = setOf(MessageStatus.SENDING, MessageStatus.QUEUED, MessageStatus.FAILED)

        /** Своё неотправленное (в т.ч. недогруженный файл) не переносится. */
        fun transferable(m: StoredMessage): Boolean = !(m.isMine && m.status in UNSENT)

        fun stripLocal(m: StoredMessage): StoredMessage =
            m.copy(processingStep = null, localPreviewPath = null, localSourcePath = null)

        fun messageJson(m: StoredMessage): JsonObject = JsonObject(m.toJson().filterKeys { it !in LOCAL_KEYS })
    }
}
