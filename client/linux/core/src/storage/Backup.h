#pragma once

// Перенос переписки (.oshinobu) — общий формат Android/iOS/Linux, client/BACKUP_FORMAT.md
// (эталон — core/backup/BackupFile.kt и ChatBackup.kt). Менять только с новой версией формата.
//
//   "OSHB" | версия (1) | итерации PBKDF2 (uint32 BE) | соль (16) | nonce (12) | шифротекст | тег (16)
//
// Ключ — PBKDF2-HMAC-SHA256(NFC(пароль) в UTF-8), шифр — AES-256-GCM с заголовком в AAD,
// внутри — raw DEFLATE (RFC 1951) от JSON.

#include "storage/StoredMessage.h"

#include <QByteArray>
#include <QJsonObject>
#include <QString>
#include <optional>
#include <stdexcept>

namespace osh {

class ChatStore;

/// Почему файл переноса не открылся — у каждой причины своё сообщение пользователю.
class BackupError : public std::runtime_error {
public:
    enum class Kind { NotABackup, UnsupportedVersion, WrongPassword, Corrupted, WrongAccount };
    explicit BackupError(Kind k, QString ownerLogin = {}) : std::runtime_error("backup error"), kind(k), ownerLogin(std::move(ownerLogin)) {}
    Kind kind;
    /// Для WrongAccount — чей это файл.
    QString ownerLogin;
};

namespace BackupFile {
inline const QString Extension = QStringLiteral("oshinobu");
constexpr quint8 Version = 1;
constexpr quint32 Iterations = 600000;
constexpr int MinPasswordLength = 8;

/// salt/nonce пустые — случайные.
QByteArray seal(const QByteArray &json, const QString &password, quint32 iterations = Iterations, QByteArray salt = {}, QByteArray nonce = {});
/// Расшифрованный JSON; бросает BackupError.
QByteArray open(const QByteArray &file, const QString &password);
QByteArray deriveKey(const QString &password, const QByteArray &salt, quint32 iterations);
} // namespace BackupFile

namespace ChatBackup {
inline const QString Type = QStringLiteral("oshinobu-backup");

struct ImportResult {
    int chats = 0;
    int messages = 0;
};

/// Своё неотправленное (в т.ч. недогруженный файл) не переносится.
bool transferable(const StoredMessage &m);
/// Без шага отправки и путей старого телефона.
StoredMessage stripLocal(StoredMessage m);
/// JSON сообщения для файла — без ключей step, local_preview, local_source.
QJsonObject messageJson(const StoredMessage &m);

/// Содержимое файла: все видимые чаты с историей (главный поток — ChatStore).
QJsonObject buildPayload(ChatStore &chats, const QString &ownerLogin, const std::optional<QString> &ownerAccountId, qint64 now);
/// Проверка владельца и объединение с местными чатами; бросает BackupError.
ImportResult apply(ChatStore &chats, const std::optional<QString> &myLogin, const std::optional<QString> &myAccountId, const QJsonObject &payload);
} // namespace ChatBackup

} // namespace osh
