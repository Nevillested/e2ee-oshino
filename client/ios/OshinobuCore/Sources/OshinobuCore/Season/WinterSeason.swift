import Foundation

/// Новогоднее оформление списка чатов: каждый год с 20 декабря по 20 января включительно,
/// по местной дате устройства. Вшито в приложение, без настроек. Те же даты — в Android
/// (`WinterSeason.kt`) и Linux (`WinterSeason.h`).
public enum WinterSeason {
    /// `month` — 1...12, `day` — 1...31.
    public static func isActive(month: Int, day: Int) -> Bool {
        (month == 12 && day >= 20) || (month == 1 && day <= 20)
    }

    public static func isActive(on date: Date, calendar: Calendar = .current) -> Bool {
        let c = calendar.dateComponents([.month, .day], from: date)
        return isActive(month: c.month ?? 0, day: c.day ?? 0)
    }
}
