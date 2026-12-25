import XCTest
@testable import Shoal

/// Runs only from the live workflow, which makes a computer with Shoal's agent on and passes its id. Against the real
/// API, with a computer session as an app holds: the computer, runs and answers, the conversation, a photo, a question
/// answered with reply(), and the live event stream.
final class LiveTests: XCTestCase {
    func testLiveApp() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let key = env["SHOAL_TEST_KEY"], !key.isEmpty, let id = env["E2E_AGENT"], let image = env["E2E_IMAGE"] else {
            throw XCTSkip("Live tests need SHOAL_TEST_KEY, E2E_AGENT and E2E_IMAGE")
        }
        let base = env["SHOAL_BASE_URL"] ?? "https://dev.useshoal.com/api/v1"
        // The app's backend: mints a session with the API key. The app itself only ever holds the session.
        let pc = ShoalComputer(agentId: id, baseURL: base) {
            var req = URLRequest(url: URL(string: "\(base)/computers/\(id)/sessions")!)
            req.httpMethod = "POST"
            req.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = Data("{}".utf8)
            let (data, _) = try await URLSession.shared.data(for: req)
            return try JSONDecoder().decode(ComputerSession.self, from: data)
        }

        let info = try await pc.get()
        XCTAssertEqual(info["agent_id"]?.stringValue, id, "a session reads its computer")

        // The live stream, open before the run.
        let seen = Counter()
        let connected = expectation(description: "the event stream connects")
        let listener = Task {
            for try await _ in pc.events(onConnect: { connected.fulfill() }) { await seen.add() }
        }
        await fulfillment(of: [connected], timeout: 30)

        var run = try await pc.agent.run("What is 6 times 7? Reply with the number only.")
        try await run.wait()
        XCTAssertTrue(run.answer?.contains("42") ?? false, "the run answers: \(run.answer ?? "nil")")
        let msgs = try await run.messages()
        XCTAssertEqual(msgs.first?.from, "person")
        XCTAssertTrue(msgs.contains { $0.from == "agent" }, "messages() has the agent's answer")

        var next = try await run.followUp("And 6 times 8? Reply with the number only.")
        try await next.wait()
        XCTAssertTrue(next.answer?.contains("48") ?? false, "follow-up answers: \(next.answer ?? "nil")")
        let convo = try await next.conversation()
        XCTAssertEqual(convo.runs.count, 2, "conversation() covers both runs")
        XCTAssertEqual(convo.messages.filter { $0.from == "person" }.count, 2)

        let photo = try Data(contentsOf: URL(fileURLWithPath: image))
        let up = try await pc.files.upload("uploads/photo.png", data: photo)
        XCTAssertEqual(up["size"]?.doubleValue.map { Int($0) }, photo.count, "the photo uploads")
        var p = try await pc.agent.run("What is the total on this receipt? Reply with the number only.", files: ["uploads/photo.png"])
        try await p.wait()
        XCTAssertTrue(p.answer?.contains("13.45") ?? false, "the agent reads the photo: \(p.answer ?? "nil")")
        let pm = try await p.messages()
        XCTAssertEqual(pm.first?.files ?? [], ["uploads/photo.png"], "the message carries the photo")
        do {
            _ = try await pc.files.upload("notes/x.txt", data: Data("x".utf8))
            XCTFail("a session uploaded outside uploads/")
        } catch {}

        var q = try await pc.agent.run("Ask me which colour I want, offering exactly two choices: red and blue. Wait for my answer, then reply with the colour only.")
        try await q.wait()
        XCTAssertEqual(q.state, "question", "the agent asks")
        if q.state == "question" {
            try await q.reply(nil, "blue")
            try await q.wait()
            XCTAssertTrue(q.answer?.lowercased().contains("blue") ?? false, "reply() answers: \(q.answer ?? "nil")")
        }

        // The reply as it is written.
        var essay = try await pc.agent.run("Write a 300-word essay about herons. Do not use any tools.")
        var streamed = ""
        var sawReply = false
        for try await e in essay.stream() {
            switch e {
            case .text("main", let piece): if !sawReply { streamed += piece }
            case .step(_, let step): if step["kind"]?.stringValue == "assistant" { sawReply = true }
            default: break
            }
        }
        try await essay.refresh()
        XCTAssertGreaterThan(streamed.count, 100, "text pieces arrived before the reply step")
        XCTAssertEqual(essay.state, "waiting")

        let runs = try await pc.agent.runs(limit: 10)
        XCTAssertGreaterThanOrEqual(runs.count, 5, "runs() lists them")
        try await Task.sleep(nanoseconds: 2_000_000_000)
        let count = await seen.value
        XCTAssertGreaterThan(count, 0, "the stream delivered events")
        listener.cancel()
    }
}

actor Counter {
    private(set) var value = 0
    func add() { value += 1 }
}
