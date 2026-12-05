import XCTest
@testable import OshinobuCore

final class WinterSeasonTests: XCTestCase {
    func testActiveFromDecember20ToJanuary20Inclusive() {
        XCTAssertFalse(WinterSeason.isActive(month: 12, day: 19))
        XCTAssertTrue(WinterSeason.isActive(month: 12, day: 20))
        XCTAssertTrue(WinterSeason.isActive(month: 12, day: 31))
        XCTAssertTrue(WinterSeason.isActive(month: 1, day: 1))
        XCTAssertTrue(WinterSeason.isActive(month: 1, day: 20))
        XCTAssertFalse(WinterSeason.isActive(month: 1, day: 21))
        XCTAssertFalse(WinterSeason.isActive(month: 6, day: 15))
        XCTAssertFalse(WinterSeason.isActive(month: 11, day: 30))
        XCTAssertFalse(WinterSeason.isActive(month: 2, day: 1))
    }
}
