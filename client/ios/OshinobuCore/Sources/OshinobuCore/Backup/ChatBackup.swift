import Foundation

/**
 * Перенос переписки на другой телефон тем же аккаунтом (client/BACKUP_FORMAT.md,
 * эталон — core/backup/ChatBackup.kt).
 *
 * В файл идут чаты и история; не идут ключи и сессии, неотправленные сообщения,
 * пути к файлам старого телефона и то, что приходит с сервера (мьюты, блокировки,
 * "аккаунт удалён"). Медиа — ссылкой: id файла на сервере и его ключ.
 */
public final class ChatBackup: @unchecked Sendable {
    public struct ImportResult: Equatable, Sendable {
        public let chats: Int
        public let messages: Int
    }

    public static let type = "oshinobu-backup"
    private static let unsent: Set<String> = [MessageStatus.sending, MessageStatus.queued, MessageStatus.failed]

    private let chats: ChatStore
    private let session: Session
    private let afterImport: () async -> Void
    private let now: () -> Int64
    private let iterations: UInt32

    public init(chats: ChatStore, session: Session, afterImport: @escaping () async -> Void = {},
                now: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) },
                iterations: UInt32 = BackupFile.iterations) {
        self.chats = chats
        self.session = session
        self.afterImport = afterImport
        self.now = now
        self.iterations = iterations
    }

    /// Своё неотправленное (в т.ч. недогруженный файл) не переносится.
    public static func transferable(_ m: StoredMessage) -> Bool { !(m.isMine && unsent.contains(m.status)) }

    /// Без шага отправки и путей старого телефона (в JSON эти ключи тогда не пишутся).
    public static func stripLocal(_ m: StoredMessage) -> StoredMessage {
        var m = m
        m.processingStep = nil
        m.localPreviewPath = nil
        m.localSourcePath = nil
        return m
    }

    /// Готовый файл .oshinobu.
    public func export(password: String) throws -> Data {
        guard let login = session.login else { throw BackupError.corrupted }
        let encoder = JSONEncoder()
        let chatsJson: [[String: Any]] = try chats.exportChats().map { chat, messages in
            let list = try messages.filter(Self.transferable).map { m -> Any in
                try JSONSerialization.jsonObject(with: encoder.encode(Self.stripLocal(m)))
            }
            return [
                "login": chat.peerLogin,
                "account_id": orNull(chat.lastKnownAccountId),
                "device_id": orNull(chat.lastKnownDeviceId),
                "unread": chat.unreadCount,
                "chat_pinned_at": orNull(chat.chatPinnedAt),
                "pinned_message_id": orNull(chat.pinnedMessageId),
                "messages": list,
            ]
        }
        let payload: [String: Any] = [
            "type": Self.type,
            "created_at": now(),
            "owner_login": login,
            "owner_account_id": orNull(session.accountId),
            "chats": chatsJson,
        ]
        return try BackupFile.seal(JSONSerialization.data(withJSONObject: payload), password: password, iterations: iterations)
    }

    /// Бросает [BackupError]; при успехе чаты уже объединены с местными.
    public func importFile(_ file: Data, password: String) async throws -> ImportResult {
        let plain = try BackupFile.open(file, password: password)
        guard let payload = (try? JSONSerialization.jsonObject(with: plain)) as? [String: Any],
              payload["type"] as? String == Self.type,
              let ownerLogin = payload["owner_login"] as? String else { throw BackupError.corrupted }
        let ownerAccount = payload["owner_account_id"] as? String
        let same: Bool
        if let ownerAccount, let mine = session.accountId { same = ownerAccount == mine } else { same = ownerLogin == session.login }
        guard same else { throw BackupError.wrongAccount(ownerLogin: ownerLogin) }

        let decoder = JSONDecoder()
        var parsed: [(ChatSummary, [StoredMessage])] = []
        for case let j as [String: Any] in (payload["chats"] as? [Any]) ?? [] {
            guard let login = j["login"] as? String else { throw BackupError.corrupted }
            var chat = ChatSummary(peerLogin: login, lastKnownAccountId: j["account_id"] as? String, lastKnownDeviceId: j["device_id"] as? String)
            chat.unreadCount = max(0, (j["unread"] as? NSNumber)?.intValue ?? 0)
            chat.chatPinnedAt = (j["chat_pinned_at"] as? NSNumber)?.int64Value
            chat.pinnedMessageId = j["pinned_message_id"] as? String
            var messages: [StoredMessage] = []
            for raw in (j["messages"] as? [Any]) ?? [] {
                guard let m = try? decoder.decode(StoredMessage.self, from: JSONSerialization.data(withJSONObject: raw)) else {
                    throw BackupError.corrupted
                }
                if !m.messageId.isEmpty { messages.append(m) }
            }
            parsed.append((chat, messages))
        }
        var added = 0, touched = 0
        for (chat, messages) in parsed where chat.peerLogin != ChatStore.legacyNotesLogin {
            let n = chats.importChat(chat, messages.filter(Self.transferable).map(Self.stripLocal))
            added += n
            if n > 0 { touched += 1 }
        }
        await afterImport()
        return ImportResult(chats: touched, messages: added)
    }
}

/// null в JSON вместо пропуска ключа — как пишет эталон на Kotlin.
private func orNull(_ value: Any?) -> Any { value ?? NSNull() }
