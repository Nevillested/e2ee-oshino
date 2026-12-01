#include "storage/Backup.h"

#include "crypto/Primitives.h"
#include "storage/ChatStore.h"

#include <QJsonArray>
#include <QtEndian>
#include <openssl/evp.h>
#include <zlib.h>

#include <algorithm>

namespace osh {

namespace {
const QByteArray Magic = QByteArrayLiteral("OSHB");
constexpr int SaltBytes = 16;
constexpr int HeaderBytes = 4 + 1 + 4 + SaltBytes + AesGcm::NonceBytes;
/// Чужой файл не должен заставить считать ключ часами.
constexpr quint32 MaxIterations = 10000000;
/// Предел распакованного JSON (распаковывается только прошедшее проверку тега).
constexpr qsizetype MaxPlainBytes = 512LL * 1024 * 1024;

QByteArray rawDeflate(const QByteArray &in) {
    z_stream z{};
    if (deflateInit2(&z, Z_DEFAULT_COMPRESSION, Z_DEFLATED, -15, 8, Z_DEFAULT_STRATEGY) != Z_OK) throw std::runtime_error("deflateInit2");
    QByteArray out(int(deflateBound(&z, uLong(in.size()))), Qt::Uninitialized);
    z.next_in = reinterpret_cast<Bytef *>(const_cast<char *>(in.constData()));
    z.avail_in = uInt(in.size());
    z.next_out = reinterpret_cast<Bytef *>(out.data());
    z.avail_out = uInt(out.size());
    const int rc = deflate(&z, Z_FINISH);
    const auto produced = qsizetype(z.total_out);
    deflateEnd(&z);
    if (rc != Z_STREAM_END) throw std::runtime_error("deflate");
    out.truncate(produced);
    return out;
}

QByteArray rawInflate(const QByteArray &in) {
    z_stream z{};
    if (inflateInit2(&z, -15) != Z_OK) throw BackupError(BackupError::Kind::Corrupted);
    z.next_in = reinterpret_cast<Bytef *>(const_cast<char *>(in.constData()));
    z.avail_in = uInt(in.size());
    QByteArray out;
    char chunk[64 * 1024];
    int rc = Z_OK;
    while (rc != Z_STREAM_END) {
        z.next_out = reinterpret_cast<Bytef *>(chunk);
        z.avail_out = sizeof(chunk);
        rc = inflate(&z, Z_NO_FLUSH);
        if (rc != Z_OK && rc != Z_STREAM_END) break;
        out.append(chunk, qsizetype(sizeof(chunk) - z.avail_out));
        if (out.size() > MaxPlainBytes) break;
        // вход кончился, а поток — нет: файл обрезан
        if (rc == Z_OK && z.avail_in == 0 && z.avail_out != 0) break;
    }
    inflateEnd(&z);
    if (rc != Z_STREAM_END || out.size() > MaxPlainBytes) throw BackupError(BackupError::Kind::Corrupted);
    return out;
}

QJsonValue orNull(const std::optional<QString> &v) { return v ? QJsonValue(*v) : QJsonValue(QJsonValue::Null); }
QJsonValue orNull(const std::optional<qint64> &v) { return v ? QJsonValue(*v) : QJsonValue(QJsonValue::Null); }
std::optional<QString> optString(const QJsonObject &j, const QString &k) {
    const QJsonValue v = j.value(k);
    return v.isString() ? std::optional<QString>(v.toString()) : std::nullopt;
}
} // namespace

// ---------------- контейнер ----------------

QByteArray BackupFile::deriveKey(const QString &password, const QByteArray &salt, quint32 iterations) {
    const QByteArray pw = password.normalized(QString::NormalizationForm_C).toUtf8();
    QByteArray out(32, Qt::Uninitialized);
    if (PKCS5_PBKDF2_HMAC(pw.constData(), int(pw.size()), reinterpret_cast<const unsigned char *>(salt.constData()), int(salt.size()),
                          int(iterations), EVP_sha256(), int(out.size()), reinterpret_cast<unsigned char *>(out.data())) != 1) {
        throw std::runtime_error("PBKDF2");
    }
    return out;
}

QByteArray BackupFile::seal(const QByteArray &json, const QString &password, quint32 iterations, QByteArray salt, QByteArray nonce) {
    if (salt.isEmpty()) salt = randomBytes(SaltBytes);
    if (nonce.isEmpty()) nonce = randomBytes(AesGcm::NonceBytes);
    QByteArray header = Magic;
    header.append(char(Version));
    char be[4];
    qToBigEndian<quint32>(iterations, be);
    header.append(be, 4);
    header.append(salt);
    header.append(nonce);
    const SealedBox box = AesGcm::encrypt(deriveKey(password, salt, iterations), rawDeflate(json), header, nonce);
    return header + box.ciphertext + box.mac;
}

QByteArray BackupFile::open(const QByteArray &file, const QString &password) {
    if (file.size() < HeaderBytes + AesGcm::TagBytes || !file.startsWith(Magic)) throw BackupError(BackupError::Kind::NotABackup);
    if (quint8(file[4]) != Version) throw BackupError(BackupError::Kind::UnsupportedVersion);
    const quint32 iterations = qFromBigEndian<quint32>(file.constData() + 5);
    if (iterations < 1 || iterations > MaxIterations) throw BackupError(BackupError::Kind::NotABackup);
    const QByteArray salt = file.mid(9, SaltBytes);
    const QByteArray header = file.left(HeaderBytes);
    const SealedBox box{file.mid(9 + SaltBytes, AesGcm::NonceBytes), file.mid(HeaderBytes, file.size() - HeaderBytes - AesGcm::TagBytes),
                        file.right(AesGcm::TagBytes)};
    QByteArray compressed;
    try {
        compressed = AesGcm::decrypt(deriveKey(password, salt, iterations), box, header);
    } catch (const std::exception &) {
        // неверный пароль и повреждённый файл GCM не различает
        throw BackupError(BackupError::Kind::WrongPassword);
    }
    return rawInflate(compressed);
}

// ---------------- содержимое ----------------

bool ChatBackup::transferable(const StoredMessage &m) {
    return !(m.isMine && (m.status == MessageStatus::Sending || m.status == MessageStatus::Queued || m.status == MessageStatus::Failed));
}

StoredMessage ChatBackup::stripLocal(StoredMessage m) {
    m.processingStep.reset();
    m.localPreviewPath.reset();
    m.localSourcePath.reset();
    return m;
}

QJsonObject ChatBackup::messageJson(const StoredMessage &m) {
    QJsonObject j = m.toJson();
    j.remove(QStringLiteral("step"));
    j.remove(QStringLiteral("local_preview"));
    j.remove(QStringLiteral("local_source"));
    return j;
}

QJsonObject ChatBackup::buildPayload(ChatStore &chats, const QString &ownerLogin, const std::optional<QString> &ownerAccountId, qint64 now) {
    QJsonArray list;
    for (const ChatSummary &c : chats.knownPeers()) {
        QJsonArray messages;
        for (const StoredMessage &m : chats.messages(c.peerLogin)) {
            if (transferable(m)) messages.append(messageJson(stripLocal(m)));
        }
        list.append(QJsonObject{
            {"login", c.peerLogin},
            {"account_id", orNull(c.lastKnownAccountId)},
            {"device_id", orNull(c.lastKnownDeviceId)},
            {"unread", c.unreadCount},
            {"chat_pinned_at", orNull(c.chatPinnedAt)},
            {"pinned_message_id", orNull(c.pinnedMessageId)},
            {"messages", messages},
        });
    }
    return QJsonObject{
        {"type", Type}, {"created_at", now}, {"owner_login", ownerLogin}, {"owner_account_id", orNull(ownerAccountId)}, {"chats", list},
    };
}

ChatBackup::ImportResult ChatBackup::apply(ChatStore &chats, const std::optional<QString> &myLogin, const std::optional<QString> &myAccountId,
                                           const QJsonObject &payload) {
    const auto ownerLogin = optString(payload, "owner_login");
    if (payload.value("type").toString() != Type || !ownerLogin) throw BackupError(BackupError::Kind::Corrupted);
    const auto ownerAccount = optString(payload, "owner_account_id");
    const bool same = (ownerAccount && myAccountId) ? *ownerAccount == *myAccountId : *ownerLogin == myLogin.value_or(QString());
    if (!same) throw BackupError(BackupError::Kind::WrongAccount, *ownerLogin);

    // сначала разбор целиком: битый файл не должен оставить половину импорта
    QList<std::pair<ChatSummary, QList<StoredMessage>>> parsed;
    for (const QJsonValue &v : payload.value("chats").toArray()) {
        const QJsonObject j = v.toObject();
        const auto login = optString(j, "login");
        if (!login) throw BackupError(BackupError::Kind::Corrupted);
        ChatSummary c;
        c.peerLogin = *login;
        c.lastKnownAccountId = optString(j, "account_id");
        c.lastKnownDeviceId = optString(j, "device_id");
        c.unreadCount = std::max(0, j.value("unread").toInt());
        if (j.value("chat_pinned_at").isDouble()) c.chatPinnedAt = j.value("chat_pinned_at").toInteger();
        c.pinnedMessageId = optString(j, "pinned_message_id");
        QList<StoredMessage> messages;
        for (const QJsonValue &mv : j.value("messages").toArray()) {
            if (!mv.isObject()) throw BackupError(BackupError::Kind::Corrupted);
            const StoredMessage m = StoredMessage::fromJson(mv.toObject());
            if (!m.messageId.isEmpty() && transferable(m)) messages << stripLocal(m);
        }
        parsed << std::pair{c, messages};
    }
    ImportResult result;
    for (const auto &[chat, messages] : parsed) {
        if (chat.peerLogin == QStringLiteral("__notes__")) continue;
        const int n = chats.importChat(chat, messages);
        result.messages += n;
        if (n > 0) ++result.chats;
    }
    return result;
}

} // namespace osh
