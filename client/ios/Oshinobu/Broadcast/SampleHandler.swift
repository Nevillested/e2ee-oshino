import CoreImage
import Darwin
import ImageIO
import ReplayKit

/// Расширение трансляции экрана: кадры экрана телефона → JPEG → сокет приложения
/// (ScreenShareProtocol). Приложение слушает сокет только во время звонка: не слушает —
/// трансляция сразу заканчивается с объяснением. Память расширения ограничена (~50 МБ):
/// в работе не больше одного кадра, лишние пропускаются.
final class SampleHandler: RPBroadcastSampleHandler {
    private let queue = DispatchQueue(label: "oshinobu.broadcast")
    private let context = CIContext(options: [.cacheIntermediates: false])
    private let lock = NSLock()
    /// Кадр кодируется/отправляется — следующие пропускаем (под lock).
    private var busy = false
    private var lastFrameAt: CFTimeInterval = 0
    // дальше — только на queue
    private var fd: Int32 = -1
    private var readSource: DispatchSourceRead?
    private var finished = false

    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {
        queue.async {
            guard self.connect() else { return self.finish(Self.text(ru: "Показ экрана работает только во время звонка в Oshinobu.",
                                                                     en: "Screen sharing works only during an Oshinobu call.")) }
        }
    }

    override func broadcastFinished() {
        queue.async {
            self.finished = true
            self.closeSocket()
        }
    }

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with sampleBufferType: RPSampleBufferType) {
        guard sampleBufferType == .video, let pixels = CMSampleBufferGetImageBuffer(sampleBuffer) else { return }
        let now = CACurrentMediaTime()
        lock.lock()
        let skip = busy || now - lastFrameAt < 1 / ScreenShareProtocol.framesPerSecond
        if !skip {
            busy = true
            lastFrameAt = now
        }
        lock.unlock()
        if skip { return }
        let orientation = (CMGetAttachment(sampleBuffer, key: RPVideoSampleOrientationKey as CFString, attachmentModeOut: nil) as? NSNumber)?.uint32Value
            ?? CGImagePropertyOrientation.up.rawValue
        queue.async {
            self.send(pixels, orientation: orientation)
            self.lock.lock()
            self.busy = false
            self.lock.unlock()
        }
    }

    // MARK: - кадры

    private func send(_ pixels: CVPixelBuffer, orientation: UInt32) {
        guard fd >= 0 else { return }
        let width = CGFloat(CVPixelBufferGetWidth(pixels))
        let height = CGFloat(CVPixelBufferGetHeight(pixels))
        let scale = min(1, ScreenShareProtocol.maxSide / max(width, height))
        var image = CIImage(cvPixelBuffer: pixels)
        if scale < 1 { image = image.transformed(by: CGAffineTransform(scaleX: scale, y: scale)) }
        guard let space = CGColorSpace(name: CGColorSpace.sRGB),
              let jpeg = context.jpegRepresentation(of: image, colorSpace: space,
                                                    options: [CIImageRepresentationOption(rawValue: kCGImageDestinationLossyCompressionQuality as String): 0.6])
        else { return }
        let frame = ScreenShareProtocol.header(length: jpeg.count, width: Int(image.extent.width), height: Int(image.extent.height), orientation: orientation) + jpeg
        if !writeAll(frame) {
            closeSocket()
            finish(Self.text(ru: "Показ экрана в звонке остановлен.", en: "Screen sharing in the call has stopped."))
        }
    }

    private func writeAll(_ data: Data) -> Bool {
        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return false }
            var offset = 0
            while offset < raw.count {
                let n = Darwin.write(fd, base + offset, raw.count - offset)
                if n < 0, errno == EINTR { continue }
                if n <= 0 { return false }
                offset += n
            }
            return true
        }
    }

    // MARK: - сокет

    private func connect() -> Bool {
        guard let path = ScreenShareProtocol.socketPath else { return false }
        let s = socket(AF_UNIX, SOCK_STREAM, 0)
        guard s >= 0 else { return false }
        var on: Int32 = 1
        // приложение закрыло соединение — ошибка записи, а не SIGPIPE, убивающий расширение
        setsockopt(s, SOL_SOCKET, SO_NOSIGPIPE, &on, socklen_t(MemoryLayout<Int32>.size))
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        let bytes = Array(path.utf8)
        guard bytes.count < MemoryLayout.size(ofValue: addr.sun_path) else {
            close(s)
            return false
        }
        withUnsafeMutableBytes(of: &addr.sun_path) { dst in dst.copyBytes(from: bytes) }
        let connected = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { Darwin.connect(s, $0, socklen_t(MemoryLayout<sockaddr_un>.size)) }
        }
        guard connected == 0 else {
            close(s)
            return false
        }
        fd = s
        // приложение ничего не шлёт: конец чтения — оно прекратило показ (кнопкой, концом звонка)
        let source = DispatchSource.makeReadSource(fileDescriptor: s, queue: queue)
        source.setEventHandler { [weak self] in
            var byte: UInt8 = 0
            guard let self, read(s, &byte, 1) <= 0 else { return }
            self.closeSocket()
            self.finish(Self.text(ru: "Показ экрана в звонке остановлен.", en: "Screen sharing in the call has stopped."))
        }
        source.setCancelHandler { close(s) }
        source.resume()
        readSource = source
        return true
    }

    private func closeSocket() {
        guard fd >= 0 else { return }
        fd = -1
        readSource?.cancel() // закроет сокет
        readSource = nil
    }

    /// Закончить трансляцию; iOS покажет [message] как причину.
    private func finish(_ message: String) {
        guard !finished else { return }
        finished = true
        finishBroadcastWithError(NSError(domain: "space.oshino.oshinobu.broadcast", code: 1, userInfo: [NSLocalizedDescriptionKey: message]))
    }

    private static func text(ru: String, en: String) -> String {
        Locale.preferredLanguages.first?.hasPrefix("ru") == true ? ru : en
    }
}
