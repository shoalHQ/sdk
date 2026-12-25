import XCTest
@testable import Shoal
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// Answers requests from a table: the first stream runs out with the run going, the second ends on an approval.
final class StubProtocol: URLProtocol {
    static var streams = 0
    static var targets: [String] = []

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func stopLoading() {}

    override func startLoading() {
        let url = request.url!
        Self.targets.append("\(url.absoluteString) \(request.value(forHTTPHeaderField: "Accept") ?? "")")
        var type = "application/json"
        var body: String
        if url.path.hasSuffix("/events") {
            type = "text/event-stream"
            Self.streams += 1
            body = Self.streams == 1
                ? ": keep-alive\n\nevent: event\nid: 1\ndata: {\"seq\":1,\"kind\":\"input\"}\n\nevent: delta\r\ndata: {\"thread\":\"main\",\"text\":\"Hel\"}\r\n\r\nevent: delta\ndata: {\"thread\":\"main\",\"text\":\"lo\"}\n\nevent: end\ndata: {\"next\":3}\n\n"
                : "event: event\ndata: {\"seq\":4,\"kind\":\"assistant\",\"text\":\"Hello\"}\n\nevent: event\ndata: {\"seq\":5,\"kind\":\"approval\",\"id\":\"ap1\"}\n\n: hold\n\n"
        } else {
            body = "{\"id\":\"r1\",\"state\":\"\(Self.streams > 1 ? "approval" : "running")\"}"
        }
        let res = HTTPURLResponse(url: url, statusCode: 200, httpVersion: "HTTP/1.1", headerFields: ["Content-Type": type])!
        client?.urlProtocol(self, didReceive: res, cacheStoragePolicy: .notAllowed)
        let data = Data(body.utf8)
        // Two pieces, split mid-frame, to check frames are joined across chunks.
        client?.urlProtocol(self, didLoad: data.prefix(20))
        client?.urlProtocol(self, didLoad: data.dropFirst(20))
        client?.urlProtocolDidFinishLoading(self)
    }
}

final class StreamTests: XCTestCase {
    func testReadsAFrame() {
        XCTAssertEqual(ShoalComputer.sseFrame("event: delta\ndata: {\"text\":\"Hi\"}")?.0, "delta")
        XCTAssertEqual(ShoalComputer.sseFrame("data: a\ndata: b")?.1, "a\nb")
        XCTAssertNil(ShoalComputer.sseFrame(": keep-alive"))
    }

    func testStreamsTextAndSteps() async throws {
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [StubProtocol.self]
        let pc = ShoalComputer(agentId: "a1", baseURL: "https://x.test/api/v1", session: URLSession(configuration: config)) {
            ComputerSession(token: "cs_test", expiresAt: Date().addingTimeInterval(3600), agentId: "a1", mcpUrl: nil)
        }
        let run = try await pc.agent.run(id: "r1")
        var text = ""
        var kinds: [String] = []
        for try await e in run.stream() {
            switch e {
            case .text(_, let t): text += t
            case .step(_, let step): kinds.append(step["kind"]?.stringValue ?? "")
            }
        }
        XCTAssertEqual(text, "Hello")
        XCTAssertEqual(kinds, ["input", "assistant", "approval"])
        let streams = StubProtocol.targets.filter { $0.contains("/events") }
        XCTAssertTrue(streams[0].contains("after=0") && streams[0].hasSuffix("text/event-stream"), "\(streams)")
        XCTAssertTrue(streams[1].contains("after=3"), "\(streams)")
    }
}
