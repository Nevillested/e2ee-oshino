import Foundation
import XCTest
@testable import OshinobuCore

/// Перенос переписки (как BackupTest на Android) и общий вектор файла от Android.
final class BackupTests: XCTestCase {
    private struct Phone {
        let chats: ChatStore
        let session: Session
        let backup: ChatBackup

        init(login: String = "alice", accountId: String = "acc-alice") {
            let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
            chats = ChatStore(dirs: AppDirs(documents: root.appendingPathComponent("d"), support: root.appendingPathComponent("s"),
                                            temp: root.appendingPathComponent("t")), now: { 1_000 })
            session = Session(prefs: InMemoryPrefs())
            session.login = login
            session.accountId = accountId
            backup = ChatBackup(chats: chats, session: session, iterations: 1000)
        }
    }

    private let pw = "correct horse"

    func testFileRoundTripAndErrors() throws {
        let json = Data("{\"x\":1}".utf8)
        let file = try BackupFile.seal(json, password: pw, iterations: 1000)
        XCTAssertEqual(try BackupFile.open(file, password: pw), json)
        XCTAssertThrowsError(try BackupFile.open(file, password: "wrong pass")) { XCTAssertEqual($0 as? BackupError, .wrongPassword) }
        var tampered = file
        tampered[10] ^= 1
        XCTAssertThrowsError(try BackupFile.open(tampered, password: pw)) { XCTAssertEqual($0 as? BackupError, .wrongPassword) }
        var future = file
        future[4] = 2
        XCTAssertThrowsError(try BackupFile.open(future, password: pw)) { XCTAssertEqual($0 as? BackupError, .unsupportedVersion(2)) }
        XCTAssertThrowsError(try BackupFile.open(Data("PK\u{3}\u{4}".utf8) + Data(count: 64), password: pw)) { XCTAssertEqual($0 as? BackupError, .notABackup) }
    }

    /// RFC 7914, 11: PBKDF2-HMAC-SHA256("passwd", "salt", 1) — первые 32 байта.
    func testPbkdf2KnownAnswer() {
        let key = BackupFile.deriveKey("passwd", salt: Data("salt".utf8), iterations: 1)
        XCTAssertEqual(key.map { String(format: "%02x", $0) }.joined(), "55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc")
    }

    func testMergeSkipsDuplicatesTombstonesAndUnsent() async throws {
        let old = Phone()
        old.chats.addMessage("bob", StoredMessage(messageId: "m1", text: "старое", isMine: false, timestamp: 1000), accountId: "acc-bob", incrementUnread: true)
        old.chats.addMessage("bob", StoredMessage(messageId: "m2", text: "удалят", isMine: false, timestamp: 2000), incrementUnread: true)
        old.chats.addMessage("bob", StoredMessage(messageId: "m3", text: "общее", isMine: true, timestamp: 3000))
        var unsent = StoredMessage(messageId: "u1", text: "не ушло", isMine: true, timestamp: 4000)
        unsent.status = MessageStatus.failed
        old.chats.addMessage("bob", unsent)
        let file = try old.backup.export(password: pw)

        let new = Phone()
        new.chats.addMessage("bob", StoredMessage(messageId: "m3", text: "общее (местное)", isMine: true, timestamp: 3000))
        new.chats.addMessage("bob", StoredMessage(messageId: "n1", text: "уже здесь", isMine: false, timestamp: 9000), accountId: "acc-bob", incrementUnread: true)
        new.chats.deleteMessages("bob", ["m2"])

        let first = try await new.backup.importFile(file, password: pw)
        XCTAssertEqual(first, ChatBackup.ImportResult(chats: 1, messages: 1))
        XCTAssertEqual(new.chats.messages("bob").map(\.messageId), ["m1", "m3", "n1"])
        XCTAssertEqual(new.chats.messages("bob")[1].text, "общее (местное)")
        XCTAssertEqual(new.chats.peer("bob")?.unreadCount, 2)
        let again = try await new.backup.importFile(file, password: pw)
        XCTAssertEqual(again, ChatBackup.ImportResult(chats: 0, messages: 0))
        XCTAssertEqual(new.chats.peer("bob")?.unreadCount, 2)

        do {
            _ = try await Phone(login: "mallory", accountId: "acc-mallory").backup.importFile(file, password: pw)
            XCTFail("чужой аккаунт")
        } catch {
            XCTAssertEqual(error as? BackupError, .wrongAccount(ownerLogin: "alice"))
        }
    }

    /// Файл, сделанный Android, открывается здесь с тем же результатом.
    func testAndroidVector() async throws {
        let url = try XCTUnwrap(Bundle.module.url(forResource: "backup_v1", withExtension: "json", subdirectory: "Resources"))
        let v = try XCTUnwrap(JSONSerialization.jsonObject(with: Data(contentsOf: url)) as? [String: Any])
        let phone = Phone(login: v["owner_login"] as! String, accountId: v["owner_account_id"] as! String)
        let result = try await phone.backup.importFile(XCTUnwrap(Data(base64Encoded: v["file"] as! String)), password: v["password"] as! String)
        let expected = v["expected"] as! [String: Any]
        XCTAssertEqual(result.messages, expected["added_messages"] as? Int)
        for chat in expected["chats"] as! [[String: Any]] {
            let login = chat["login"] as! String
            let peer = try XCTUnwrap(phone.chats.peer(login))
            XCTAssertEqual(peer.lastKnownAccountId, chat["account_id"] as? String)
            XCTAssertEqual(peer.lastKnownDeviceId, chat["device_id"] as? String)
            XCTAssertEqual(peer.unreadCount, chat["unread"] as? Int)
            XCTAssertEqual(peer.chatPinnedAt, (chat["chat_pinned_at"] as? NSNumber)?.int64Value)
            XCTAssertEqual(peer.pinnedMessageId, chat["pinned_message_id"] as? String)
            let decoder = JSONDecoder()
            let want = try (chat["messages"] as! [Any]).map { try decoder.decode(StoredMessage.self, from: JSONSerialization.data(withJSONObject: $0)) }
            XCTAssertEqual(phone.chats.messages(login), want)
        }
    }
}
