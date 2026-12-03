package api

import (
	"context"
	"log"
	"server/internal/db"
	"server/internal/push"
	"sync"
	"time"

	"github.com/jackc/pgx/v5/pgtype"
)

// sendPush — разбудить устройство пушем: Android — через FCM, iOS — через
// APNs (звонок — VoIP-токен, остальное — обычный). У устройства есть токен
// одного из видов; недействительный APNs-токен забываем. Каждый пуш — строка
// в журнале: без неё не понять, дошёл ли звонок до Google/Apple (разбор
// 2026-12-03: звонок Elena → g1ts0 не зазвонил, а в журнале не было ничего).
func sendPush(ctx context.Context, queries *db.Queries, device pgtype.UUID, pushType push.PushType, extra map[string]string) {
	deviceID := uuidString(device)
	if token, err := queries.GetPushTokenByDevice(ctx, device); err == nil {
		if id, sendErr := push.SendDataPush(ctx, token.FcmToken, pushType, extra); sendErr != nil {
			log.Printf("push %s → %s: FCM ошибка: %v", pushType, deviceID, sendErr)
		} else if id != "" {
			log.Printf("push %s → %s: FCM принял (%s)", pushType, deviceID, id)
		}
	}
	tokens, err := queries.GetApnsTokensByDevice(ctx, device)
	if err != nil {
		return
	}
	target := tokens.AlertToken
	if pushType == push.TypeCall {
		target = tokens.VoipToken
	}
	if !target.Valid {
		return
	}
	res := push.SendAPNs(ctx, target.String, tokens.Sandbox, pushType, extra)
	if res.Gone {
		log.Printf("push: APNs-токен устройства недействителен — удалён")
		if err := queries.DeleteApnsTokensByDevice(ctx, device); err != nil {
			log.Printf("push: не удалось удалить APNs-токен: %v", err)
		}
		return
	}
	log.Printf("push %s → %s: отправлен в APNs", pushType, deviceID)
}

// Пуши о сообщениях одному устройству — не чаще раза в messagePushInterval.
// Первый пуш уже будит приложение, и оно забирает всю очередь разом;
// остальные из той же пачки только приходят впустую, без уведомления. А
// Google за поток пушей высокого приоритета без уведомления понижает
// приоритет всех пушей приложения, в том числе звонков — и в глубоком сне
// они доходят с опозданием на минуты (Pixel 7 Pro 2026-12-03).
const messagePushInterval = 15 * time.Second

type pushThrottle struct {
	mu   sync.Mutex
	last map[string]time.Time
	now  func() time.Time
}

func newPushThrottle(now func() time.Time) *pushThrottle {
	return &pushThrottle{last: map[string]time.Time{}, now: now}
}

// allow — можно ли слать пуш устройству сейчас; да — время запоминается.
func (t *pushThrottle) allow(deviceID string) bool {
	t.mu.Lock()
	defer t.mu.Unlock()
	now := t.now()
	if last, ok := t.last[deviceID]; ok && now.Sub(last) < messagePushInterval {
		return false
	}
	t.last[deviceID] = now
	// старые отметки не копятся: каждая живёт не дольше интервала
	for id, at := range t.last {
		if now.Sub(at) >= messagePushInterval {
			delete(t.last, id)
		}
	}
	return true
}

var messagePushes = newPushThrottle(time.Now)

func uuidString(u pgtype.UUID) string {
	if v, err := u.Value(); err == nil {
		if s, ok := v.(string); ok {
			return s
		}
	}
	return "?"
}
