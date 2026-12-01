// Перенос переписки (storage/Backup.h): контейнер, объединение с местными чатами и общий
// вектор файла от Android (tests/vectors/backup_v1.json — копия из client-kotlin).

#include "crypto/Primitives.h"
#include "storage/Backup.h"
#include "storage/ChatStore.h"
#include "support/Json.h"

#include <QFile>
#include <QJsonArray>
#include <QtTest>

using namespace osh;

namespace {
StoredMessage msg(const QString &id, qint64 ts, const QString &text, bool mine) {
    StoredMessage m;
    m.messageId = id;
    m.timestamp = ts;
    m.text = text;
    m.isMine = mine;
    return m;
}

ChatBackup::ImportResult roundTrip(ChatStore &from, ChatStore &to, const QString &password, const QString &toLogin = "alice",
                                   const QString &toAccount = "acc-alice") {
    const QJsonObject payload = ChatBackup::buildPayload(from, "alice", QString("acc-alice"), 42);
    const QByteArray file = BackupFile::seal(QJsonDocument(payload).toJson(QJsonDocument::Compact), password, 1000);
    return ChatBackup::apply(to, toLogin, toAccount, json::parseObject(BackupFile::open(file, password)));
}

BackupError::Kind errorKind(const std::function<void()> &fn) {
    try {
        fn();
    } catch (const BackupError &e) {
        return e.kind;
    }
    return BackupError::Kind(-1);
}
} // namespace

class BackupTest : public QObject {
    Q_OBJECT

private Q_SLOTS:
    void fileRoundTripAndErrors() {
        const QByteArray json = R"({"x":1})";
        const QByteArray file = BackupFile::seal(json, "correct horse", 1000);
        QCOMPARE(BackupFile::open(file, "correct horse"), json);
        QCOMPARE(errorKind([&] { BackupFile::open(file, "wrong pass"); }), BackupError::Kind::WrongPassword);
        QByteArray tampered = file;
        tampered[10] = char(tampered[10] ^ 1);
        QCOMPARE(errorKind([&] { BackupFile::open(tampered, "correct horse"); }), BackupError::Kind::WrongPassword);
        QByteArray future = file;
        future[4] = 2;
        QCOMPARE(errorKind([&] { BackupFile::open(future, "correct horse"); }), BackupError::Kind::UnsupportedVersion);
        QCOMPARE(errorKind([&] { BackupFile::open(QByteArray("PK\x03\x04") + QByteArray(64, 0), "x"); }), BackupError::Kind::NotABackup);
    }

    /// RFC 7914, 11: PBKDF2-HMAC-SHA256("passwd", "salt", 1) — первые 32 байта.
    void pbkdf2KnownAnswer() {
        QCOMPARE(BackupFile::deriveKey("passwd", "salt", 1).toHex(), QByteArray("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"));
    }

    void mergeSkipsDuplicatesTombstonesAndUnsent() {
        ChatStore old({}, randomBytes(32));
        old.addMessage("bob", msg("m1", 1000, "старое", false), QString("acc-bob"), true);
        old.addMessage("bob", msg("m2", 2000, "удалят", false), std::nullopt, true);
        old.addMessage("bob", msg("m3", 3000, "общее", true));
        StoredMessage unsent = msg("u1", 4000, "не ушло", true);
        unsent.status = MessageStatus::Failed;
        old.addMessage("bob", unsent);

        ChatStore fresh({}, randomBytes(32));
        fresh.addMessage("bob", msg("m3", 3000, "общее (местное)", true));
        fresh.addMessage("bob", msg("n1", 9000, "уже здесь", false), QString("acc-bob"), true);
        fresh.deleteMessages("bob", {"m2"});

        const auto first = roundTrip(old, fresh, "correct horse");
        QCOMPARE(first.messages, 1);
        QCOMPARE(first.chats, 1);
        QStringList ids;
        for (const auto &m : fresh.messages("bob")) ids << m.messageId;
        QCOMPARE(ids, QStringList({"m1", "m3", "n1"}));
        QCOMPARE(fresh.messages("bob")[1].text, QString("общее (местное)"));
        QCOMPARE(fresh.peer("bob")->unreadCount, 2);
        const auto again = roundTrip(old, fresh, "correct horse");
        QCOMPARE(again.messages, 0);
        QCOMPARE(fresh.peer("bob")->unreadCount, 2);

        ChatStore stranger({}, randomBytes(32));
        try {
            roundTrip(old, stranger, "correct horse", "mallory", "acc-mallory");
            QFAIL("чужой аккаунт");
        } catch (const BackupError &e) {
            QCOMPARE(e.kind, BackupError::Kind::WrongAccount);
            QCOMPARE(e.ownerLogin, QString("alice"));
        }
        QVERIFY(stranger.knownPeers().isEmpty());
    }

    /// Файл, сделанный Android, открывается здесь с тем же результатом.
    void androidVector() {
        QFile f(QStringLiteral(VECTORS_DIR "/backup_v1.json"));
        QVERIFY(f.open(QIODevice::ReadOnly));
        const QJsonObject v = json::parseObject(f.readAll());
        ChatStore chats({}, randomBytes(32));
        const QByteArray plain = BackupFile::open(QByteArray::fromBase64(v.value("file").toString().toLatin1()), v.value("password").toString());
        const auto result = ChatBackup::apply(chats, v.value("owner_login").toString(), v.value("owner_account_id").toString(), json::parseObject(plain));
        const QJsonObject expected = v.value("expected").toObject();
        QCOMPARE(result.messages, expected.value("added_messages").toInt());
        for (const QJsonValue &cv : expected.value("chats").toArray()) {
            const QJsonObject c = cv.toObject();
            const QString login = c.value("login").toString();
            const auto peer = chats.peer(login);
            QVERIFY(peer.has_value());
            QCOMPARE(peer->lastKnownAccountId.value_or(QString()), c.value("account_id").toString());
            QCOMPARE(peer->lastKnownDeviceId.value_or(QString()), c.value("device_id").toString());
            QCOMPARE(peer->unreadCount, c.value("unread").toInt());
            QCOMPARE(peer->pinnedMessageId.value_or(QString()), c.value("pinned_message_id").toString());
            const QJsonArray want = c.value("messages").toArray();
            const auto got = chats.messages(login);
            QCOMPARE(got.size(), want.size());
            for (int i = 0; i < got.size(); ++i) {
                QCOMPARE(json::compact(ChatBackup::messageJson(got[i])), json::compact(ChatBackup::messageJson(StoredMessage::fromJson(want[i].toObject()))));
            }
        }
    }
};

QTEST_GUILESS_MAIN(BackupTest)
#include "BackupTest.moc"
