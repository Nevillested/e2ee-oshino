import QtQuick

// Красная шапка Деда Мороза с белой опушкой и помпоном, чуть набекрень (новогоднее оформление).
Canvas {
    implicitWidth: 26
    implicitHeight: 22
    rotation: -14

    onPaint: {
        const ctx = getContext("2d")
        ctx.reset()
        const w = width, h = height
        const red = ctx.createLinearGradient(0, 0, w, h)
        red.addColorStop(0, "#E53935")
        red.addColorStop(1, "#B71C1C")
        ctx.fillStyle = red
        ctx.beginPath()
        ctx.moveTo(0.14 * w, 0.74 * h)
        ctx.quadraticCurveTo(0.30 * w, 0.02 * h, 0.74 * w, 0.10 * h)
        ctx.quadraticCurveTo(0.92 * w, 0.16 * h, 0.90 * w, 0.36 * h)
        ctx.quadraticCurveTo(0.74 * w, 0.30 * h, 0.84 * w, 0.74 * h)
        ctx.closePath()
        ctx.fill()

        // опушка и помпон с контуром — на светлой теме белое не сливается с фоном
        ctx.fillStyle = "#FFFFFF"
        ctx.strokeStyle = "#C9D3E0"
        ctx.lineWidth = 0.8
        ctx.beginPath()
        ctx.roundedRect(0.06 * w, 0.66 * h, 0.88 * w, 0.26 * h, 0.13 * h, 0.13 * h)
        ctx.fill()
        ctx.stroke()
        ctx.beginPath()
        ctx.arc(0.90 * w, 0.38 * h, 0.12 * w, 0, 2 * Math.PI)
        ctx.fill()
        ctx.stroke()
    }
}
