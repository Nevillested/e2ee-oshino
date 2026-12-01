import CommonCrypto
import Foundation

/**
 * Файл переноса переписки (.oshinobu) — общий формат Android/iOS/Linux,
 * client/BACKUP_FORMAT.md (эталон — core/backup/BackupFile.kt). Менять только
 * с новой версией формата.
 *
 *   "OSHB" | версия (1) | итерации PBKDF2 (uint32 BE) | соль (16) | nonce (12) | шифротекст | тег (16)
 *
 * Ключ — PBKDF2-HMAC-SHA256(NFC(пароль) в UTF-8), шифр — AES-256-GCM с заголовком
 * в AAD, внутри — raw DEFLATE от JSON (NSData .zlib — именно raw DEFLATE, RFC 1951).
 */
public enum BackupFile {
    public static let fileExtension = "oshinobu"
    public static let version: UInt8 = 1
    public static let iterations: UInt32 = 600_000
    public static let minPasswordLength = 8

    private static let magic = Data("OSHB".utf8)
    private static let saltBytes = 16
    private static let headerBytes = 4 + 1 + 4 + saltBytes + AesGcm.nonceBytes
    /// Чужой файл не должен заставить считать ключ часами.
    private static let maxIterations: UInt32 = 10_000_000
    /// Предел распакованного JSON. Распаковывается только прошедшее проверку тега, то есть
    /// файл, сделанный с этим паролем.
    private static let maxPlainBytes = 512 * 1024 * 1024

    public static func seal(_ json: Data, password: String, iterations: UInt32 = iterations,
                            salt: Data = randomBytes(16), nonce: Data = randomBytes(AesGcm.nonceBytes)) throws -> Data {
        var header = magic
        header.append(version)
        withUnsafeBytes(of: iterations.bigEndian) { header.append(contentsOf: $0) }
        header.append(salt)
        header.append(nonce)
        let compressed = try (json as NSData).compressed(using: .zlib) as Data
        let box = try AesGcm.encrypt(key: deriveKey(password, salt: salt, iterations: iterations), plaintext: compressed, aad: header, nonce: nonce)
        return header + box.ciphertext + box.mac
    }

    /// Расшифрованный JSON; бросает [BackupError].
    public static func open(_ file: Data, password: String) throws -> Data {
        let bytes = [UInt8](file)
        guard bytes.count >= headerBytes + AesGcm.tagBytes, Data(bytes[0..<4]) == magic else { throw BackupError.notABackup }
        guard bytes[4] == version else { throw BackupError.unsupportedVersion(Int(bytes[4])) }
        let iterations = bytes[5..<9].reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
        guard (1...maxIterations).contains(iterations) else { throw BackupError.notABackup }
        let salt = Data(bytes[9..<(9 + saltBytes)])
        let nonce = Data(bytes[(9 + saltBytes)..<headerBytes])
        let header = Data(bytes[0..<headerBytes])
        let box = SealedBox(nonce: nonce, ciphertext: Data(bytes[headerBytes..<(bytes.count - AesGcm.tagBytes)]),
                            mac: Data(bytes[(bytes.count - AesGcm.tagBytes)...]))
        let compressed: Data
        do {
            compressed = try AesGcm.decrypt(key: deriveKey(password, salt: salt, iterations: iterations), box: box, aad: header)
        } catch {
            // неверный пароль и повреждённый файл GCM не различает
            throw BackupError.wrongPassword
        }
        guard let plain = try? (compressed as NSData).decompressed(using: .zlib) as Data, plain.count <= maxPlainBytes else {
            throw BackupError.corrupted
        }
        return plain
    }

    static func deriveKey(_ password: String, salt: Data, iterations: UInt32) -> Data {
        let pw = Array(password.precomposedStringWithCanonicalMapping.utf8)
        // у пустого массива нет адреса — буфер в один байт, длина передаётся настоящая (0)
        let buffer = pw.isEmpty ? [UInt8(0)] : pw
        var out = [UInt8](repeating: 0, count: 32)
        let status = salt.withUnsafeBytes { s in
            buffer.withUnsafeBufferPointer { p in
                p.baseAddress!.withMemoryRebound(to: Int8.self, capacity: buffer.count) { pp in
                    CCKeyDerivationPBKDF(CCPBKDFAlgorithm(kCCPBKDF2), pp, pw.count,
                                         s.bindMemory(to: UInt8.self).baseAddress, salt.count,
                                         CCPseudoRandomAlgorithm(kCCPRFHmacAlgSHA256), iterations, &out, out.count)
                }
            }
        }
        precondition(status == kCCSuccess, "PBKDF2 failed: \(status)")
        return Data(out)
    }
}

/// Почему файл переноса не открылся — у каждой причины своё сообщение пользователю.
public enum BackupError: Error, Equatable {
    case notABackup
    case unsupportedVersion(Int)
    case wrongPassword
    case corrupted
    case wrongAccount(ownerLogin: String)
}
