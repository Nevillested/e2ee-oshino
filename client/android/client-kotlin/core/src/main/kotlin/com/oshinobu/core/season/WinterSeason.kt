package com.oshinobu.core.season

/**
 * Новогоднее оформление списка чатов: каждый год с 20 декабря по 20 января
 * включительно, по местной дате устройства. Вшито в приложение, без настроек.
 * Те же даты — в iOS (`WinterSeason.swift`) и Linux (`WinterSeason.h`).
 */
object WinterSeason {
    /** [month] — 1..12, [day] — 1..31. */
    fun isActive(month: Int, day: Int): Boolean =
        (month == 12 && day >= 20) || (month == 1 && day <= 20)
}
