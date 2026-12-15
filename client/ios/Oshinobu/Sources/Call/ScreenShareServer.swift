import CoreGraphics
import Darwin
import ImageIO
import WebRTC

/// Приём показа экрана от расширения трансляции (OshinobuBroadcast, ScreenShareProtocol):
/// сокет в общей папке App Group слушается только во время звонка; кадры (JPEG) → пиксели →
/// WebRTC. Поток кадров и сокет — на своей очереди; события для приложения — на главной.
/// Кадры разбираются процессором (ImageIO, CoreGraphics): во время показа приложение в фоне,
/// а фоновым приложениям iOS работать с GPU не даёт.
final class ScreenShareServer: @unchecked Sendable {
    static let shared = ScreenShareServer()

    private let queue = DispatchQueue(label: "oshinobu.screenshare")
    private let lock = NSLock()
    // под lock
    private var sink: ((RTCVideoFrame) -> Void)?
    private var broadcasting = false
    // дальше — только на queue
    private var listenFD: Int32 = -1
    private var listenSource: DispatchSourceRead?
    private var clientFD: Int32 = -1
    private var clientSource: DispatchSourceRead?
    private var buffer = Data()
    private var pool: CVPixelBufferPool?
    private var poolSize = (width: 0, height: 0)

    /// Трансляция началась (первый кадр нового подключения) — на главном потоке.
    var onStarted: (() -> Void)?
    /// Трансляция кончилась сама (остановили в пункте управления, расширение упало) — на главном.
    var onEnded: (() -> Void)?

    /// Идёт трансляция: расширение подключено и шлёт кадры.
    var isBroadcasting: Bool { lock.withLock { broadcasting } }

    /// Куда отдавать кадры (видеоисточник WebRTC); nil — никуда.
    func setSink(_ sink: ((RTCVideoFrame) -> Void)?) { lock.withLock { self.sink = sink } }

    /// Звонок начался: принимать трансляцию.
    func listen() { queue.async { self.openListener() } }

    /// Звонок кончился: трансляцию закончить, сокет закрыть.
    func stopListening() {
        queue.async {
            self.dropClient(notify: false)
            self.listenSource?.cancel()
            self.listenSource = nil
            self.listenFD = -1
        }
    }

    /// Прекратить показ по нашей инициативе (кнопка, смена на камеру): расширение увидит
    /// закрытое соединение и закончит трансляцию.
    func endBroadcast() { queue.async { self.dropClient(notify: false) } }

    // MARK: - сокет

    private func openListener() {
        guard listenFD < 0, let path = ScreenShareProtocol.socketPath else { return }
        unlink(path)
        let s = socket(AF_UNIX, SOCK_STREAM, 0)
        guard s >= 0 else { return log("socket failed: \(errno)") }
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        let bytes = Array(path.utf8)
        guard bytes.count < MemoryLayout.size(ofValue: addr.sun_path) else {
            close(s)
            return log("socket path too long")
        }
        withUnsafeMutableBytes(of: &addr.sun_path) { dst in dst.copyBytes(from: bytes) }
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { bind(s, $0, socklen_t(MemoryLayout<sockaddr_un>.size)) }
        }
        guard bound == 0, Darwin.listen(s, 1) == 0 else {
            close(s)
            return log("bind/listen failed: \(errno)")
        }
        listenFD = s
        let source = DispatchSource.makeReadSource(fileDescriptor: s, queue: queue)
        source.setEventHandler { [weak self] in self?.accept() }
        source.setCancelHandler {
            close(s)
            unlink(path)
        }
        source.resume()
        listenSource = source
    }

    private func accept() {
        let c = Darwin.accept(listenFD, nil, nil)
        guard c >= 0 else { return }
        // новая трансляция вместо старой
        dropClient(notify: true)
        var on: Int32 = 1
        setsockopt(c, SOL_SOCKET, SO_NOSIGPIPE, &on, socklen_t(MemoryLayout<Int32>.size))
        clientFD = c
        buffer.removeAll(keepingCapacity: true)
        let source = DispatchSource.makeReadSource(fileDescriptor: c, queue: queue)
        source.setEventHandler { [weak self] in self?.readClient() }
        source.setCancelHandler { close(c) }
        source.resume()
        clientSource = source
        log("broadcast connected")
    }

    private func dropClient(notify: Bool) {
        guard clientFD >= 0 else { return }
        clientFD = -1
        clientSource?.cancel() // закроет сокет
        clientSource = nil
        buffer.removeAll()
        let was = lock.withLock { () -> Bool in
            let was = broadcasting
            broadcasting = false
            return was
        }
        log("broadcast disconnected")
        if was, notify { DispatchQueue.main.async { self.onEnded?() } }
    }

    private func readClient() {
        var chunk = [UInt8](repeating: 0, count: 64 * 1024)
        let n = read(clientFD, &chunk, chunk.count)
        guard n > 0 else { return dropClient(notify: true) }
        buffer.append(contentsOf: chunk[0..<n])
        while buffer.count >= ScreenShareProtocol.headerSize {
            let header = ScreenShareProtocol.parseHeader(buffer.prefix(ScreenShareProtocol.headerSize))
            guard header.length > 0, header.length <= ScreenShareProtocol.maxFrameBytes else {
                log("bad frame header")
                return dropClient(notify: true)
            }
            let total = ScreenShareProtocol.headerSize + header.length
            guard buffer.count >= total else { break }
            let jpeg = buffer.subdata(in: buffer.startIndex + ScreenShareProtocol.headerSize ..< buffer.startIndex + total)
            buffer.removeSubrange(buffer.startIndex ..< buffer.startIndex + total)
            deliver(jpeg, width: header.width, height: header.height, orientation: header.orientation)
        }
    }

    // MARK: - кадры

    private func deliver(_ jpeg: Data, width: Int, height: Int, orientation: UInt32) {
        let started = lock.withLock { () -> Bool in
            defer { broadcasting = true }
            return !broadcasting
        }
        if started { DispatchQueue.main.async { self.onStarted?() } }
        guard let sink = lock.withLock({ self.sink }), width > 0, height > 0,
              let source = CGImageSourceCreateWithData(jpeg as CFData, nil),
              let image = CGImageSourceCreateImageAtIndex(source, 0, nil),
              let pixels = pixelBuffer(width: image.width, height: image.height),
              draw(image, into: pixels)
        else { return }
        let rotation: RTCVideoRotation = switch CGImagePropertyOrientation(rawValue: orientation) {
        case .left: ._90
        case .down: ._180
        case .right: ._270
        default: ._0
        }
        let timeNs = Int64(CACurrentMediaTime() * 1_000_000_000)
        sink(RTCVideoFrame(buffer: RTCCVPixelBuffer(pixelBuffer: pixels), rotation: rotation, timeStampNs: timeNs))
    }

    private func draw(_ image: CGImage, into pixels: CVPixelBuffer) -> Bool {
        CVPixelBufferLockBaseAddress(pixels, [])
        defer { CVPixelBufferUnlockBaseAddress(pixels, []) }
        guard let context = CGContext(
            data: CVPixelBufferGetBaseAddress(pixels), width: image.width, height: image.height, bitsPerComponent: 8,
            bytesPerRow: CVPixelBufferGetBytesPerRow(pixels), space: CGColorSpaceCreateDeviceRGB(),
            bitmapInfo: CGImageAlphaInfo.noneSkipFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue
        ) else { return false }
        context.draw(image, in: CGRect(x: 0, y: 0, width: image.width, height: image.height))
        return true
    }

    private func pixelBuffer(width: Int, height: Int) -> CVPixelBuffer? {
        if pool == nil || poolSize != (width, height) {
            let attrs: [String: Any] = [
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
                kCVPixelBufferWidthKey as String: width,
                kCVPixelBufferHeightKey as String: height,
                kCVPixelBufferIOSurfacePropertiesKey as String: [:] as [String: Any],
            ]
            var created: CVPixelBufferPool?
            CVPixelBufferPoolCreate(nil, nil, attrs as CFDictionary, &created)
            pool = created
            poolSize = (width, height)
        }
        guard let pool else { return nil }
        var out: CVPixelBuffer?
        CVPixelBufferPoolCreatePixelBuffer(nil, pool, &out)
        return out
    }

    /// Журнал приложения (ставит CallController).
    var logger: (@Sendable (String) -> Void)?

    private func log(_ message: String) { logger?("ScreenShare \(message)") }
}
