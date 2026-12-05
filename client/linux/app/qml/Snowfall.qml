import QtQuick

// Редкий снегопад поверх списка чатов (новогоднее оформление). Кадры считаются, только пока
// виден и окно приложения активно. Мышь не ловит.
Canvas {
    id: snowfall
    readonly property bool dark: Ui.c.isDark
    readonly property color flake: dark ? "#FFFFFF" : "#8FB3DA"
    readonly property real flakeAlpha: dark ? 1 : 1.25
    property real seconds: 0
    property var flakes: []

    Component.onCompleted: {
        const list = []
        for (let i = 0; i < 28; i++) {
            // depth: 0 — далеко (мелкая, медленная, бледная), 1 — близко
            const depth = Math.random()
            list.push({
                x0: Math.random(), y0: Math.random(),
                radius: 1.1 + depth * 2.2, speed: 16 + depth * 30,
                sway: 5 + Math.random() * 11, swayFreq: 0.35 + Math.random() * 0.7,
                phase: Math.random() * 2 * Math.PI, alpha: 0.22 + depth * 0.45
            })
        }
        flakes = list
    }

    Timer {
        interval: 33
        repeat: true
        running: snowfall.visible && Qt.application.state === Qt.ApplicationActive
        onTriggered: {
            snowfall.seconds += interval / 1000
            snowfall.requestPaint()
        }
    }

    onPaint: {
        const ctx = getContext("2d")
        ctx.reset()
        const t = seconds
        const margin = 8
        const travel = height + 2 * margin
        for (const f of flakes) {
            const y = (f.y0 * travel + f.speed * t) % travel - margin
            const x = f.x0 * width + Math.sin(t * f.swayFreq + f.phase) * f.sway
            ctx.fillStyle = Qt.rgba(flake.r, flake.g, flake.b, Math.min(1, f.alpha * flakeAlpha))
            ctx.beginPath()
            ctx.arc(x, y, f.radius, 0, 2 * Math.PI)
            ctx.fill()
        }
    }
}
