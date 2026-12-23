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

final class ComputerSessionTests: XCTestCase {
    func testDecodesASessionFromABackend() throws {
        let json = #"{"token":"cs_abc.def","expires_at":"2026-12-23T10:00:00.000Z","agent_id":"a1","mcp_url":"https://x/api/v1/computers/a1/mcp"}"#
        let s = try JSONDecoder().decode(ComputerSession.self, from: Data(json.utf8))
        XCTAssertEqual(s.agentId, "a1")
        XCTAssertEqual(s.token, "cs_abc.def")
        XCTAssertGreaterThan(s.expiresAt.timeIntervalSince1970, 1_798_000_000)
    }

    func testMcpCarriesTheSession() async throws {
        let pc = ShoalComputer(agentId: "a1", baseURL: "https://x/api/v1") {
            ComputerSession(token: "cs_1", expiresAt: Date().addingTimeInterval(3600), agentId: "a1", mcpUrl: nil)
        }
        let mcp = try await pc.mcp()
        XCTAssertEqual(mcp.url.absoluteString, "https://x/api/v1/computers/a1/mcp")
        XCTAssertEqual(mcp.headers["Authorization"], "Bearer cs_1")
    }
}
