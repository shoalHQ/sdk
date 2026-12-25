import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/// One piece of a live run (`Run.stream()`). The main agent's thread is "main"; a helper's is its id.
public enum StreamEvent: Sendable {
    /// A piece of the reply as the model writes it.
    case text(thread: String, text: String)
    /// A whole step, as `Run.steps` gives it.
    case step(thread: String, step: JSONValue)
}

extension ShoalComputer {
    /// One frame's event and data, or nil for a frame of comments only.
    static func sseFrame(_ raw: String) -> (String, String)? {
        var event = "message"
        var data: [String] = []
        for line in raw.split(separator: "\n", omittingEmptySubsequences: false) {
            if line.isEmpty || line.hasPrefix(":") { continue }
            let parts = line.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
            let name = String(parts[0])
            var value = parts.count > 1 ? String(parts[1]) : ""
            if value.hasPrefix(" ") { value.removeFirst() }
            if name == "event" { event = value } else if name == "data" { data.append(value) }
        }
        return data.isEmpty && event == "message" ? nil : (event, data.joined(separator: "\n"))
    }

    /// A server-sent event stream: calls `onFrame` with each frame's event and data; return true to close it.
    func sse(_ p: String, after: Int, _ onFrame: (String, String) async throws -> Bool) async throws {
        var renewed = false
        while true {
            let s = try await sessionNow()
            guard let url = URL(string: baseURL + p + "?after=\(after)") else { throw URLError(.badURL) }
            var req = URLRequest(url: url)
            req.setValue("Bearer \(s.token)", forHTTPHeaderField: "Authorization")
            req.setValue("shoal-swift/0.3.10", forHTTPHeaderField: "User-Agent")
            req.setValue("text/event-stream", forHTTPHeaderField: "Accept")
            req.setValue(String(after), forHTTPHeaderField: "Last-Event-ID")
            // A stream lasts as long as the run (the server ends it within ten minutes and sends a comment every 15 s).
            req.timeoutInterval = 15 * 60
            let (bytes, res) = try await session.bytes(for: req)
            let status = (res as? HTTPURLResponse)?.statusCode ?? 0
            if status == 401 && !renewed {
                renewed = true
                _ = try await sessionNow(force: true)
                continue
            }
            if status >= 400 {
                var body = Data()
                for try await b in bytes { body.append(b) }
                let parsed = (try? JSONDecoder().decode(JSONValue.self, from: body)) ?? .object([:])
                throw ShoalError(status: status, code: parsed["error"]?["code"]?.stringValue,
                                 message: parsed["error"]?["message"]?.stringValue ?? "Shoal answered \(status)")
            }
            // Bytes, not lines: a frame ends at a blank line, which a line reader would hide.
            var buf = Data()
            for try await b in bytes {
                if b == 13 { continue }
                buf.append(b)
                if b == 10 && buf.count >= 2 && buf[buf.count - 2] == 10 {
                    let raw = String(decoding: buf, as: UTF8.self)
                    buf.removeAll(keepingCapacity: true)
                    if let f = Self.sseFrame(raw), try await onFrame(f.0, f.1) { return }
                }
            }
            if let f = Self.sseFrame(String(decoding: buf, as: UTF8.self)) { _ = try await onFrame(f.0, f.1) }
            return
        }
    }
}

extension ShoalComputer.Run {
    /// The run live: each step as it happens and, between them, the reply as the model writes it. Text pieces
    /// aren't stored: the whole reply still arrives as an "assistant" step. Ends when the run stops or waits for a
    /// person (an approval or a question); `refresh()` the run afterwards to read where it is.
    public func stream(after: Int = 0) -> AsyncThrowingStream<StreamEvent, Error> {
        let start = self
        return AsyncThrowingStream { continuation in
            let task = Task {
                var run = start
                do {
                    var cursor = after
                    while !Task.isCancelled {
                        var waits = false
                        try await run.computer.sse(run.runPath + "/events", after: cursor) { event, data in
                            let v = (try? JSONDecoder().decode(JSONValue.self, from: Data(data.utf8))) ?? .object([:])
                            let t = v["thread"]?.stringValue ?? ""
                            let thread = t.isEmpty ? "main" : t
                            switch event {
                            case "delta":
                                continuation.yield(.text(thread: thread, text: v["text"]?.stringValue ?? ""))
                            case "event":
                                if let n = v["seq"]?.doubleValue { cursor = Int(n) }
                                continuation.yield(.step(thread: thread, step: v))
                                // A step that waits for a person: the run waits too, and the stream would idle until they answer.
                                let kind = v["kind"]?.stringValue ?? ""
                                if (kind == "approval" || kind == "question") && Self.open(v["decision"]) && Self.open(v["answer"]) {
                                    waits = true
                                    return true
                                }
                            case "end":
                                if let n = v["next"]?.doubleValue { cursor = Int(n) }
                            default:
                                break
                            }
                            return false
                        }
                        try await run.refresh()
                        if run.finished || run.state == "approval" || run.state == "question" { break }
                        if !waits { try await Task.sleep(nanoseconds: 500_000_000) }
                    }
                    continuation.finish()
                } catch {
                    continuation.finish(throwing: error)
                }
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    static func open(_ v: JSONValue?) -> Bool {
        guard let v else { return true }
        if case .null = v { return true }
        return false
    }
}
