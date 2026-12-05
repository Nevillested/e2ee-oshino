package api

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"log"
	"net/http"
	"server/internal/db"
	"server/internal/push"
	"strings"
	"time"

	"github.com/coder/websocket"
	"github.com/jackc/pgx/v5/pgconn"
	"github.com/jackc/pgx/v5/pgtype"
)

type WSMsgFrom struct {
	ToDeviceId string `json:"ToDeviceId"`
	Ciphertext string `json:"Ciphertext"`
	Type       string `json:"Type"`
	DeliveryId string `json:"DeliveryId"`
	// Silent — служебное control-сообщение (реакция/пин/правка/удаление),
	// не самостоятельное сообщение от пользователя. Сервер не заглядывает
	// в Ciphertext и поэтому физически не может сам отличить его от
	// обычного текста — клиент помечает это открытым текстом, чтобы
	// офлайн-получателю не слался будящий push (реакция подождёт, пока он
	// сам откроет чат — будить его ради неё незачем). Само сообщение
	// всё равно встаёт в очередь и будет доставлено как обычно.
	Silent bool `json:"Silent"`
	// Foreground — только для Type == "presence_foreground" (см.
	// ConnectionRegistry.SetForeground): клиент явно сообщает переход
	// AppLifecycleState.resumed (true) / paused и т.п. (false). Остальным
	// типам сообщений это поле не нужно, но переиспользуем один и тот же
	// уже парсящийся на каждое сообщение struct — та же экономия, что и у
	// ToDeviceId в presence_subscribe/unsubscribe чуть ниже.
	Foreground bool `json:"Foreground"`
}

type WSMsgRelay struct {
	ToDeviceId string `json:"ToDeviceId"`
	Ciphertext string `json:"Ciphertext"`
	Type       string `json:"Type"`
	DeliveryId string `json:"DeliveryId"`
}

type WSMsgTo struct {
	Type string `json:"Type"`
	// Ciphertext — только у call_unavailable с buffered (см. respondCallUnavailable):
	// клиенты читают поля сигнала звонка из него
	Ciphertext string `json:"Ciphertext,omitempty"`
}

// WSMsgPresence — статус устройства (онлайн/офлайн + когда было видно в
// последний раз), уходит ТОЛЬКО тем, кто явно подписался через
// "presence_subscribe" (см. ConnectionRegistry.presenceSubs) — сервер не
// знает список контактов пользователя и не может разослать это всем.
type WSMsgPresence struct {
	Type         string `json:"Type"`
	FromDeviceId string `json:"FromDeviceId"`
	Online       bool   `json:"Online"`
	LastSeenMs   int64  `json:"LastSeenMs"`
}

// WSMsgTypingRelay — "печатает" от одного устройства к другому, чистый
// relay без очереди/подтверждения: неважно, если получатель не онлайн —
// печать уже наверняка закончилась к тому времени, как он подключится.
type WSMsgTypingRelay struct {
	Type         string `json:"Type"`
	FromDeviceId string `json:"FromDeviceId"`
}

// CallSignalPayload — минимальный разбор содержимого поля Ciphertext у
// call_*-кадров (для звонков оно не зашифровано, см. sendCallSignal на
// клиенте) — нужен только чтобы вытащить call_id и звонящего для очереди
// отложенных звонков, само содержимое (SDP и т.д.) сервер не трогает и
// пересылает как есть.
type CallSignalPayload struct {
	SenderDeviceID string `json:"sender_device_id"`
	CallID         string `json:"call_id"`
}

// Сколько ждать, прежде чем считать недозвонившийся вызов неотвеченным —
// как обычный телефонный дозвон: пуш должен успеть разбудить получателя,
// а сам получатель — успеть увидеть входящий вызов и среагировать.
const callRingTTL = 2 * time.Minute

func generateDeliveryID() string {
	buf := make([]byte, 16)
	rand.Read(buf)
	return hex.EncodeToString(buf)
}

// ackSender — подтверждает ОТПРАВИТЕЛЮ, что сервер принял на себя
// ответственность за его исходящее сообщение (доставил живьём или
// поставил в надёжную очередь) — симметрично уже существующему
// ack от клиента за СЕРВЕРНЫЕ отправки (см. "ack" в readLoop ниже).
// DeliveryId — клиентский, из самого входящего фрейма; если клиент его
// не прислал (старая версия / control-фрейм, который в очередь не идёт),
// просто ничего не делаем — это не ошибка, а отсутствие интереса к ack.
func ackSender(ctx context.Context, conn *websocket.Conn, deliveryID string) {
	if deliveryID == "" {
		return
	}
	// WSMsgTo не несёт DeliveryId — собираем вручную тем же способом,
	// что и остальные relay-структуры этого файла.
	var withID = struct {
		Type       string `json:"Type"`
		DeliveryId string `json:"DeliveryId"`
	}{Type: "ack", DeliveryId: deliveryID}
	msgBytes, err := json.Marshal(withID)
	if err != nil {
		return
	}
	if writeErr := conn.Write(ctx, websocket.MessageText, msgBytes); writeErr != nil {
		log.Printf("ackSender: не удалось подтвердить отправителю: %v", writeErr)
	}
}

// Причины отказа в rejectSender.
const (
	rejectUnknownDevice = "unknown_device"
	rejectBlocked       = "blocked"
)

// rejectSender — сообщение не принято и НИКОГДА не будет принято (устройства
// получателя больше нет — переустановка; или блокировка): отправитель уберёт
// его из своей очереди и покажет «не отправлено». Раньше сервер в этих случаях
// молча не подтверждал — клиент повторял такие конверты на каждом
// переподключении бесконечно. Клиенты до +70 этот кадр игнорируют.
func rejectSender(ctx context.Context, conn *websocket.Conn, deliveryID, reason string) {
	if deliveryID == "" {
		return
	}
	msgBytes, err := json.Marshal(struct {
		Type       string `json:"Type"`
		DeliveryId string `json:"DeliveryId"`
		Reason     string `json:"Reason"`
	}{Type: "rejected", DeliveryId: deliveryID, Reason: reason})
	if err != nil {
		return
	}
	if writeErr := conn.Write(ctx, websocket.MessageText, msgBytes); writeErr != nil {
		log.Printf("rejectSender: не удалось ответить отправителю: %v", writeErr)
	}
}

// isForeignKeyViolation — ссылка на несуществующую строку (устройство получателя удалено).
func isForeignKeyViolation(err error) bool {
	var pgErr *pgconn.PgError
	return errors.As(err, &pgErr) && pgErr.Code == "23503"
}

func respondCallUnavailable(ctx context.Context, ws_object *websocket.Conn) error {
	return writeCallUnavailable(ctx, ws_object, false)
}

// respondCallBuffered — собеседник сейчас не в сети, но звонок уже идёт: кадр
// сохранён в CallSignalBuffer и уйдёт ему при переподключении. Тот же
// call_unavailable (старые клиенты кладут трубку, как и раньше), но с
// {"buffered":true} — новые клиенты трубку не кладут и ждут своим таймаутом.
func respondCallBuffered(ctx context.Context, ws_object *websocket.Conn) error {
	return writeCallUnavailable(ctx, ws_object, true)
}

func writeCallUnavailable(ctx context.Context, ws_object *websocket.Conn, buffered bool) error {
	var NewWSMsgTo WSMsgTo
	NewWSMsgTo.Type = "call_unavailable"
	if buffered {
		NewWSMsgTo.Ciphertext = `{"buffered":true}`
	}
	respBytes, marshalErr := json.Marshal(NewWSMsgTo)
	if marshalErr != nil {
		log.Printf("ошибка кодирования ответа: %v", marshalErr)
		return marshalErr
	}
	return ws_object.Write(ctx, websocket.MessageText, respBytes)
}

// isPushMuted — замьючен ли этот отправитель у получателя (см. таблицу
// chat_mutes / NewMuteChatHandler). Проверяется только для обычных
// сообщений — звонки будят получателя всегда, их этот мьют не касается.
func isPushMuted(ctx context.Context, queries *db.Queries, toDeviceUUID pgtype.UUID, senderDeviceId string) bool {
	recipientInfo, err := queries.GetLoginByDeviceID(ctx, toDeviceUUID)
	if err != nil {
		return false
	}

	var senderDeviceUUID pgtype.UUID
	if err := senderDeviceUUID.Scan(senderDeviceId); err != nil {
		return false
	}
	senderInfo, err := queries.GetLoginByDeviceID(ctx, senderDeviceUUID)
	if err != nil {
		return false
	}

	muted, err := queries.IsChatMuted(ctx, db.IsChatMutedParams{
		AccountID:     recipientInfo.AccountID,
		PeerAccountID: senderInfo.AccountID,
	})
	if err != nil {
		return false
	}
	return muted
}

// isBlockedEitherWay — заблокировал ли кто-то из этой пары другого, в
// любую сторону (см. таблицу contact_blocks / NewBlockContactHandler).
// В отличие от мьюта, блокировка запрещает доставку целиком — и обычных
// сообщений, и звонков (см. вызовы ниже) — а не просто глушит push:
// клиент по своему обычному UI и так не даёт набрать сообщение
// заблокированному/блокирующему собеседнику, эта проверка — подстраховка
// на случай изменённого клиента.
func isBlockedEitherWay(ctx context.Context, queries *db.Queries, toDeviceUUID pgtype.UUID, senderDeviceId string) bool {
	recipientInfo, err := queries.GetLoginByDeviceID(ctx, toDeviceUUID)
	if err != nil {
		return false
	}

	var senderDeviceUUID pgtype.UUID
	if err := senderDeviceUUID.Scan(senderDeviceId); err != nil {
		return false
	}
	senderInfo, err := queries.GetLoginByDeviceID(ctx, senderDeviceUUID)
	if err != nil {
		return false
	}

	blocked, err := queries.IsBlockedEitherWay(ctx, db.IsBlockedEitherWayParams{
		AccountID:     recipientInfo.AccountID,
		PeerAccountID: senderInfo.AccountID,
	})
	if err != nil {
		return false
	}
	return blocked
}

// PresenceLeftScreenHook — для ConnectionRegistry.SetLeftScreenHook: пропало
// соединение устройства, приложение которого было на экране.
func PresenceLeftScreenHook(queries *db.Queries, registry *ConnectionRegistry) func(deviceID string) {
	return func(deviceID string) { markLeftScreen(context.Background(), queries, registry, deviceID) }
}

// markLeftScreen — человек перестал видеть приложение (ушёл с экрана,
// заблокировал телефон, пропала связь при открытом приложении): с этого
// момента идёт "был(а) в сети". Фоновые подключения (пуш, доставка) время
// не трогают — оно про то, когда человек последний раз смотрел на экран.
func markLeftScreen(ctx context.Context, queries *db.Queries, registry *ConnectionRegistry, deviceID string) {
	var deviceUUID pgtype.UUID
	if err := deviceUUID.Scan(deviceID); err == nil {
		if err := queries.UpdateDeviceLastSeen(ctx, deviceUUID); err != nil {
			log.Printf("ошибка обновления last_seen: %v", err)
		}
	}
	notifyPresenceSubscribers(ctx, registry, deviceID, false, time.Now().UnixMilli())
}

// Сигналы звонка, за которыми стоит сам человек: ответил, положил трубку,
// отклонил. На iPhone на звонок отвечают с экрана блокировки через CallKit —
// приложение на экран не выходит, и без этого "был(а) в сети" оставалось
// старым, хотя человек только что говорил (жалоба 2026-12-04).
var humanCallSignals = map[string]bool{"call_answer": true, "call_end": true, "call_reject": true}

// markCallActivity — человек сам что-то сделал со звонком: "был(а) в сети"
// становится "сейчас". Если приложение и так на экране (онлайн) — время
// обновится, когда он с экрана уйдёт.
func markCallActivity(ctx context.Context, queries *db.Queries, registry *ConnectionRegistry, deviceID string) {
	if !registry.IsOnline(deviceID) {
		markLeftScreen(ctx, queries, registry, deviceID)
	}
}

// notifyPresenceSubscribers — рассылает живое обновление статуса
// deviceID всем, кто сейчас на него подписан (и сам при этом в сети —
// если подписчик не в сети, ему просто нечего писать, он всё равно не
// сможет прочитать live-обновление сейчас, а при следующем открытии чата
// заново подпишется и получит актуальный статус первым же ответом).
func notifyPresenceSubscribers(ctx context.Context, registry *ConnectionRegistry, deviceID string, online bool, lastSeenMs int64) {
	msg := WSMsgPresence{
		Type:         "presence",
		FromDeviceId: deviceID,
		Online:       online,
		LastSeenMs:   lastSeenMs,
	}
	msgBytes, err := json.Marshal(msg)
	if err != nil {
		return
	}
	subscribers := registry.PresenceSubscribers(deviceID)
	// Диагностика жалобы "собеседник показан онлайн, хотя телефон не
	// трогали" — фиксируем КАЖДУЮ рассылку статуса: кому именно (deviceID),
	// online/offline, скольким подписчикам ушло. Сопоставляя эти строки по
	// времени с клиентским debug_log ("WS status -> connected" на самом
	// устройстве и полученным presence-событием на устройстве подписчика),
	// можно будет отличить настоящее подключение от ложного/дублирующего.
	log.Printf(
		"presence: device=%s online=%v lastSeenMs=%d -> %d подписчик(ов) %v",
		deviceID, online, lastSeenMs, len(subscribers), subscribers,
	)
	for _, subscriberID := range subscribers {
		if conn, ok := registry.Get(subscriberID); ok {
			if writeErr := conn.Write(ctx, websocket.MessageText, msgBytes); writeErr != nil {
				log.Printf("ошибка рассылки статуса подписчику: %v", writeErr)
			}
		}
	}
}

// wakeWithPush — будит получателя push-ом, когда сообщение осталось в
// durable-очереди (см. SavePendingMessage/tryLiveDeliverOnce) и не было
// подтверждено живой доставкой прямо сейчас. Сам push не содержит текста
// сообщения, только сигнал "подключись к серверу" — сообщение уже лежит в
// pending_messages и придёт по обычному зашифрованному каналу.
func wakeWithPush(ctx context.Context, queries *db.Queries, toDeviceUUID pgtype.UUID, senderDeviceId string, silent bool) {
	if silent {
		return
	}

	// Получатель замьютил именно этого отправителя — сообщение всё равно
	// уже лежит в очереди и придёт как обычно, когда он сам откроет
	// приложение, будить его пушем ради этого чата не нужно.
	if isPushMuted(ctx, queries, toDeviceUUID, senderDeviceId) {
		return
	}
	if !messagePushes.allow(uuidString(toDeviceUUID)) {
		return
	}

	sendPush(ctx, queries, toDeviceUUID, push.TypeMessage, nil)
}

// recipientAlive — получатель числится на связи и его приложение отвечает
// на ping: сообщение он заберёт сам (дожим startPendingMessageSweeper), пуш
// был бы пустым — уведомления по нему не будет. Не ответил — соединение
// зомби (Android заморозил приложение): убираем его, нужен пуш.
// Короче wsPingTimeout: живой телефон отвечает за доли секунды, а зомби-соединению
// пуш нужен быстро — оно уже прождало 5с ack.
const recipientPingTimeout = 3 * time.Second

func recipientAlive(ctx context.Context, registry *ConnectionRegistry, deviceID string) bool {
	conn, online := registry.Get(deviceID)
	if !online {
		return false
	}
	pingCtx, cancel := context.WithTimeout(ctx, recipientPingTimeout)
	defer cancel()
	if err := conn.Ping(pingCtx); err != nil {
		registry.DropZombie(deviceID, conn)
		return false
	}
	return true
}

// tryLiveDeliverOnce — одна попытка доставить УЖЕ ГАРАНТИРОВАННО
// сохранённое (см. SavePendingMessage в readLoop выше) сообщение живьём
// получателю, если он прямо сейчас числится online. Возвращает true ТОЛЬКО
// при настоящем подтверждении (ack) от получателя.
//
// Важно: таймаут ожидания ack — это НЕ признак мёртвого соединения и
// никогда не удаляет получателя из реестра "онлайн" (см. разбор
// пользовательского теста — раньше именно эта путаница выбивала получателя
// из реестра на весь остаток сессии из-за одного медленного ack, и сервер
// переставал вообще пытаться живую доставку остальным сообщениям того же
// всплеска). Единственная настоящая причина считать соединение мёртвым
// здесь — ошибка самой записи в сокет.
func tryLiveDeliverOnce(ctx context.Context, registry *ConnectionRegistry, acks *AckRegistry, toDeviceId string, wireMsgType websocket.MessageType, relay WSMsgRelay) bool {
	conn, online := registry.Get(toDeviceId)
	if !online {
		return false
	}

	relayBytes, err := json.Marshal(relay)
	if err != nil {
		return false
	}

	ackChan := acks.Wait(relay.DeliveryId)
	if writeErr := conn.Write(ctx, wireMsgType, relayBytes); writeErr != nil {
		log.Printf("получатель считался онлайн, но запись не удалась (зомби-соединение): %v", writeErr)
		acks.Cancel(relay.DeliveryId)
		registry.DropZombie(toDeviceId, conn)
		return false
	}

	select {
	case <-ackChan:
		return true
	case <-time.After(5 * time.Second):
		acks.Cancel(relay.DeliveryId)
		return false
	}
}

// flushPendingMessages — доставляет ВСЕ отложенные сообщения устройству
// deviceID по уже открытому соединению conn. Вызывается в двух местах:
// сразу при подключении (см. NewWebSocketHandler) и периодически фоновым
// дожимом для устройств, которые уже online (см. startPendingMessageSweeper)
// — тот же приём, что и у остальных мессенджеров: очередь разгребается не
// только в момент подключения, а при любой возможности, пока получатель
// online, а не ждёт обязательно нового коннекта.
//
// Каждое сообщение уходит с собственным DeliveryId и удаляется из очереди
// ТОЛЬКО после ack от клиента — сбой между "сервер записал в сокет" и
// "клиент успел расшифровать и сохранить" (обрыв сети сразу после
// реконнекта, ОС прибила процесс на середине и т.п.) не должен означать
// безвозвратную потерю сообщения. Неподтверждённые просто остаются в
// очереди до следующей попытки (следующее подключение или следующий тик
// дожима) — безопасно: клиент и так умеет игнорировать повторно пришедшее
// сообщение по message_id.
func flushPendingMessages(ctx context.Context, queries *db.Queries, acks *AckRegistry, conn *websocket.Conn, deviceUUID pgtype.UUID) {
	pendingMessages, err := queries.GetPendingMessages(ctx, deviceUUID)
	if err != nil {
		log.Printf("flushPendingMessages: ошибка получения сообщений из бд: %v", err)
		return
	}

	for _, msg := range pendingMessages {
		var parsed WSMsgFrom
		if err := json.Unmarshal([]byte(msg.Ciphertext), &parsed); err != nil {
			log.Printf("flushPendingMessages: ошибка разбора отложенного сообщения: %v", err)
			continue
		}

		msgID := msg.ID

		// Служебный control-сигнал (profile_updated/avatar и т.п., см.
		// notifyContactsProfileField/account_profile.go) — это НЕ relay
		// E2EE-конверта от другого устройства (у него нет осмысленного
		// ToDeviceId), а уже готовый JSON со своими произвольными полями
		// (AccountId/Field и т.п.). Шлём как есть, без ack-трекинга — это
		// лёгкий сигнал "перепроверь кэш", а не пользовательские данные,
		// потерять один при обрыве сети не критично.
		if parsed.ToDeviceId == "" {
			writeErr := conn.Write(ctx, websocket.MessageText, []byte(msg.Ciphertext))
			if writeErr != nil {
				log.Printf("flushPendingMessages: ошибка отправки отложенного control-сигнала: %v", writeErr)
				continue
			}
			if err := queries.DeletePendingMessage(ctx, msgID); err != nil {
				log.Printf("flushPendingMessages: ошибка удаления доставленного control-сигнала: %v", err)
			}
			continue
		}

		deliveryID := generateDeliveryID()
		relay := WSMsgRelay{
			ToDeviceId: parsed.ToDeviceId,
			Ciphertext: parsed.Ciphertext,
			Type:       parsed.Type,
			DeliveryId: deliveryID,
		}
		relayBytes, _ := json.Marshal(relay)

		ackChan := acks.Wait(deliveryID)
		writeErr := conn.Write(ctx, websocket.MessageText, relayBytes)
		if writeErr != nil {
			log.Printf("flushPendingMessages: ошибка отправки отложенного сообщения: %v", writeErr)
			acks.Cancel(deliveryID)
			continue
		}

		// Само чтение ack идёт из readLoop того соединения (он либо уже
		// запущен — периодический дожим, либо стартует сразу после этого
		// цикла — подключение с нуля) — ждать здесь синхронно нельзя,
		// иначе можно заблокировать вход в readLoop. Поэтому ждём в фоне.
		go func(msgID pgtype.UUID) {
			select {
			case <-ackChan:
				if err := queries.DeletePendingMessage(context.Background(), msgID); err != nil {
					log.Printf("flushPendingMessages: ошибка удаления доставленного отложенного сообщения: %v", err)
				}
			case <-time.After(5 * time.Second):
				acks.Cancel(deliveryID)
			}
		}(msgID)
	}
}

// Ping-интервал сервера — независимая от клиента проверка "жив ли сокет
// по-настоящему", а не только по факту записи в него (см.
// tryLiveDeliverOnce — там таймаут ack больше НЕ считается признаком
// мёртвого соединения). У клиента уже есть свой ping (OkHttp
// pingInterval в WebSocketClient.kt), но полагаться только на клиентскую сторону
// нельзя: именно сервер должен сам обнаруживать зомби-соединения
// получателей, которым он пытается писать, а не только своих отправителей.
const wsPingInterval = 30 * time.Second
const wsPingTimeout = 10 * time.Second

// startHeartbeat — фоновый ping/pong для ОДНОГО соединения, пока оно живо
// (ctx — r.Context() вызывающего обработчика, отменяется, когда тот
// возвращается). coder/websocket сам закрывает соединение при неудачном
// Ping (см. его doc-комментарий) — это в точности то же самое, что и любой
// другой обрыв: заблокированный в readLoop Read() вернёт ошибку, и весь
// обычный путь очистки реестра (см. defer в NewWebSocketHandler) отработает
// как всегда, отдельно закрывать/чистить реестр отсюда не нужно.
func startHeartbeat(ctx context.Context, ws_object *websocket.Conn, deviceID string) {
	go func() {
		ticker := time.NewTicker(wsPingInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				pingCtx, cancel := context.WithTimeout(ctx, wsPingTimeout)
				err := ws_object.Ping(pingCtx)
				cancel()
				if err != nil {
					log.Printf("heartbeat: устройство %s не ответило на ping вовремя, соединение закрыто как зомби: %v", deviceID, err)
					// закрыть по-настоящему: readLoop получит ошибку, устройство
					// уйдёт из реестра, клиент переподключится
					ws_object.CloseNow()
					return
				}
			}
		}
	}()
}

// Как часто фоновый дожим проверяет "застрявшие" отложенные сообщения у
// уже online устройств — раз в 20 секунд, компромисс между "не заставлять
// сообщение ждать нового подключения слишком долго" и "не гонять лишние
// запросы в базу по всем подключённым слишком часто".
const pendingSweepInterval = 20 * time.Second

// startPendingMessageSweeper — запускается ОДИН раз на весь процесс (см.
// вызов в NewWebSocketHandler — сам NewWebSocketHandler тоже вызывается
// один раз при старте, см. main.go). Реализует ту же идею, что и в
// проверенных мессенджерах: доставка отложенных сообщений не привязана
// жёстко к моменту подключения — сервер сам, без участия клиента,
// периодически пытается дожать всё, что скопилось для уже online
// устройств (например, сообщение, чей единственный ack не успел прийти за
// 5с при первой попытке — см. tryLiveDeliverOnce).
func startPendingMessageSweeper(registry *ConnectionRegistry, queries *db.Queries, acks *AckRegistry) {
	go func() {
		ticker := time.NewTicker(pendingSweepInterval)
		defer ticker.Stop()
		for range ticker.C {
			for _, deviceID := range registry.Snapshot() {
				conn, online := registry.Get(deviceID)
				if !online {
					continue
				}
				var deviceUUID pgtype.UUID
				if err := deviceUUID.Scan(deviceID); err != nil {
					continue
				}
				func() {
					ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
					defer cancel()
					flushPendingMessages(ctx, queries, acks, conn, deviceUUID)
				}()
			}
		}
	}()
}

func NewWebSocketHandler(queries *db.Queries, registry *ConnectionRegistry, acks *AckRegistry, pendingCalls *PendingCallRegistry, callSignals *CallSignalBuffer) func(http.ResponseWriter, *http.Request) {
	startPendingMessageSweeper(registry, queries, acks)

	return func(w http.ResponseWriter, r *http.Request) {

		var _, ErrTokCheck = CheckToken(w, r, queries)
		if ErrTokCheck != nil {
			log.Printf("ошибка проверки токена: %v", ErrTokCheck)
			return
		}

		var ws_object, ws_error = websocket.Accept(w, r, &websocket.AcceptOptions{InsecureSkipVerify: true})
		if ws_error != nil {
			log.Printf("ошибка создания вебсокета: %v", ws_error)
			return
		}
		defer ws_object.CloseNow()

		var DeviceID string = r.URL.Query().Get("device_id")

		// Диагностика ложного "онлайн" (см. notifyPresenceSubscribers) —
		// момент открытия САМОГО соединения, до какой-либо рассылки статуса:
		// RemoteAddr тут почти всегда адрес обратного прокси (см. деплой),
		// но X-Forwarded-For у большинства реальных клиентов есть.
		log.Printf(
			"ws connect: device=%s remoteAddr=%s xForwardedFor=%s",
			DeviceID, r.RemoteAddr, r.Header.Get("X-Forwarded-For"),
		)

		// "В сети" подписчикам — не здесь: подключение ещё не значит, что
		// человек смотрит на экран (мог разбудить пуш); клиент сразу следом
		// пришлёт presence_foreground, если приложение действительно открыто.
		registry.Add(DeviceID, ws_object)
		// Собственная (не зависящая от клиентского pingInterval) проверка
		// живости — см. startHeartbeat. Останавливается сама, когда этот
		// обработчик вернётся (r.Context() отменяется вместе с ним).
		startHeartbeat(r.Context(), ws_object, DeviceID)
		connectedAt := time.Now()
		defer func() {
			// RemoveIfCurrent возвращает false, если это соединение уже не
			// актуально (устройство успело переподключиться по-новой) —
			// тогда слать "офлайн" нельзя, оно по факту всё ещё онлайн.
			if !registry.RemoveIfCurrent(DeviceID, ws_object) {
				log.Printf(
					"ws disconnect: device=%s connection ЗАМЕНЕНА новой раньше, чем закрылась (heldFor=%s) — офлайн НЕ рассылаем",
					DeviceID, time.Since(connectedAt),
				)
				return
			}
			log.Printf(
				"ws disconnect: device=%s heldFor=%s",
				DeviceID, time.Since(connectedAt),
			)
			// "был(а) в сети" и "не в сети" — уже в RemoveIfCurrent (только если
			// приложение было на экране: фоновое соединение тут ни при чём)
			registry.UnsubscribeAllFor(DeviceID)
		}()

		var ToDeviceIDUUID pgtype.UUID
		ScanUuidErr := ToDeviceIDUUID.Scan(DeviceID)
		if ScanUuidErr != nil {
			log.Printf("ошибка конвертации Device ID: %v", ScanUuidErr)
			return
		}

		// Отложенные звонки доставляем первым делом, до обычных сообщений —
		// это дозвон в реальном времени, задержка тут особенно чувствуется.
		//
		// Первый кадр в очереди — всегда call_offer (см. pendingCallEntry) —
		// именно его реальную доставку подтверждаем ack'ом, как и живой
		// call_offer ниже: раньше Take() безусловно забирал и стирал запись
		// (вместе с её TTL-таймером) ДО того, как запись в сокет вообще была
		// подтверждена — при зомби-соединении звонок тихо пропадал, а
		// звонящий даже не получал "недоступен" по TTL, потому что таймер к
		// этому моменту был уже остановлен. Теперь запись остаётся в очереди
		// (и таймер тикает) до подтверждения; не дождались — она просто
		// ждёт следующего подключения или, в крайнем случае, честно
		// истекает по своему обычному TTL.
		if callID, frames, ok := pendingCalls.Peek(DeviceID); ok && len(frames) > 0 {
			var offer WSMsgFrom
			if err := json.Unmarshal(frames[0], &offer); err != nil {
				log.Printf("ошибка разбора отложенного call_offer: %v", err)
			} else {
				deliveryID := generateDeliveryID()
				relay := WSMsgRelay{
					ToDeviceId: offer.ToDeviceId,
					Ciphertext: offer.Ciphertext,
					Type:       offer.Type,
					DeliveryId: deliveryID,
				}
				relayBytes, _ := json.Marshal(relay)

				ackChan := acks.Wait(deliveryID)
				writeErr := ws_object.Write(r.Context(), websocket.MessageText, relayBytes)
				if writeErr != nil {
					log.Printf("ошибка доставки отложенного call_offer: %v", writeErr)
					acks.Cancel(deliveryID)
				} else {
					// Как и с обычными отложенными сообщениями — ждать здесь
					// синхронно нельзя, readLoop (который единственный читает
					// ack с этого соединения) ещё не запущен.
					go func() {
						select {
						case <-ackChan:
							// Подтверждено — теперь можно забрать запись
							// целиком и следом отправить уже без ожидания
							// накопившиеся буферные кадры (ICE и т.п.):
							// поодиночке они не критичны, а звонок к этому
							// моменту уже точно доставлен.
							remaining := pendingCalls.TakeIfSame(DeviceID, callID)
							if len(remaining) <= 1 {
								return
							}
							for _, frame := range remaining[1:] {
								if err := ws_object.Write(context.Background(), websocket.MessageText, frame); err != nil {
									log.Printf("ошибка доставки буферного кадра звонка: %v", err)
									break
								}
							}
						case <-time.After(5 * time.Second):
							acks.Cancel(deliveryID)
							log.Printf("получатель не подтвердил отложенный call_offer за 5с, оставляем в очереди")
						}
					}()
				}
			}
		}

		// Сигналы уже идущего звонка, пришедшие, пока это устройство на секунды
		// выпало из сети (ответ собеседника, ICE, завершение) — см. CallSignalBuffer.
		if frames := callSignals.Take(DeviceID); len(frames) > 0 {
			log.Printf("call signals: %d буферных кадр(ов) звонка -> %s после переподключения", len(frames), DeviceID)
			for _, frame := range frames {
				if err := ws_object.Write(r.Context(), websocket.MessageText, frame); err != nil {
					log.Printf("ошибка доставки буферного кадра звонка: %v", err)
					break
				}
			}
		}

		// Разгребаем всё, что накопилось в durable-очереди, пока устройство
		// было офлайн — та же функция потом периодически вызывается и для
		// уже online устройств (см. startPendingMessageSweeper).
		flushPendingMessages(r.Context(), queries, acks, ws_object, ToDeviceIDUUID)

	readLoop:
		for {
			var message_type, message, read_error = ws_object.Read(r.Context())
			if read_error != nil {
				log.Printf("ошибка чтения сообщения из вебсокета: %v", read_error)
				break
			}

			var NewWSMsgFrom WSMsgFrom
			var DecodeError = json.Unmarshal(message, &NewWSMsgFrom)
			if DecodeError != nil {
				log.Printf("ошибка декодирования сообщения: %v", DecodeError)
				continue
			}

			var MessageType string = NewWSMsgFrom.Type

			if MessageType == "ack" {
				acks.Fulfill(NewWSMsgFrom.DeliveryId)
				continue
			}

			if MessageType == "presence_subscribe" {
				// Отвечаем СРАЗУ текущим статусом (а не ждём следующего
				// изменения) — иначе открывший чат экран мгновение
				// показывал бы "нет данных" вместо реального статуса.
				// Заблокирован в любую сторону — статус не раскрываем и не
				// подписываем: ответ "не в сети, время неизвестно".
				var targetUUID pgtype.UUID
				targetOK := targetUUID.Scan(NewWSMsgFrom.ToDeviceId) == nil
				hidden := !targetOK || isBlockedEitherWay(r.Context(), queries, targetUUID, DeviceID)
				online := false
				var lastSeenMs int64
				if !hidden {
					online = registry.SubscribePresence(DeviceID, NewWSMsgFrom.ToDeviceId)
					if !online {
						if lastSeen, err := queries.GetDeviceLastSeen(r.Context(), targetUUID); err == nil && lastSeen.Valid {
							lastSeenMs = lastSeen.Time.UnixMilli()
						}
					}
				}
				msg := WSMsgPresence{
					Type:         "presence",
					FromDeviceId: NewWSMsgFrom.ToDeviceId,
					Online:       online,
					LastSeenMs:   lastSeenMs,
				}
				if msgBytes, err := json.Marshal(msg); err == nil {
					if err := ws_object.Write(r.Context(), message_type, msgBytes); err != nil {
						log.Printf("ошибка ответа на подписку на статус: %v", err)
					}
				}
				continue
			}

			if MessageType == "presence_unsubscribe" {
				registry.UnsubscribePresence(DeviceID, NewWSMsgFrom.ToDeviceId)
				continue
			}

			if MessageType == "presence_foreground" {
				// ТЗ пользователя: "онлайн" — это когда пользователь САМ
				// открыл приложение, а не когда оно просто тихо
				// подключилось и висит в фоне (реальная жалоба —
				// заблокированный, нетронутый часами телефон показывался
				// online). Соединение НЕ трогаем (нужно и дальше доставлять
				// сообщения/звонки в фоне как обычно, см. Get/IsOnline) —
				// меняется только то, что видят presence-подписчики.
				online, changed := registry.SetForeground(DeviceID, NewWSMsgFrom.Foreground)
				log.Printf(
					"presence_foreground: device=%s foreground=%v -> online=%v changed=%v",
					DeviceID, NewWSMsgFrom.Foreground, online, changed,
				)
				if changed {
					if online {
						notifyPresenceSubscribers(r.Context(), registry, DeviceID, true, 0)
					} else {
						markLeftScreen(r.Context(), queries, registry, DeviceID)
					}
				}
				continue
			}

			if MessageType == "typing" {
				// Чистый relay без очереди и подтверждения — офлайн-получателю
				// это уже неактуально к моменту, когда он подключится.
				var typingTo pgtype.UUID
				if typingTo.Scan(NewWSMsgFrom.ToDeviceId) != nil || isBlockedEitherWay(r.Context(), queries, typingTo, DeviceID) {
					continue
				}
				if conn, ok := registry.Get(NewWSMsgFrom.ToDeviceId); ok {
					typingMsg := WSMsgTypingRelay{Type: "typing", FromDeviceId: DeviceID}
					if msgBytes, err := json.Marshal(typingMsg); err == nil {
						if err := conn.Write(r.Context(), message_type, msgBytes); err != nil {
							log.Printf("ошибка пересылки статуса печати: %v", err)
						}
					}
				}
				continue
			}

			var ConnReceiver, Status = registry.Get(NewWSMsgFrom.ToDeviceId)

			if MessageType == "message" {

				var toDeviceUUID pgtype.UUID
				if err := toDeviceUUID.Scan(NewWSMsgFrom.ToDeviceId); err != nil {
					log.Printf("ошибка конвертации Device ID получателя: %v", err)
					rejectSender(r.Context(), ws_object, NewWSMsgFrom.DeliveryId, rejectUnknownDevice)
					continue
				}

				if isBlockedEitherWay(r.Context(), queries, toDeviceUUID, DeviceID) {
					// Заблокировано в любую сторону — ни доставлять, ни ставить в
					// очередь: обычный клиент и так не даёт набрать сообщение
					// (вместо поля ввода — плашка блокировки), это подстраховка
					// на случай изменённого клиента.
					rejectSender(r.Context(), ws_object, NewWSMsgFrom.DeliveryId, rejectBlocked)
					continue
				}

				// Первый обмен сообщением между двумя аккаунтами — источник
				// записи в contacts (см. 018_contacts.sql): сервер раньше вообще
				// не знал "кто с кем переписывается", это нужно для приватности
				// профиля (уровень "только контакты") и прицельной доставки
				// profile_updated. ON CONFLICT DO NOTHING — дёшево звать на
				// каждое сообщение, не только на первое.
				if recipientInfo, err := queries.GetLoginByDeviceID(r.Context(), toDeviceUUID); err == nil {
					var senderDeviceUUID pgtype.UUID
					if err := senderDeviceUUID.Scan(DeviceID); err == nil {
						if senderInfo, err := queries.GetLoginByDeviceID(r.Context(), senderDeviceUUID); err == nil {
							if err := queries.UpsertContactsPair(r.Context(), db.UpsertContactsPairParams{
								AccountID:     senderInfo.AccountID,
								PeerAccountID: recipientInfo.AccountID,
							}); err != nil {
								log.Printf("ошибка записи в contacts: %v", err)
							}
						}
					}
				}

				// Durable-write-first — как в Signal/WhatsApp (store-and-forward):
				// пишем в очередь ВСЕГДА и СРАЗУ, ещё до какой-либо попытки живой
				// доставки. С этого момента сообщение гарантированно не потеряется,
				// что бы ни случилось с соединением получателя дальше — попытка
				// живой доставки ниже (tryLiveDeliverOnce) это просто оптимизация
				// задержки поверх уже гарантированной записи, а не альтернативный
				// путь на её замену (раньше очередь и живая доставка были именно
				// взаимоисключающими путями — отсюда и баг с registry.RemoveIfCurrent
				// по таймауту ack, см. разбор пользовательского теста).
				pendingID, saveErr := queries.SavePendingMessage(r.Context(), db.SavePendingMessageParams{
					ToDeviceID: toDeviceUUID,
					Ciphertext: string(message),
				})
				if saveErr != nil && isForeignKeyViolation(saveErr) {
					// устройства получателя больше нет (переустановил приложение) —
					// доставлять некому и никогда не будет
					log.Printf("сообщение устройству %s отклонено: устройства нет", NewWSMsgFrom.ToDeviceId)
					rejectSender(r.Context(), ws_object, NewWSMsgFrom.DeliveryId, rejectUnknownDevice)
					continue
				}
				if saveErr != nil {
					log.Printf("Ошибка добавления сообщения в очередь: %v", saveErr)
					// Не смогли гарантировать сохранность — НЕ подтверждаем
					// отправителю (см. ackSender ниже): пусть его собственный
					// SendQueueProcessor повторит попытку сам, как при любой
					// другой сетевой ошибке, вместо того чтобы соврать "сервер
					// принял на себя ответственность" за то, что он только что
					// не смог никуда сохранить.
					continue
				}

				// Подтверждаем ОТПРАВИТЕЛЮ СРАЗУ здесь, а не после попытки живой
				// доставки ниже — сообщение уже гарантированно сохранено (см.
				// SavePendingMessage выше), это и есть момент, когда сервер
				// принял на себя ответственность за него.
				//
				// РАНЬШЕ ackSender стоял ПОСЛЕ tryLiveDeliverOnce — а тот
				// синхронно ждёт ack получателя до 5 секунд (см. его код).
				// Вопреки собственному комментарию выше ("просто оптимизация
				// задержки поверх уже гарантированной записи, а не
				// альтернативный путь") на деле попытка живой доставки ВСЁ
				// РАВНО придерживала подтверждение отправителю на всё это
				// время — разбор жалобы пользователя: "если собеседник
				// офлайн — отправка мгновенная, если онлайн — очень долгая",
				// ровно потому что offline-путь (registry.Get внутри
				// tryLiveDeliverOnce) возвращался немедленно, а online —
				// только после ожидания ack получателя/таймаута. Сама живая
				// доставка теперь полностью fire-and-forget в отдельной
				// горутине — её исход больше никак не влияет на то, когда
				// отправитель узнает, что сообщение принято.
				ackSender(r.Context(), ws_object, NewWSMsgFrom.DeliveryId)

				deliveryID := generateDeliveryID()
				relay := WSMsgRelay{
					ToDeviceId: NewWSMsgFrom.ToDeviceId,
					Ciphertext: NewWSMsgFrom.Ciphertext,
					Type:       NewWSMsgFrom.Type,
					DeliveryId: deliveryID,
				}
				go func() {
					if tryLiveDeliverOnce(r.Context(), registry, acks, NewWSMsgFrom.ToDeviceId, message_type, relay) {
						if err := queries.DeletePendingMessage(r.Context(), pendingID); err != nil {
							log.Printf("ошибка удаления доставленного сообщения: %v", err)
						}
					} else if recipientAlive(r.Context(), registry, NewWSMsgFrom.ToDeviceId) {
						// на связи, просто не успел подтвердить за 5с — строка лежит в
						// очереди (см. выше), её довезёт дожим (startPendingMessageSweeper);
						// пуш пришёл бы в живое приложение и ничего бы не показал
						log.Printf("сообщение получателю %s не подтверждено за 5с, но он на связи — довезёт дожим, без пуша", NewWSMsgFrom.ToDeviceId)
					} else {
						// получатель офлайн или соединение зомби — строка уже надёжно
						// лежит в очереди (см. выше), будим получателя пушем
						log.Printf("сообщение получателю %s не доставлено живьём, остаётся в очереди", NewWSMsgFrom.ToDeviceId)
						wakeWithPush(r.Context(), queries, toDeviceUUID, DeviceID, NewWSMsgFrom.Silent)
					}
				}()

			} else if MessageType == "call_offer" {

				var toDeviceUUIDForBlockCheck pgtype.UUID
				if err := toDeviceUUIDForBlockCheck.Scan(NewWSMsgFrom.ToDeviceId); err == nil &&
					isBlockedEitherWay(r.Context(), queries, toDeviceUUIDForBlockCheck, DeviceID) {
					// Заблокировано в любую сторону — звонок не проходит вообще,
					// ни живьём, ни отложенным дозвоном: отвечаем отправителю так
					// же, как если бы получатель был недоступен.
					if write_error := respondCallUnavailable(r.Context(), ws_object); write_error != nil {
						log.Printf("ошибка отправки ответа отправителю: %v", write_error)
						break readLoop
					}
					continue
				}

				// call_offer — единственный кадр звонка, чья тихая потеря
				// фатальна: без него звонок просто никогда не зазвонит, без
				// единого сигнала кому-либо. Поэтому даже если получатель
				// формально "в сети" (Status == true), одной успешной записи
				// в сокет недостаточно — соединение может быть зомби (TCP ещё
				// жив, но Android в фоне/Doze уже не доставляет по нему
				// пакеты). Требуем настоящее подтверждение (ack) от клиента,
				// как и для обычных сообщений; не дождались — считаем
				// получателя офлайн и уходим в очередь отложенных звонков + push,
				// точно так же, как для честно отключённого получателя.
				var callPayload CallSignalPayload
				_ = json.Unmarshal([]byte(NewWSMsgFrom.Ciphertext), &callPayload)

				delivered := false

				if Status == true {
					deliveryID := generateDeliveryID()
					relay := WSMsgRelay{
						ToDeviceId: NewWSMsgFrom.ToDeviceId,
						Ciphertext: NewWSMsgFrom.Ciphertext,
						Type:       MessageType,
						DeliveryId: deliveryID,
					}
					relayBytes, _ := json.Marshal(relay)

					ackChan := acks.Wait(deliveryID)
					write_error := ConnReceiver.Write(r.Context(), message_type, relayBytes)

					if write_error != nil {
						log.Printf("получатель считался онлайн, но запись звонка не удалась (зомби-соединение): %v", write_error)
						acks.Cancel(deliveryID)
						registry.DropZombie(NewWSMsgFrom.ToDeviceId, ConnReceiver)
					} else {
						select {
						case <-ackChan:
							delivered = true
						case <-time.After(5 * time.Second):
							log.Printf("получатель не подтвердил звонок за 5с, считаем офлайн (зомби-соединение)")
							acks.Cancel(deliveryID)
							registry.DropZombie(NewWSMsgFrom.ToDeviceId, ConnReceiver)
						}
					}
				}

				if delivered {
					log.Printf("звонок %s: %s → %s, доставлен живьём", callPayload.CallID, DeviceID, NewWSMsgFrom.ToDeviceId)
				} else {
					log.Printf("звонок %s: %s → %s, получатель не на связи — ждём его до %s, будим пушем", callPayload.CallID, DeviceID, NewWSMsgFrom.ToDeviceId, callRingTTL)
				}

				if !delivered {
					if callPayload.CallID == "" {
						if write_error := respondCallUnavailable(r.Context(), ws_object); write_error != nil {
							log.Printf("ошибка отправки ответа отправителю: %v", write_error)
							break readLoop
						}
					} else {
						toDeviceID := NewWSMsgFrom.ToDeviceId
						callID := callPayload.CallID
						pendingCalls.Start(toDeviceID, callID, DeviceID, message, callRingTTL, func() {
							// "недоступен" — только если звонок так никто и не забрал:
							// раньше уходил безусловно и обрывал уже идущий разговор,
							// когда offer дошёл до получателя мимо очереди отложенных
							if !pendingCalls.Expire(toDeviceID, callID) {
								return
							}
							if callerConn, ok := registry.Get(DeviceID); ok {
								if err := respondCallUnavailable(context.Background(), callerConn); err != nil {
									log.Printf("ошибка отправки call_unavailable по истечении ожидания: %v", err)
								}
							}
						})

						var toDeviceUUID pgtype.UUID
						if uuidErr := toDeviceUUID.Scan(toDeviceID); uuidErr == nil {
							// caller_device_id — тот же класс данных, что и call_id: непрозрачный
							// UUID, ничего не раскрывающий без отдельного авторизованного запроса
							// (см. GetDeviceOwnerInfo на клиенте). Нужен нативной стороне клиента
							// (CallDeclineReceiver), чтобы при отклонении звонка из полностью
							// закрытого приложения было о ком записать пропущенный звонок в
							// локальную историю чата при следующем запуске.
							sendPush(r.Context(), queries, toDeviceUUID, push.TypeCall, map[string]string{
								"call_id":          callID,
								"caller_device_id": DeviceID,
							})
						}
					}
				}

			} else if strings.HasPrefix(MessageType, "call_") {

				if humanCallSignals[MessageType] {
					markCallActivity(r.Context(), queries, registry, DeviceID)
				}

				// Получатель отложенного звонка сам шлёт по нему сигнал (ответ,
				// отказ, ICE) — значит, offer до него дошёл (например, живьём, но
				// ack опоздал из-за медленной связи): ждать больше нечего, снимаем
				// запись вместе с TTL-таймером.
				var ownCall CallSignalPayload
				if json.Unmarshal([]byte(NewWSMsgFrom.Ciphertext), &ownCall) == nil && ownCall.CallID != "" {
					if pendingCalls.TakeIfSame(DeviceID, ownCall.CallID) != nil {
						log.Printf("отложенный звонок %s снят: получатель уже отвечает по нему", ownCall.CallID)
					}
				}

				if Status == true {
					var write_error = ConnReceiver.Write(r.Context(), message_type, message)
					if write_error != nil {
						// write_error — про соединение ПОЛУЧАТЕЛЯ (ConnReceiver),
						// а не отправителя (это же соединение, чей readLoop
						// сейчас выполняется) — break readLoop здесь обрывал бы
						// СВОЁ, рабочее соединение из-за чужого зомби-сокета.
						// Чистим стухший реестр получателя и просто идём дальше
						// читать следующий кадр отправителя.
						log.Printf("ошибка доставки %s получателю (зомби-соединение): %v", MessageType, write_error)
						registry.DropZombie(NewWSMsgFrom.ToDeviceId, ConnReceiver)
						// кадр уйдёт, когда получатель переподключится
						var zombieCall CallSignalPayload
						if json.Unmarshal([]byte(NewWSMsgFrom.Ciphertext), &zombieCall) == nil && zombieCall.CallID != "" {
							callSignals.Add(NewWSMsgFrom.ToDeviceId, message)
						}
					}
				} else {
					var callPayload CallSignalPayload
					_ = json.Unmarshal([]byte(NewWSMsgFrom.Ciphertext), &callPayload)

					var handled bool

					switch MessageType {
					case "call_cancel", "call_end", "call_reject", "call_busy":
						if pendingCalls.Cancel(NewWSMsgFrom.ToDeviceId, callPayload.CallID, DeviceID) {
							handled = true

							// Получатель мог уже звонить нативным
							// foreground-service (см. TypeCall) — не
							// дожидаясь TTL, просим его остановиться прямо
							// сейчас.
							var toDeviceUUID pgtype.UUID
							if uuidErr := toDeviceUUID.Scan(NewWSMsgFrom.ToDeviceId); uuidErr == nil {
								sendPush(r.Context(), queries, toDeviceUUID, push.TypeCallCancel, map[string]string{"call_id": callPayload.CallID})
							}
						}

					default: // call_ice, call_video_state и т.п. — буферизуем к уже ждущему звонку
						if pendingCalls.Append(NewWSMsgFrom.ToDeviceId, callPayload.CallID, message) {
							handled = true
						}
					}

					if !handled {
						// звонок уже идёт, собеседник на секунды выпал из сети — кадр ждёт его
						respond := respondCallUnavailable
						if callPayload.CallID != "" {
							callSignals.Add(NewWSMsgFrom.ToDeviceId, message)
							log.Printf("call signals: %s для %s сохранён до переподключения", MessageType, NewWSMsgFrom.ToDeviceId)
							respond = respondCallBuffered
						}
						if write_error := respond(r.Context(), ws_object); write_error != nil {
							log.Printf("ошибка отправки ответа отправителю: %v", write_error)
							break readLoop
						}
					}
				}

			} else {
				log.Printf("неизвестный тип сообщения: %s", MessageType)
			}

		}

	}

}
