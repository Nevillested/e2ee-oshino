import Foundation

/// Показ экрана в звонке: расширение трансляции (OshinobuBroadcast) снимает экран телефона
/// и передаёт кадры приложению через сокет в общей папке App Group; приложение отдаёт их
/// в WebRTC. Файл общий для обеих сторон.
///
/// Кадр: заголовок 16 байт (big-endian UInt32: длина JPEG, ширина, высота, ориентация
/// CGImagePropertyOrientation), затем JPEG. Обратно приложение ничего не шлёт: закрытое
/// соединение — «прекратить показ».
enum ScreenShareProtocol {
    static let appGroup = "group.space.oshino.oshinobu"
    static let headerSize = 16
    /// Длинная сторона кадра: текст на экране читается, сокет и кодек не захлёбываются.
    static let maxSide: CGFloat = 1280
    /// Не чаще: интерфейс — не видео, плавность не нужна.
    static let framesPerSecond: Double = 15
    /// Защита от мусора в потоке: больше этого JPEG не бывает.
    static let maxFrameBytes = 8 * 1024 * 1024

    /// Путь сокета (короткий — у адреса Unix-сокета предел ~104 байта).
    static var socketPath: String? {
        FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroup)?.appendingPathComponent("ss").path
    }

    static func header(length: Int, width: Int, height: Int, orientation: UInt32) -> Data {
        var data = Data(capacity: headerSize)
        for value in [UInt32(length), UInt32(width), UInt32(height), orientation] {
            withUnsafeBytes(of: value.bigEndian) { data.append(contentsOf: $0) }
        }
        return data
    }

    /// (длина, ширина, высота, ориентация) из первых [headerSize] байт.
    static func parseHeader(_ data: Data) -> (length: Int, width: Int, height: Int, orientation: UInt32) {
        func field(_ i: Int) -> UInt32 {
            data.withUnsafeBytes { raw in UInt32(bigEndian: raw.loadUnaligned(fromByteOffset: i * 4, as: UInt32.self)) }
        }
        return (Int(field(0)), Int(field(1)), Int(field(2)), field(3))
    }
}
