import OshinobuCore
import SwiftUI

// Новогоднее оформление списка чатов: снег на нижнем краю шапки с сосульками, шапка Деда
// Мороза у статуса подключения, редкий снегопад поверх списка. Всё рисуется кодом.
// Тот же вид — в Android (`Winter.kt`) и Linux (`Winter.qml`).

/// Скрытый переключатель: 5 быстрых тапов по статусу подключения включают оформление вне
/// сезона или выключают в сезон. Живёт до перезапуска; nil — по расписанию.
@Observable final class WinterOverride {
    static let shared = WinterOverride()
    var enabled: Bool?

    private static let taps = 5
    private static let window: TimeInterval = 3
    private var count = 0
    private var firstAt = Date.distantPast

    /// `active` — включено ли оформление сейчас: с него и переключаем.
    func tap(active: Bool) {
        let now = Date()
        if count == 0 || now.timeIntervalSince(firstAt) > Self.window {
            count = 0
            firstAt = now
        }
        count += 1
        if count == Self.taps {
            count = 0
            enabled = !active
        }
    }
}

enum Winter {
    /// По сезону (см. `WinterSeason`) на сегодняшнюю дату, если не переключено вручную.
    static var isActive: Bool { WinterOverride.shared.enabled ?? WinterSeason.isActive(on: Date()) }
}

struct WinterPalette {
    let snow: Color
    let snowShade: Color
    let ice: Color
    let flake: Color
    let flakeAlpha: Double

    init(_ theme: AppTheme) {
        if theme.isDark {
            snow = Color(hex: 0xF3F7FF); snowShade = Color(hex: 0xC3D3E8); ice = Color(hex: 0xDCEEFF)
            flake = .white; flakeAlpha = 1
        } else {
            // на светлом фоне белый снег не виден — голубоватые тени и снежинки
            snow = .white; snowShade = Color(hex: 0xA9C1DC); ice = Color(hex: 0x9CC4EA)
            flake = Color(hex: 0x8FB3DA); flakeAlpha = 1.25
        }
    }
}

/// Детерминированный генератор: сосульки при каждой отрисовке одни и те же.
private struct SeededRandom {
    private var state: UInt64
    init(seed: UInt64) { state = seed }
    mutating func next() -> CGFloat {
        state = state &* 6364136223846793005 &+ 1442695040888963407
        return CGFloat(state >> 40) / CGFloat(1 << 24)
    }
}

/// Снег на нижнем краю шапки и сосульки под ним; ставится по нижнему краю шапки и свисает
/// на верх списка. Касаний не перехватывает.
struct WinterEaves: View {
    let palette: WinterPalette

    var body: some View {
        Canvas { ctx, size in
            let w = size.width
            func top(_ x: CGFloat) -> CGFloat { 3.5 - 2.2 * sin(x / 23) - 1.2 * sin(x / 8.5 + 1) }
            func bottom(_ x: CGFloat) -> CGFloat { 9 + 0.9 * sin(x / 14 + 0.5) }

            // сосульки — до снега, чтобы их верх прятался под ним
            var rnd = SeededRandom(seed: 2012)
            var x: CGFloat = 5 + rnd.next() * 6
            while x < w - 4 {
                let len = 4 + rnd.next() * 11
                let half = 1.6 + rnd.next() * 1.6
                let y0 = bottom(x) - 1.5
                var icicle = Path()
                icicle.move(to: CGPoint(x: x - half, y: y0))
                icicle.addQuadCurve(to: CGPoint(x: x, y: y0 + len), control: CGPoint(x: x - half * 0.45, y: y0 + len * 0.55))
                icicle.addQuadCurve(to: CGPoint(x: x + half, y: y0), control: CGPoint(x: x + half * 0.45, y: y0 + len * 0.55))
                icicle.closeSubpath()
                ctx.fill(icicle, with: .linearGradient(
                    Gradient(colors: [palette.ice.opacity(0.95), palette.ice.opacity(0.35)]),
                    startPoint: CGPoint(x: x, y: y0), endPoint: CGPoint(x: x, y: y0 + len)
                ))
                x += 8 + rnd.next() * 13
            }

            let step: CGFloat = 2
            var snow = Path()
            snow.move(to: CGPoint(x: 0, y: top(0)))
            var px = step
            while px < w + step { snow.addLine(to: CGPoint(x: px, y: top(px))); px += step }
            px = w
            while px > -step { snow.addLine(to: CGPoint(x: px, y: bottom(px))); px -= step }
            snow.closeSubpath()
            ctx.fill(snow, with: .color(palette.snow))
            // контур — иначе на светлой теме белый снег сливается с фоном
            ctx.stroke(snow, with: .color(palette.snowShade), lineWidth: 0.8)
        }
        .allowsHitTesting(false)
    }
}

/// Красная шапка с белой опушкой и помпоном, чуть набекрень.
struct SantaHat: View {
    private static let furEdge = Color(hex: 0xC9D3E0)

    var body: some View {
        Canvas { ctx, size in
            let w = size.width, h = size.height
            var body = Path()
            body.move(to: CGPoint(x: 0.14 * w, y: 0.74 * h))
            body.addQuadCurve(to: CGPoint(x: 0.74 * w, y: 0.10 * h), control: CGPoint(x: 0.30 * w, y: 0.02 * h))
            body.addQuadCurve(to: CGPoint(x: 0.90 * w, y: 0.36 * h), control: CGPoint(x: 0.92 * w, y: 0.16 * h))
            body.addQuadCurve(to: CGPoint(x: 0.84 * w, y: 0.74 * h), control: CGPoint(x: 0.74 * w, y: 0.30 * h))
            body.closeSubpath()
            ctx.fill(body, with: .linearGradient(
                Gradient(colors: [Color(hex: 0xE53935), Color(hex: 0xB71C1C)]),
                startPoint: .zero, endPoint: CGPoint(x: w, y: h)
            ))
            // опушка и помпон с контуром — на светлой теме белое не сливается с фоном
            let fur = Path(roundedRect: CGRect(x: 0.06 * w, y: 0.66 * h, width: 0.88 * w, height: 0.26 * h), cornerRadius: 0.13 * h)
            let r = 0.12 * w
            let pompom = Path(ellipseIn: CGRect(x: 0.90 * w - r, y: 0.38 * h - r, width: 2 * r, height: 2 * r))
            for part in [fur, pompom] {
                ctx.fill(part, with: .color(.white))
                ctx.stroke(part, with: .color(Self.furEdge), lineWidth: 0.8)
            }
        }
        .rotationEffect(.degrees(-14))
        .allowsHitTesting(false)
    }
}

private struct Flake {
    /// 0 — далеко (мелкая, медленная, бледная), 1 — близко.
    let x0, y0, radius, speed, sway, swayFreq, phase, alpha: CGFloat

    init() {
        let depth = CGFloat.random(in: 0...1)
        x0 = .random(in: 0...1)
        y0 = .random(in: 0...1)
        radius = 1.1 + depth * 2.2
        speed = 16 + depth * 30
        sway = .random(in: 5...16)
        swayFreq = .random(in: 0.35...1.05)
        phase = .random(in: 0...(2 * .pi))
        alpha = 0.22 + depth * 0.45
    }
}

/// Редкий снегопад; при «Уменьшении движения» не идёт. `paused` — экран не виден
/// (открыт чат поверх, приложение не активно): кадры не считаются.
struct Snowfall: View {
    let palette: WinterPalette
    let paused: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var flakes = (0..<28).map { _ in Flake() }
    @State private var start = Date()

    var body: some View {
        if !reduceMotion {
            TimelineView(.animation(paused: paused)) { timeline in
                Canvas { ctx, size in
                    let t = CGFloat(timeline.date.timeIntervalSince(start))
                    let margin: CGFloat = 8
                    let travel = size.height + 2 * margin
                    for f in flakes {
                        let y = (f.y0 * travel + f.speed * t).truncatingRemainder(dividingBy: travel) - margin
                        let x = f.x0 * size.width + sin(t * f.swayFreq + f.phase) * f.sway
                        let r = f.radius
                        ctx.fill(
                            Path(ellipseIn: CGRect(x: x - r, y: y - r, width: 2 * r, height: 2 * r)),
                            with: .color(palette.flake.opacity(min(1, f.alpha * palette.flakeAlpha)))
                        )
                    }
                }
            }
            .allowsHitTesting(false)
        }
    }
}
