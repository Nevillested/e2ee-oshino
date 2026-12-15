import AVFoundation
import CallKit
import OshinobuCore

/**
 * Звонки через CallKit: системный экран входящего (в том числе на заблокированном
 * телефоне), кнопки гарнитуры и автомобиля, история «Недавние». Громкую связь и
 * датчик приближения у уха iOS ведёт сама — вручную их не трогаем.
 *
 * Входящий при закрытом приложении приходит VoIP-пушем (PushKit): iOS требует
 * показать его через CallKit сразу, ещё до связи с сервером, — экран звонка
 * появляется по пушу, а offer приложение забирает по WebSocket (сервер держит
 * его до подключения). Пока приложение на связи, звонок приходит по WebSocket.
 */
final class CallController: NSObject, CXProviderDelegate, @unchecked Sendable {
    private let core: OshinobuCore
    private let provider: CXProvider
    private let callKit = CXCallController()
    private var uuid: UUID?
    private var tasks: [Task<Void, Never>] = []
    /// Звонок, показанный по пушу (ещё не сопоставлен с offer ядра).
    private var pushedCallId: String?
    /// Его offer по WebSocket ещё не пришёл — ядро о звонке пока не знает.
    private var awaitingOffer = false
    private var pushedTimeout: Task<Void, Never>?
    /// Звук звонка включён нами, а не CallKit (он отказал) — выключать тоже нам.
    private var manualAudio = false
    /// Сколько ждать offer после пуша: связь поднимается не мгновенно, но звонящий
    /// дольше двух минут не ждёт.
    private static let pushedOfferWait: Duration = .seconds(30)

    init(core: OshinobuCore) {
        self.core = core
        let config = CXProviderConfiguration()
        config.supportsVideo = true
        config.maximumCallsPerCallGroup = 1
        config.supportedHandleTypes = [.generic]
        config.includesCallsInRecents = true
        provider = CXProvider(configuration: config)
        super.init()
        provider.setDelegate(self, queue: nil)
        follow()
    }

    /// Состояние контроллера — только на главном потоке (туда же CallKit шлёт делегату).
    private func follow() {
        let calls = core.calls
        followScreenShare(calls)
        tasks.append(Task { @MainActor [weak self] in
            for await incoming in calls.incomingCalls.stream() { self?.reportIncoming(incoming) }
        })
        tasks.append(Task { @MainActor [weak self] in
            for await state in calls.state.stream() {
                guard let self else { return }
                switch state {
                case .idle:
                    self.endSystemCall()
                    self.deactivateManualAudio()
                    ScreenShareServer.shared.stopListening()
                case .incomingRinging:
                    // offer звонка из пуша пришёл: ядро ведёт звонок, ждать больше нечего
                    if self.awaitingOffer {
                        self.awaitingOffer = false
                        self.pushedTimeout?.cancel()
                    }
                case .connected:
                    // показ экрана: трансляцию принимаем только в разговоре
                    ScreenShareServer.shared.listen()
                    self.pushedCallId = nil
                    if let uuid = self.uuid { self.provider.reportOutgoingCall(with: uuid, connectedAt: Date()) }
                default: break
                }
            }
        })
        tasks.append(Task { @MainActor [weak self] in
            guard let self else { return }
            for await problem in calls.problems.stream() {
                // проблема звонка — отчёт в feedback с журналом и состоянием телефона (как на Android)
                let mic = AVAudioApplication.shared.recordPermission == .granted
                self.core.reportCallProblem("\(problem)\nmic=\(mic) ws=\(self.core.ws.status.value)")
            }
        })
    }

    /// Трансляция экрана началась (пользователь выбрал Oshinobu в системном окне) — показываем
    /// экран собеседнику; кончилась сама — ядро узнаёт от WebRTC-сессии (onScreenShareStopped).
    private func followScreenShare(_ calls: CallManager) {
        let server = ScreenShareServer.shared
        let logger = core.logger
        server.logger = { logger.log($0) }
        server.onStarted = {
            Task {
                guard calls.state.value == .connected else { return }
                await calls.setVideoInput(.screen)
            }
        }
    }

    /// Исходящий: CallKit знает о звонке (гарнитура, «Недавние»), сам звонок ведёт ядро.
    func startCall(_ peer: CallPeer) {
        endStaleSystemCalls()
        let id = UUID()
        uuid = id
        let handle = CXHandle(type: .generic, value: peer.login ?? peer.deviceId)
        callKit.request(CXTransaction(action: CXStartCallAction(call: id, handle: handle))) { [weak self] error in
            guard let error, let self else { return }
            self.core.logger.log("CallKit start failed: \(error) — audio activated without CallKit")
            // Звук звонка включает только CallKit (didActivate). Отказал (Elena 2026-12-04:
            // Code=7, «слишком много звонков» — висел незакрытый) — без этого соединение
            // было, а микрофон и динамик молчали у обоих. Включаем сессию сами.
            DispatchQueue.main.async {
                if self.uuid == id { self.uuid = nil }
                self.activateAudioManually()
            }
        }
    }

    /**
     * Системные звонки этого приложения, которых ядро уже не ведёт (не закрылись из-за
     * сбоя или гонки), — закрыть: иначе CallKit упирается в лимит и не даёт начать новый.
     */
    private func endStaleSystemCalls() {
        let stale = callKit.callObserver.calls.filter { !$0.hasEnded }
        guard !stale.isEmpty, core.calls.state.value == .idle, !awaitingOffer else { return }
        for call in stale {
            core.logger.log("CallKit stale call \(call.uuid) ended before a new call")
            provider.reportCall(with: call.uuid, endedAt: Date(), reason: .failed)
        }
        uuid = nil
    }

    private func activateAudioManually() {
        let s = AVAudioSession.sharedInstance()
        do {
            try s.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetoothHFP, .allowBluetoothA2DP])
            try s.setActive(true)
            WebRtcEngine.audioActivated(s)
            manualAudio = true
        } catch {
            core.logger.log("Manual audio activation failed: \(error)")
        }
    }

    /// Звонок кончился — звук, включённый без CallKit, выключаем сами (иначе это сделал бы CallKit).
    private func deactivateManualAudio() {
        guard manualAudio else { return }
        manualAudio = false
        let s = AVAudioSession.sharedInstance()
        WebRtcEngine.audioDeactivated(s)
        try? s.setActive(false, options: .notifyOthersOnDeactivation)
    }

    /**
     * VoIP-пуш о звонке: показать CallKit немедленно (до [completion] — требование
     * iOS). Уже идёт другой звонок — показать и тут же завершить, звонящему «занято».
     */
    func reportPushedCall(callId: String, callerDeviceId: String, completion: @escaping () -> Void) {
        if pushedCallId == callId { return completion() } // повтор того же пуша
        let id = UUID()
        let busy = uuid != nil || core.calls.state.value != .idle
        let login = knownCallerName(callerDeviceId)
        let update = callUpdate(name: login)
        if !busy {
            // сразу, до ответа CallKit: offer по WebSocket может прийти раньше
            uuid = id
            pushedCallId = callId
            awaitingOffer = true
            pushedTimeout?.cancel()
            pushedTimeout = Task { @MainActor [weak self] in
                try? await Task.sleep(for: Self.pushedOfferWait)
                guard !Task.isCancelled, let self, self.awaitingOffer, self.pushedCallId == callId else { return }
                self.core.logger.log("Pushed call \(callId): no offer over WebSocket — ended")
                self.endPushedCall(reason: .failed)
            }
        }
        if login == nil, !busy { refreshCallerName(id, deviceId: callerDeviceId) }
        provider.reportNewIncomingCall(with: id, update: update) { [weak self] error in
            completion()
            guard let self else { return }
            if let error {
                // например, «Не беспокоить» или номер в блокировке — звонка на экране нет
                self.core.logger.log("CallKit pushed call report failed: \(error)")
                if self.pushedCallId == callId { self.endPushedCallLocally() }
                return
            }
            if busy {
                self.provider.reportCall(with: id, endedAt: Date(), reason: .unanswered)
                Task { await self.core.declinePendingCall(callId: callId, busy: true) }
            }
        }
        // связь с сервером — offer ждёт там
        Task { @MainActor in await AppDelegate.shared?.model.launch() }
    }

    /// Звонящий отменил до того, как мы подключились (фоновый пуш call_cancel).
    func cancelPushedCall(callId: String) {
        guard awaitingOffer, pushedCallId == callId else { return }
        endPushedCall(reason: .remoteEnded)
    }

    private func endPushedCall(reason: CXCallEndedReason) {
        pushedTimeout?.cancel()
        pushedTimeout = nil
        pushedCallId = nil
        awaitingOffer = false
        Task { await core.calls.cancelAutoAccept() }
        guard let id = uuid else { return }
        uuid = nil
        provider.reportCall(with: id, endedAt: Date(), reason: reason)
    }

    private func reportIncoming(_ incoming: IncomingCall) {
        let login = incoming.peer.login ?? knownCallerName(incoming.peer.deviceId)
        let update = callUpdate(name: login)
        // offer звонка, уже показанного по пушу, — тот же экран CallKit, только с именем
        if let pushed = pushedCallId, pushed == incoming.callId, let id = uuid {
            pushedTimeout?.cancel()
            pushedCallId = nil
            awaitingOffer = false
            provider.reportCall(with: id, updated: update)
            return
        }
        let id = UUID()
        uuid = id
        if login == nil { refreshCallerName(id, deviceId: incoming.peer.deviceId) }
        provider.reportNewIncomingCall(with: id, update: update) { [weak self] error in
            if let error { self?.core.logger.log("CallKit incoming report failed: \(error)") }
        }
    }

    /// Логин звонящего по его устройству — без сети (владелец устройства или чат с ним).
    private func knownCallerName(_ deviceId: String) -> String? {
        core.router.knownOwner(deviceId)?.login ?? core.chats.knownPeers().first { $0.lastKnownDeviceId == deviceId }?.peerLogin
    }

    /// Экран звонка CallKit. Имя неизвестно — «Oshinobu», а не id устройства: его
    /// CallKit показывал целиком (длинный UUID вместо имени звонящего).
    private func callUpdate(name: String?) -> CXCallUpdate {
        let update = Self.oneOnOneUpdate()
        update.remoteHandle = CXHandle(type: .generic, value: name ?? "Oshinobu")
        update.localizedCallerName = name ?? "Oshinobu"
        return update
    }

    /// Звонок один на один: удержания, объединения и тонового набора у нас нет. По умолчанию
    /// CallKit всё это разрешает — на его экране была кнопка «Удержание», которая ничего не делала,
    /// а второй звонок предлагал «Удержать и ответить».
    private static func oneOnOneUpdate() -> CXCallUpdate {
        let update = CXCallUpdate()
        update.hasVideo = false
        update.supportsHolding = false
        update.supportsGrouping = false
        update.supportsUngrouping = false
        update.supportsDTMF = false
        return update
    }

    /// На устройстве имени нет — спросить сервер и, пока звонок тот же, подставить имя.
    private func refreshCallerName(_ id: UUID, deviceId: String) {
        guard !deviceId.isEmpty else { return }
        Task { @MainActor [weak self] in
            guard let self, let owner = await self.core.router.resolveOwner(deviceId), self.uuid == id else { return }
            self.provider.reportCall(with: id, updated: self.callUpdate(name: owner.login))
        }
    }

    /// Пользователь сам сбросил звонок из пуша — CallKit уже знает, reportCall не нужен.
    private func endPushedCallLocally() {
        pushedTimeout?.cancel()
        pushedTimeout = nil
        pushedCallId = nil
        awaitingOffer = false
        uuid = nil
        Task { await core.calls.cancelAutoAccept() }
    }

    private func endSystemCall() {
        // offer звонка из пуша ещё не пришёл — ядро и не начинало звонок
        guard !awaitingOffer else { return }
        pushedCallId = nil
        guard let id = uuid else { return }
        uuid = nil
        provider.reportCall(with: id, endedAt: Date(), reason: .remoteEnded)
    }

    // MARK: CXProviderDelegate

    func providerDidReset(_ provider: CXProvider) {
        Task { await core.calls.endCall() }
    }

    func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        configureAudioSession()
        provider.reportOutgoingCall(with: action.callUUID, startedConnectingAt: Date())
        // исходящему те же ограничения, что входящему (имя — из handle запроса)
        let update = Self.oneOnOneUpdate()
        update.remoteHandle = action.handle
        provider.reportCall(with: action.callUUID, updated: update)
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        configureAudioSession()
        Task {
            // ответили по пушу, offer ещё в пути — ядро примет его сразу, как придёт
            if awaitingOffer { await core.calls.requestAutoAccept() } else { await core.calls.acceptCall() }
            action.fulfill()
        }
    }

    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        if awaitingOffer, let callId = pushedCallId {
            // offer ещё не пришёл: отклоняем через сервер, без WebSocket
            endPushedCallLocally()
            Task {
                await core.declinePendingCall(callId: callId)
                action.fulfill()
            }
            return
        }
        uuid = nil
        Task {
            if core.calls.state.value == .incomingRinging { await core.calls.declineCall() } else { await core.calls.hangUp() }
            action.fulfill()
        }
    }

    func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        Task {
            if core.calls.micEnabled.value == action.isMuted { await core.calls.toggleMic() }
            action.fulfill()
        }
    }

    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) { WebRtcEngine.audioActivated(audioSession) }
    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) { WebRtcEngine.audioDeactivated(audioSession) }

    /// Режим голосового чата: эхоподавление, у уха — разговорный динамик, датчик приближения — сам iOS.
    private func configureAudioSession() {
        let s = AVAudioSession.sharedInstance()
        try? s.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetoothHFP, .allowBluetoothA2DP])
    }

    /// Громкая связь (кнопка на экране звонка).
}
