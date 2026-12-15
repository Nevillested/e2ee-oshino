package com.oshinobu.core

import com.oshinobu.core.net.ConnectionStatus
import com.oshinobu.core.service.CallPeer
import com.oshinobu.core.service.CallState
import com.oshinobu.core.service.IncomingCall
import com.oshinobu.core.service.VideoInput
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Звонки между двумя клиентами через стенд [TestNetwork]: сигналы
 * зашифрованы настоящим ratchet (первый звонок поднимает X3DH), WebRTC —
 * фейковый автомат offer/answer ([FakeRtcEngine]).
 */
class CallManagerTest {
    private fun TestNetwork.Device.callPeer() = CallPeer(deviceId, login, accountId)

    private suspend fun TestNetwork.callAnswered(alice: TestNetwork.Device, bob: TestNetwork.Device) {
        val incoming = scope.async(start = CoroutineStart.UNDISPATCHED) { bob.calls.incomingCalls.first() }
        alice.calls.startCall(bob.callPeer())
        val call: IncomingCall = incoming.await()
        assertEquals(alice.deviceId, call.peer.deviceId)
        eventually("bob rings") { bob.calls.state.value == CallState.INCOMING_RINGING }
        bob.calls.acceptCall()
        eventually("both connected") {
            alice.calls.state.value == CallState.CONNECTED && bob.calls.state.value == CallState.CONNECTED
        }
    }

    @Test
    fun answeredCallConnectsExchangesIceAndLogsBothSides() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            net.callAnswered(alice, bob)
            // кандидат пришёл, пока bob ещё звонил — применён после offer, не потерян
            net.eventually("bob got alice's candidate") { bob.rtc.last.remoteCandidates.contains("candidate-of-offer-1") }
            net.eventually("bob resolved caller") { bob.calls.peer.value?.login == "alice" }

            net.clock += 65_000
            alice.calls.hangUp()
            net.eventually("both idle") { alice.calls.state.value == CallState.IDLE && bob.calls.state.value == CallState.IDLE }
            assertTrue(alice.rtc.last.closed && bob.rtc.last.closed)

            val aliceLog = alice.chats.getMessages("bob").single { it.isCallLog }
            assertEquals("outgoing", aliceLog.callDirection)
            assertEquals("answered", aliceLog.callOutcome)
            assertEquals(65L, aliceLog.callDurationSeconds)
            val bobLog = bob.chats.getMessages("alice").single { it.isCallLog }
            assertEquals("incoming", bobLog.callDirection)
            assertEquals("answered", bobLog.callOutcome)
        }
    }

    @Test
    fun acceptSurvivesCancelledCaller() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            alice.calls.startCall(bob.callPeer())
            net.eventually("bob rings") { bob.calls.state.value == CallState.INCOMING_RINGING }
            // экран входящего: "ответить" и сразу уход на экран разговора — его корутина отменяется
            // как на экране: "ответить" вызвано (UNDISPATCHED — успело начаться), затем экран ушёл
            val screen = net.scope.launch(start = CoroutineStart.UNDISPATCHED) { bob.calls.acceptCall() }
            screen.cancel()
            net.eventually("both connected") {
                alice.calls.state.value == CallState.CONNECTED && bob.calls.state.value == CallState.CONNECTED
            }
        }
    }

    @Test
    fun callerFromKnownChatIsNamedImmediately() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            alice.sendText(bob, "привет")
            net.eventually("bob got alice's message") { bob.chats.getMessages("alice").isNotEmpty() }
            val incoming = net.scope.async(start = CoroutineStart.UNDISPATCHED) { bob.calls.incomingCalls.first() }
            alice.calls.startCall(bob.callPeer())
            // экран входящего строится по этому событию — имя должно быть в нём, а не прийти потом с сервера
            assertEquals("alice", incoming.await().peer.login)
        }
    }

    @Test
    fun declinedCallShowsReasonThenEnds() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            val statuses = net.scope.async(start = CoroutineStart.UNDISPATCHED) {
                alice.calls.status.takeWhile { it != "call.declined" }.toList()
            }
            alice.calls.startCall(bob.callPeer())
            net.eventually("bob rings") { bob.calls.state.value == CallState.INCOMING_RINGING }
            bob.calls.declineCall()
            statuses.await()
            net.eventually("alice idle") { alice.calls.state.value == CallState.IDLE }
            assertEquals("no_answer", alice.chats.getMessages("bob").single { it.isCallLog }.callOutcome)
            assertEquals("missed", bob.chats.getMessages("alice").single { it.isCallLog }.callOutcome)
        }
    }

    @Test
    fun secondCallerGetsBusy() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            val carol = net.device("carol")
            net.callAnswered(alice, bob)
            val reason = net.scope.async(start = CoroutineStart.UNDISPATCHED) { carol.calls.status.first { it == "call.busy" } }
            carol.calls.startCall(bob.callPeer())
            reason.await()
            net.eventually("carol idle") { carol.calls.state.value == CallState.IDLE }
            assertEquals(CallState.CONNECTED, bob.calls.state.value)
            assertEquals(alice.deviceId, bob.calls.peer.value?.deviceId)
        }
    }

    @Test
    fun turningVideoOnRenegotiatesAndTellsPeer() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            net.callAnswered(alice, bob)
            alice.calls.setVideoInput(VideoInput.FRONT_CAMERA)
            net.eventually("bob sees remote video") { bob.calls.remoteVideoEnabled.value }
            assertEquals(false, bob.calls.remoteScreenSharing.value)
            net.eventually("renegotiation answered") { alice.rtc.last.remoteDescriptions.size == 2 }
            assertTrue(bob.rtc.last.remoteDescriptions.contains("offer:offer-1"), "renegotiation offer reached bob")
            assertEquals(CallState.CONNECTED, alice.calls.state.value)
        }
    }

    @Test
    fun screenShareTellsPeerAndSystemStopTurnsVideoOff() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            net.callAnswered(alice, bob)
            alice.calls.setVideoInput(VideoInput.SCREEN)
            net.eventually("bob sees alice's screen") { bob.calls.remoteVideoEnabled.value && bob.calls.remoteScreenSharing.value }
            assertTrue(alice.calls.screenSharing.value && alice.calls.videoEnabled.value)
            // экран → камера: та же дорожка, у bob — снова камера
            alice.calls.setVideoInput(VideoInput.BACK_CAMERA)
            net.eventually("bob sees camera") { bob.calls.remoteVideoEnabled.value && !bob.calls.remoteScreenSharing.value }
            assertEquals(false, alice.calls.usingFrontCamera.value)
            alice.calls.setVideoInput(VideoInput.SCREEN)
            net.eventually("screen again") { bob.calls.remoteScreenSharing.value }
            // «Остановить» в шторке — видео выключено у обоих
            alice.rtc.last.stopScreenShareBySystem()
            net.eventually("video off for bob") { !bob.calls.remoteVideoEnabled.value && !bob.calls.remoteScreenSharing.value }
            assertTrue(!alice.calls.videoEnabled.value && !alice.calls.screenSharing.value)
        }
    }

    @Test
    fun midCallConnectionLossRecoversByIceRestart() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            net.callAnswered(alice, bob)
            // сеть сменилась посреди разговора — трубку не кладём, а поднимаем соединение заново
            alice.rtc.last.fail()
            net.eventually("restart offer answered") { alice.rtc.last.remoteDescriptions.size == 2 }
            assertEquals(1, alice.rtc.last.iceRestarts)
            assertTrue(bob.rtc.last.remoteDescriptions.contains("offer:offer-1"), "restart offer reached bob")
            Thread.sleep(2_000) // дольше таймаута восстановления — звонок жив
            assertEquals(CallState.CONNECTED, alice.calls.state.value)
            assertEquals(CallState.CONNECTED, bob.calls.state.value)
        }
    }

    @Test
    fun midCallConnectionLossNotRecoveredEndsCall() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            net.callAnswered(alice, bob)
            val problems = net.scope.async(start = CoroutineStart.UNDISPATCHED) { alice.calls.problems.first() }
            // собеседник пропал совсем: offer восстановления уходит, ответа нет
            bob.transport.statusFlow.value = ConnectionStatus.RECONNECTING
            alice.rtc.last.fail()
            net.eventually("call ended after recovery timeout") { alice.calls.state.value == CallState.IDLE }
            assertTrue(withTimeout(1_000) { problems.await() }.contains("ICE restart did not recover"))
        }
    }

    @Test
    fun answerWhileCallerBrieflyOfflineReachesHimOnReconnect() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            alice.calls.startCall(bob.callPeer())
            net.eventually("bob rings") { bob.calls.state.value == CallState.INCOMING_RINGING }
            // у звонящего на секунды оборвалась связь — а собеседник как раз отвечает
            alice.transport.statusFlow.value = ConnectionStatus.RECONNECTING
            bob.calls.acceptCall()
            net.eventually("bob answered") { bob.calls.state.value == CallState.CONNECTED }
            Thread.sleep(300)
            assertEquals(CallState.CONNECTED, bob.calls.state.value, "сервер сохранил ответ — трубку не кладём")
            alice.transport.statusFlow.value = ConnectionStatus.CONNECTED
            net.relay.flush(alice.deviceId)
            net.eventually("alice got the answer") { alice.calls.state.value == CallState.CONNECTED }
            assertTrue(alice.rtc.last.remoteDescriptions.any { it.startsWith("answer:") })
        }
    }

    @Test
    fun networkSwitchMidCallRestartsIceRightAway() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            // до соединения смена сети ни на что не влияет
            alice.calls.onNetworkSwitched()
            net.callAnswered(alice, bob)
            assertEquals(0, alice.rtc.last.iceRestarts)
            // Wi-Fi ↔ мобильная посреди разговора — восстановление сразу, не дожидаясь отказа WebRTC
            alice.calls.onNetworkSwitched()
            net.eventually("restart offer answered") { alice.rtc.last.remoteDescriptions.size == 2 }
            assertEquals(1, alice.rtc.last.iceRestarts)
            assertEquals(CallState.CONNECTED, alice.calls.state.value)
            assertEquals(CallState.CONNECTED, bob.calls.state.value)
        }
    }

    @Test
    fun answeredButCallerNeverReturnsEndsByTimeout() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            alice.calls.startCall(bob.callPeer())
            net.eventually("bob rings") { bob.calls.state.value == CallState.INCOMING_RINGING }
            val problems = net.scope.async(start = CoroutineStart.UNDISPATCHED) { bob.calls.problems.first() }
            alice.transport.statusFlow.value = ConnectionStatus.RECONNECTING
            bob.rtc.autoConnect = false // звонящий так и не вернулся — его кандидатов нет
            bob.calls.acceptCall()
            net.eventually("bob gave up waiting for the connection") { bob.calls.state.value == CallState.IDLE }
            assertTrue(withTimeout(1_000) { problems.await() }.contains("call ended before media connected"))
        }
    }

    @Test
    fun serverSideDeclineWithoutSenderEndsOutgoingCall() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            alice.calls.startCall(bob.callPeer())
            net.eventually("bob rings") { bob.calls.state.value == CallState.INCOMING_RINGING }
            // как /calls/decline на сервере: незашифрованный "{}" без отправителя
            alice.transport.callSignalsFlow.emit(JsonObject(mapOf("type" to JsonPrimitive("call_reject"))))
            net.eventually("alice idle") { alice.calls.state.value == CallState.IDLE }
        }
    }

    @Test
    fun unavailablePeerGetsMissedCallMessage() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            bob.transport.statusFlow.value = ConnectionStatus.RECONNECTING
            alice.calls.startCall(bob.callPeer())
            net.eventually("ringing") { alice.calls.state.value == CallState.OUTGOING_RINGING }
            alice.transport.callSignalsFlow.emit(JsonObject(mapOf("type" to JsonPrimitive("call_unavailable"))))
            net.eventually("alice idle") { alice.calls.state.value == CallState.IDLE }
            bob.transport.statusFlow.value = ConnectionStatus.CONNECTED
            net.relay.flush(bob.deviceId)
            net.eventually("bob sees missed call") {
                bob.chats.getMessages("alice").any { it.isCallLog && it.callOutcome == "missed" }
            }
        }
    }

    @Test
    fun offerNotSentEndsCallWithoutHistory() = runBlocking {
        TestNetwork().use { net ->
            val alice = net.device("alice")
            val bob = net.device("bob")
            alice.transport.statusFlow.value = ConnectionStatus.RECONNECTING
            val problem = async(start = CoroutineStart.UNDISPATCHED) { alice.calls.problems.first() }
            val call = async { alice.calls.startCall(bob.callPeer()) }
            net.eventually("no connection shown") { alice.calls.status.value == "call.noConnection" }
            call.await()
            assertEquals(CallState.IDLE, alice.calls.state.value)
            assertTrue(alice.chats.getMessages("bob").none { it.isCallLog })
            // сбой звонка — повод для отчёта в feedback
            assertTrue("offer not sent" in withTimeout(5_000) { problem.await() })
        }
    }
}
