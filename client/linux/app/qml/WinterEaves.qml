import QtQuick

// Снег на нижнем краю шапки списка чатов и сосульки под ним (новогоднее оформление, см.
// App.winter). Тот же рисунок — в Android (Winter.kt) и iOS (Winter.swift). Мышь не ловит.
Canvas {
    id: eaves
    implicitHeight: 24
    readonly property bool dark: Ui.c.isDark
    readonly property color snow: dark ? "#F3F7FF" : "#FFFFFF"
    readonly property color snowShade: dark ? "#C3D3E8" : "#A9C1DC"
    readonly property color ice: dark ? "#DCEEFF" : "#9CC4EA"
    onWidthChanged: requestPaint()
    onDarkChanged: requestPaint()

    onPaint: {
        const ctx = getContext("2d")
        ctx.reset()
        const w = width
        const top = x => 3.5 - 2.2 * Math.sin(x / 23) - 1.2 * Math.sin(x / 8.5 + 1)
        const bottom = x => 9 + 0.9 * Math.sin(x / 14 + 0.5)
        // детерминированный генератор: сосульки при каждой отрисовке одни и те же
        let seed = 2012
        const rnd = () => { seed = (seed * 1103515245 + 12345) % 2147483648; return seed / 2147483648 }

        // сосульки — до снега, чтобы их верх прятался под ним
        let x = 5 + rnd() * 6
        while (x < w - 4) {
            const len = 4 + rnd() * 11
            const half = 1.6 + rnd() * 1.6
            const y0 = bottom(x) - 1.5
            const g = ctx.createLinearGradient(x, y0, x, y0 + len)
            g.addColorStop(0, Qt.rgba(ice.r, ice.g, ice.b, 0.95))
            g.addColorStop(1, Qt.rgba(ice.r, ice.g, ice.b, 0.35))
            ctx.fillStyle = g
            ctx.beginPath()
            ctx.moveTo(x - half, y0)
            ctx.quadraticCurveTo(x - half * 0.45, y0 + len * 0.55, x, y0 + len)
            ctx.quadraticCurveTo(x + half * 0.45, y0 + len * 0.55, x + half, y0)
            ctx.closePath()
            ctx.fill()
            x += 8 + rnd() * 13
        }

        ctx.beginPath()
        ctx.moveTo(0, top(0))
        for (let px = 2; px < w + 2; px += 2) ctx.lineTo(px, top(px))
        for (let px = w; px > -2; px -= 2) ctx.lineTo(px, bottom(px))
        ctx.closePath()
        ctx.fillStyle = snow
        ctx.fill()
        // контур — иначе на светлой теме белый снег сливается с фоном
        ctx.strokeStyle = snowShade
        ctx.lineWidth = 0.8
        ctx.stroke()
    }
}
