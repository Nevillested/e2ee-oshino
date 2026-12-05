#pragma once

#include <QDate>

namespace osh {

// Новогоднее оформление списка чатов: каждый год с 20 декабря по 20 января включительно,
// по местной дате. Вшито в приложение, без настроек. Те же даты — в Android
// (`WinterSeason.kt`) и iOS (`WinterSeason.swift`).
namespace WinterSeason {

inline bool isActive(int month, int day) { return (month == 12 && day >= 20) || (month == 1 && day <= 20); }

inline bool isActive(const QDate &date) { return isActive(date.month(), date.day()); }

} // namespace WinterSeason
} // namespace osh
