package com.oshinobu.core

import com.oshinobu.core.backup.BackupException
import com.oshinobu.core.backup.BackupFile
import com.oshinobu.core.backup.ChatBackup
import com.oshinobu.core.storage.ChatStore
import com.oshinobu.core.storage.InMemoryPrefs
import com.oshinobu.core.storage.InMemorySecureStore
import com.oshinobu.core.storage.MessageStatus
import com.oshinobu.core.storage.Session
import com.oshinobu.core.storage.StoredMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BackupTest {
    private val pw = "correct horse"

    private class Phone(login: String = "alice", accountId: String = "acc-alice") {
        val chats = ChatStore(InMemorySecureStore())
        val session = Session(InMemoryPrefs()).apply { this.login = login; this.accountId = accountId }
        var synced = 0
        val backup = ChatBackup(chats, session, afterImport = { synced++ }, now = { 42 }, iterations = 1000)
    }

    @Test
    fun `PBKDF2 совпадает с эталонной реализацией JVM`() {
        val salt = ByteArray(16) { it.toByte() }
        val expected = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec("пароль é".toCharArray(), salt, 2000, 256)).encoded
        assertContentEquals(expected, BackupFile.deriveKey("пароль é", salt, 2000))
    }

    @Test
    fun `файл открывается тем же паролем, чужой пароль и подмена — ошибка`() {
        val json = "{\"x\":1}".toByteArray()
        val file = BackupFile.seal(json, pw, iterations = 1000)
        assertContentEquals(json, BackupFile.open(file, pw))
        assertFailsWith<BackupException.WrongPassword> { BackupFile.open(file, "wrong pass") }
        // заголовок под AAD: смена итераций/соли не проходит незамеченной
        val tampered = file.copyOf().also { it[10] = (it[10] + 1).toByte() }
        assertFailsWith<BackupException.WrongPassword> { BackupFile.open(tampered, pw) }
        assertFailsWith<BackupException.NotABackup> { BackupFile.open("PK\u0003\u0004 zip".toByteArray() + ByteArray(64), pw) }
        val future = file.copyOf().also { it[4] = 2 }
        assertFailsWith<BackupException.UnsupportedVersion> { BackupFile.open(future, pw) }
    }

    @Test
    fun `перенос на пустой телефон переносит историю и настройки чата, но не местное и не неотправленное`() = runBlocking {
        val old = Phone()
        val photo = StoredMessage(
            "m2", "подпись", false, 2000, isMedia = true, fileSize = 10, chunked = true, mediaId = "media-1",
            mediaKeyBase64 = "k", mediaNonceBase64 = "n", mediaMacBase64 = "m", isSpoiler = true,
            localPreviewPath = "/old/phone/preview.jpg", groupId = "grp_1", peerReaction = "❤", readReceiptSent = true,
        )
        old.chats.addMessage("bob", StoredMessage("m1", "привет", true, 1000, status = MessageStatus.READ, myReaction = "👍"), accountId = "acc-bob")
        old.chats.addMessage("bob", photo, incrementUnread = true)
        old.chats.addMessage("bob", StoredMessage("m3", "ответ", true, 3000, replyToMessageId = "m2", replyToPreview = "подпись", edited = true))
        old.chats.addMessage("bob", StoredMessage("u1", "не ушло", true, 4000, status = MessageStatus.FAILED))
        old.chats.addMessage("bob", StoredMessage("u2", "", true, 5000, isMedia = true, isFile = true, status = MessageStatus.SENDING, processingStep = "uploading", localSourcePath = "/big.bin"))
        old.chats.addCallLog("bob", "incoming", "answered", 2500, durationSeconds = 61, callId = "c1")
        old.chats.setLastKnownDeviceId("bob", "dev-bob")
        old.chats.setPinned("bob", "m1")
        old.chats.setChatPinned("bob", true)
        old.chats.setChatMuted("bob", true)
        old.chats.setChatBlockedByMe("bob", true)
        old.chats.addMessage(ChatStore.LEGACY_NOTES_LOGIN, StoredMessage("n1", "заметка", true, 100))

        val file = old.backup.export(pw)
        val new = Phone()
        val result = new.backup.import(file, pw)

        assertEquals(ChatBackup.ImportResult(chats = 1, messages = 4), result)
        assertEquals(1, new.synced)
        val got = new.chats.getMessages("bob")
        assertEquals(listOf("m1", "m2", "call_c1", "m3"), got.map { it.messageId })
        assertEquals(photo.copy(localPreviewPath = null), got[1])
        assertEquals("👍", got[0].myReaction)
        assertEquals(MessageStatus.READ, got[0].status)
        assertTrue(got[3].edited)
        assertEquals("m2", got[3].replyToMessageId)
        assertEquals(61L, got[2].callDurationSeconds)

        val chat = new.chats.getKnownPeers().single()
        assertEquals("bob", chat.peerLogin)
        assertEquals("acc-bob", chat.lastKnownAccountId)
        assertEquals("dev-bob", chat.lastKnownDeviceId)
        assertEquals("m1", chat.pinnedMessageId)
        assertTrue(chat.chatPinnedAt != null)
        assertEquals(1, chat.unreadCount)
        assertEquals(3000, chat.lastTimestamp)
        // с сервера, а не из файла
        assertFalse(chat.muted)
        assertFalse(chat.blockedByMe)
        assertTrue(new.chats.getMessages(ChatStore.LEGACY_NOTES_LOGIN).isEmpty())
    }

    @Test
    fun `объединение с уже идущей перепиской - без дублей, удалённое не возвращается, повтор ничего не меняет`() = runBlocking {
        val old = Phone()
        old.chats.addMessage("bob", StoredMessage("m1", "старое", false, 1000), accountId = "acc-bob", incrementUnread = true)
        old.chats.addMessage("bob", StoredMessage("m2", "удалят на новом", false, 2000), incrementUnread = true)
        old.chats.addMessage("bob", StoredMessage("m3", "общее", true, 3000))
        old.chats.addMessage("carol", StoredMessage("c1", "привет", false, 1500), accountId = "acc-carol")
        val file = old.backup.export(pw)

        val new = Phone()
        new.chats.addMessage("bob", StoredMessage("m3", "общее (местное)", true, 3000, status = MessageStatus.READ))
        new.chats.addMessage("bob", StoredMessage("n1", "уже на новом", false, 9000), accountId = "acc-bob", incrementUnread = true)
        // собеседник удалил m2 до импорта — остаётся надгробие
        new.chats.addMessage("bob", StoredMessage("m2", "удалят на новом", false, 2000))
        new.chats.deleteMessages("bob", listOf("m2"))
        new.chats.setLastKnownDeviceId("bob", "dev-bob-new")

        assertEquals(ChatBackup.ImportResult(chats = 2, messages = 2), new.backup.import(file, pw))
        val bob = new.chats.getMessages("bob")
        assertEquals(listOf("m1", "m3", "n1"), bob.map { it.messageId })
        assertEquals("общее (местное)", bob[1].text)
        val summary = new.chats.getKnownPeers().single { it.peerLogin == "bob" }
        assertEquals("dev-bob-new", summary.lastKnownDeviceId)
        assertEquals(9000, summary.lastTimestamp)
        assertEquals(2, summary.unreadCount)

        assertEquals(ChatBackup.ImportResult(chats = 0, messages = 0), new.backup.import(file, pw))
        assertEquals(2, new.chats.getKnownPeers().single { it.peerLogin == "bob" }.unreadCount)
    }

    @Test
    fun `чужой аккаунт и неверный пароль ничего не меняют`() = runBlocking {
        val old = Phone()
        old.chats.addMessage("bob", StoredMessage("m1", "x", false, 1000))
        val file = old.backup.export(pw)

        val stranger = Phone(login = "mallory", accountId = "acc-mallory")
        val e = assertFailsWith<BackupException.WrongAccount> { stranger.backup.import(file, pw) }
        assertEquals("alice", e.ownerLogin)
        assertFailsWith<BackupException.WrongPassword> { Phone().backup.import(file, "wrong pass") }
        assertTrue(stranger.chats.getKnownPeers().isEmpty())
        assertEquals(0, stranger.synced)
    }

    /**
     * Общий вектор для iOS и Linux (vectors/backup_v1.json): файл, сделанный этим
     * клиентом, должен открываться там с тем же результатом. Пароль в векторе —
     * в разложенной форме Unicode (e + U+0301), файл зашифрован составной (é):
     * клиенты обязаны приводить пароль к NFC. Перегенерация (меняет файл, но не
     * ожидания): OSHINOBU_WRITE_BACKUP_VECTOR=1 ./gradlew :core:test --tests '*BackupTest*'.
     */
    @Test
    fun `общий вектор файла переноса открывается и даёт ожидаемые чаты`() = runBlocking {
        val vectorFile = File("src/test/resources/vectors/backup_v1.json")
        if (System.getenv("OSHINOBU_WRITE_BACKUP_VECTOR") == "1") writeVector(vectorFile)
        val v = Json.parseToJsonElement(vectorFile.readText()).jsonObject
        val phone = Phone(login = v.string("owner_login"), accountId = v.string("owner_account_id"))
        val result = phone.backup.import(Base64.getDecoder().decode(v.string("file")), v.string("password"))
        val expected = v["expected"]!!.jsonObject
        assertEquals(expected.optInt("added_messages"), result.messages)
        for (chat in expected.optObjects("chats")) {
            val login = chat.string("login")
            val summary = phone.chats.getKnownPeers().single { it.peerLogin == login }
            assertEquals(chat.optString("account_id"), summary.lastKnownAccountId)
            assertEquals(chat.optString("device_id"), summary.lastKnownDeviceId)
            assertEquals(chat.optInt("unread"), summary.unreadCount)
            assertEquals(chat.optLong("chat_pinned_at"), summary.chatPinnedAt)
            assertEquals(chat.optString("pinned_message_id"), summary.pinnedMessageId)
            val got = phone.chats.getMessages(login).map { ChatBackup.messageJson(it) }
            assertEquals(chat.optObjects("messages").map { JsonObject(it.filterValues { v -> v !is JsonNull }) }, got.map { JsonObject(it.filterValues { v -> v !is JsonNull }) })
        }
    }

    private suspend fun writeVector(target: File) {
        val old = Phone()
        old.chats.addMessage("bob", StoredMessage("m1", "привет 👋", true, 1000, status = MessageStatus.READ, myReaction = "👍"), accountId = "acc-bob")
        old.chats.addMessage(
            "bob",
            StoredMessage(
                "m2", "", false, 2000, isMedia = true, isVideo = true, fileSize = 31_457_280, chunked = true, mediaId = "6f1c2a9e-0000-4000-8000-000000000001",
                mediaKeyBase64 = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=", durationMs = 12_000, groupId = "grp_1",
                localPreviewPath = "/old/preview.jpg", readReceiptSent = true, peerReaction = "❤",
            ),
            incrementUnread = true,
        )
        old.chats.addCallLog("bob", "incoming", "missed", 2500, callId = "c1", incrementUnread = true)
        old.chats.addMessage("bob", StoredMessage("m3", "ответ", true, 3000, replyToMessageId = "m2", replyToPreview = "🎬", edited = true))
        old.chats.addMessage("bob", StoredMessage("u1", "не ушло", true, 4000, status = MessageStatus.FAILED))
        old.chats.setLastKnownDeviceId("bob", "dev-bob")
        old.chats.setPinned("bob", "m3")
        old.chats.addMessage("carol", StoredMessage("c1", "стикер", false, 1500, stickerId = "st-1", readReceiptSent = true), accountId = "acc-carol")

        val composed = "Пароль-\u00e9"
        val payload = Json.parseToJsonElement(
            BackupFile.open(ChatBackup(old.chats, old.session, now = { 1_764_500_000_000 }, iterations = 1000).export(composed), composed).toString(Charsets.UTF_8),
        )
        val file = BackupFile.seal(payload.toString().toByteArray(), composed, 1000, ByteArray(16) { it.toByte() }, ByteArray(12) { (100 + it).toByte() })
        val fresh = Phone()
        val result = fresh.backup.import(file, composed)
        val vector = buildJsonObject {
            put("comment", "Файл переноса v1 от Android; пароль — в разложенной форме (NFD), клиент должен привести его к NFC. client/BACKUP_FORMAT.md")
            put("password", "Пароль-e\u0301")
            put("owner_login", "alice")
            put("owner_account_id", "acc-alice")
            put("file", Base64.getEncoder().encodeToString(file))
            put("expected", buildJsonObject {
                put("added_messages", result.messages)
                put("chats", JsonArray(fresh.chats.getKnownPeers().sortedBy { it.peerLogin }.map { c ->
                    buildJsonObject {
                        put("login", c.peerLogin)
                        put("account_id", c.lastKnownAccountId)
                        put("device_id", c.lastKnownDeviceId)
                        put("unread", c.unreadCount)
                        put("chat_pinned_at", c.chatPinnedAt)
                        put("pinned_message_id", c.pinnedMessageId)
                        put("messages", JsonArray(fresh.chats.getMessages(c.peerLogin).map { ChatBackup.messageJson(it) }))
                    }
                }))
            })
        }
        target.writeText(Json { prettyPrint = true }.encodeToString(JsonObject.serializer(), vector) + "\n")
    }

    @Test
    fun `в файле нет полей старого телефона`() = runBlocking {
        val m = StoredMessage("m1", "", true, 1, status = MessageStatus.SENT, processingStep = "x", localPreviewPath = "/a", localSourcePath = "/b")
        val keys = ChatBackup.messageJson(ChatBackup.stripLocal(m)).keys
        assertFalse("step" in keys || "local_preview" in keys || "local_source" in keys)
        assertNull(ChatBackup.stripLocal(m).localPreviewPath)
    }
}
