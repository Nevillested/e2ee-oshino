package api

import (
	"testing"
	"time"
)

func TestPushThrottleOnePushPerIntervalPerDevice(t *testing.T) {
	now := time.Unix(1000, 0)
	th := newPushThrottle(func() time.Time { return now })

	if !th.allow("a") {
		t.Fatal("первый пуш устройству должен пройти")
	}
	if th.allow("a") {
		t.Fatal("второй пуш тому же устройству в пределах интервала не нужен")
	}
	if !th.allow("b") {
		t.Fatal("другому устройству — свой счёт")
	}
	now = now.Add(messagePushInterval)
	if !th.allow("a") {
		t.Fatal("по истечении интервала пуш снова нужен")
	}
}
