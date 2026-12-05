// Даты новогоднего оформления (support/WinterSeason.h) — те же, что в тестах Android и iOS.

#include "support/WinterSeason.h"

#include <QtTest>

class WinterSeasonTest : public QObject {
    Q_OBJECT
private Q_SLOTS:
    void activeFromDecember20ToJanuary20Inclusive() {
        QVERIFY(!osh::WinterSeason::isActive(12, 19));
        QVERIFY(osh::WinterSeason::isActive(12, 20));
        QVERIFY(osh::WinterSeason::isActive(12, 31));
        QVERIFY(osh::WinterSeason::isActive(1, 1));
        QVERIFY(osh::WinterSeason::isActive(1, 20));
        QVERIFY(!osh::WinterSeason::isActive(1, 21));
        QVERIFY(!osh::WinterSeason::isActive(6, 15));
        QVERIFY(!osh::WinterSeason::isActive(11, 30));
        QVERIFY(!osh::WinterSeason::isActive(2, 1));
        QVERIFY(osh::WinterSeason::isActive(QDate(2026, 12, 25)));
    }
};

QTEST_GUILESS_MAIN(WinterSeasonTest)
#include "WinterSeasonTest.moc"
