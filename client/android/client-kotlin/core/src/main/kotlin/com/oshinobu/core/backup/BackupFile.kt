package com.oshinobu.core.backup

import com.oshinobu.core.crypto.AesGcm
import com.oshinobu.core.crypto.SealedBox
import com.oshinobu.core.crypto.randomBytes
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.text.Normalizer
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.AEADBadTagException
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Файл переноса переписки (.oshinobu) — один формат для Android, iOS и Linux,
 * описан в client/BACKUP_FORMAT.md. Менять только с новой версией формата.
 *
 *   "OSHB" | версия (1 байт) | итерации PBKDF2 (uint32 BE) | соль (16) | nonce (12) | шифротекст | тег (16)
 *
 * Ключ: PBKDF2-HMAC-SHA256(NFC(пароль) в UTF-8, соль, итерации) → 32 байта.
 * Шифротекст: AES-256-GCM, AAD — заголовок целиком (первые 37 байт).
 * Открытый текст: JSON переписки в UTF-8, сжатый raw DEFLATE (RFC 1951, без zlib-обёртки).
 */
object BackupFile {
    const val EXTENSION = "oshinobu"
    const val VERSION = 1
    const val ITERATIONS = 600_000
    const val MIN_PASSWORD_LENGTH = 8

    private val MAGIC = byteArrayOf('O'.code.toByte(), 'S'.code.toByte(), 'H'.code.toByte(), 'B'.code.toByte())
    private const val SALT_BYTES = 16
    private const val HEADER_BYTES = 4 + 1 + 4 + SALT_BYTES + AesGcm.NONCE_BYTES

    /** Чужой файл не должен заставить считать ключ часами. */
    private const val MAX_ITERATIONS = 10_000_000

    /** Предел распакованного JSON: защита от "zip-бомбы". */
    private const val MAX_PLAIN_BYTES = 512L * 1024 * 1024

    fun seal(
        json: ByteArray,
        password: String,
        iterations: Int = ITERATIONS,
        salt: ByteArray = randomBytes(SALT_BYTES),
        nonce: ByteArray = randomBytes(AesGcm.NONCE_BYTES),
    ): ByteArray {
        val header = ByteBuffer.allocate(HEADER_BYTES)
            .put(MAGIC).put(VERSION.toByte()).putInt(iterations).put(salt).put(nonce)
            .array()
        val key = deriveKey(password, salt, iterations)
        val box = AesGcm.encrypt(key, deflate(json), aad = header, nonce = nonce)
        return header + box.ciphertext + box.mac
    }

    /** Расшифрованный JSON; бросает [BackupException]. */
    fun open(file: ByteArray, password: String): ByteArray {
        if (file.size < HEADER_BYTES + AesGcm.TAG_BYTES || !file.copyOfRange(0, 4).contentEquals(MAGIC)) {
            throw BackupException.NotABackup()
        }
        val buf = ByteBuffer.wrap(file)
        buf.position(4)
        val version = buf.get().toInt() and 0xff
        if (version != VERSION) throw BackupException.UnsupportedVersion(version)
        val iterations = buf.int
        if (iterations !in 1..MAX_ITERATIONS) throw BackupException.NotABackup()
        val salt = ByteArray(SALT_BYTES).also { buf.get(it) }
        val nonce = ByteArray(AesGcm.NONCE_BYTES).also { buf.get(it) }
        val header = file.copyOfRange(0, HEADER_BYTES)
        val box = SealedBox(
            nonce,
            file.copyOfRange(HEADER_BYTES, file.size - AesGcm.TAG_BYTES),
            file.copyOfRange(file.size - AesGcm.TAG_BYTES, file.size),
        )
        val compressed = try {
            AesGcm.decrypt(deriveKey(password, salt, iterations), box, aad = header)
        } catch (_: AEADBadTagException) {
            // неверный пароль и повреждённый файл GCM не различает
            throw BackupException.WrongPassword()
        }
        return inflate(compressed)
    }

    /** PBKDF2-HMAC-SHA256 на javax.crypto.Mac: PBKDF2WithHmacSHA256 на Android есть только с API 26. */
    internal fun deriveKey(password: String, salt: ByteArray, iterations: Int): ByteArray {
        val pw = Normalizer.normalize(password, Normalizer.Form.NFC).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pw, "HmacSHA256"))
        // ключ 32 байта = один блок PBKDF2 (номер блока 1)
        mac.update(salt)
        var u = mac.doFinal(byteArrayOf(0, 0, 0, 1))
        val out = u.copyOf()
        repeat(iterations - 1) {
            u = mac.doFinal(u)
            for (i in out.indices) out[i] = (out[i].toInt() xor u[i].toInt()).toByte()
        }
        return out
    }

    private fun deflate(data: ByteArray): ByteArray {
        val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
        try {
            deflater.setInput(data)
            deflater.finish()
            val out = ByteArrayOutputStream(maxOf(64, data.size / 4))
            val chunk = ByteArray(64 * 1024)
            while (!deflater.finished()) out.write(chunk, 0, deflater.deflate(chunk))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflate(data: ByteArray): ByteArray {
        val inflater = Inflater(true)
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(data.size * 4)
            val chunk = ByteArray(64 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(chunk)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) throw BackupException.Corrupted()
                out.write(chunk, 0, n)
                if (out.size() > MAX_PLAIN_BYTES) throw BackupException.Corrupted()
            }
            return out.toByteArray()
        } catch (_: DataFormatException) {
            throw BackupException.Corrupted()
        } finally {
            inflater.end()
        }
    }
}

/** Почему файл переноса не открылся — у каждой причины своё сообщение пользователю. */
sealed class BackupException(message: String) : Exception(message) {
    class NotABackup : BackupException("not an Oshinobu backup")
    class UnsupportedVersion(val version: Int) : BackupException("unsupported backup version $version")
    class WrongPassword : BackupException("wrong password or damaged file")
    class Corrupted : BackupException("damaged backup")
    class WrongAccount(val ownerLogin: String) : BackupException("backup belongs to another account")
}
