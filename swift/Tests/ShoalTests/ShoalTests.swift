import XCTest
@testable import Shoal

final class ShoalTests: XCTestCase {
    func testDecodesAnEvent() throws {
        let json = #"{"id":"evt_1","type":"agent.event","agent_id":"a1","created_at":"2026-12-23T00:00:00Z","data":{"run":"r1","kind":"assistant","n":2}}"#
        let e = try JSONDecoder().decode(ShoalEvent.self, from: Data(json.utf8))
        XCTAssertEqual(e.agentId, "a1")
        XCTAssertEqual(e.data["kind"]?.stringValue, "assistant")
        XCTAssertEqual(e.data["n"]?.doubleValue, 2)
    }

    func testAddsWhereToPickUp() {
        XCTAssertEqual(ShoalEvents.withAfter("wss://x/c?ticket=t", "evt_9"), "wss://x/c?ticket=t&after=evt_9")
        XCTAssertEqual(ShoalEvents.withAfter("wss://x/c?ticket=t&after=evt_1", "evt_9"), "wss://x/c?ticket=t&after=evt_1")
        XCTAssertEqual(ShoalEvents.withAfter("wss://x/c?ticket=t", nil), "wss://x/c?ticket=t")
    }
}
