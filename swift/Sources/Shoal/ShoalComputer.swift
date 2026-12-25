import Foundation

/// A short-lived token for one computer, made by your backend with a server SDK's `computer_session`. Decode it
/// straight from your backend's JSON: `{ token, expires_at, agent_id, mcp_url }`.
public struct ComputerSession: Decodable, Sendable {
    public let token: String
    public let expiresAt: Date
    public let agentId: String
    public let mcpUrl: String?

    enum CodingKeys: String, CodingKey {
        case token
        case expiresAt = "expires_at"
        case agentId = "agent_id"
        case mcpUrl = "mcp_url"
    }

    public init(token: String, expiresAt: Date, agentId: String, mcpUrl: String?) {
        self.token = token
        self.expiresAt = expiresAt
        self.agentId = agentId
        self.mcpUrl = mcpUrl
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        token = try c.decode(String.self, forKey: .token)
        agentId = try c.decode(String.self, forKey: .agentId)
        mcpUrl = try c.decodeIfPresent(String.self, forKey: .mcpUrl)
        let raw = try c.decode(String.self, forKey: .expiresAt)
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        guard let d = f.date(from: raw) ?? ISO8601DateFormatter().date(from: raw) else {
            throw DecodingError.dataCorruptedError(forKey: .expiresAt, in: c, debugDescription: "expires_at isn't a date")
        }
        expiresAt = d
    }
}

/// The events meant for a person, as an app shows them. A stream link for an app carries only these.
public let appEvents = ["agent.said", "agent.question", "agent.needs_approval", "agent.answered", "agent.failed", "agent.sent"]

/// An error from Shoal: the HTTP status, Shoal's code (such as `refused` or `agent_off`) and its message.
public struct ShoalError: Error, LocalizedError, Sendable {
    public let status: Int
    public let code: String?
    public let message: String
    public var errorDescription: String? { message }
}

/// Shoal's agent on one computer, in an iOS or macOS app, with sessions your backend makes, so no API key ships in
/// the app. The agent runs on Shoal; the app follows it and answers it:
///
/// - `agent`: start runs, follow them, send messages, answer its questions and approvals.
/// - `events()`: what the person should see, live (`appEvents`).
///
/// A session doesn't open the computer's MCP server: that is for an agent loop of your own, on your server.
///
/// ```swift
/// let pc = ShoalComputer(agentId: "agent-0042") { try await myAPI.shoalSession() }
/// let answer = try await pc.agent.ask("Summarise today's mail")
/// ```
public final class ShoalComputer: @unchecked Sendable {
    public typealias SessionSource = @Sendable () async throws -> ComputerSession

    public let agentId: String
    let baseURL: String
    let session: URLSession
    private let getSession: SessionSource
    private let lock = NSLock()
    private var current: ComputerSession?
    private var renewing: Task<ComputerSession, Error>?
    var path: String { "/computers/" + (agentId.addingPercentEncoding(withAllowedCharacters: .urlPathAllowed.subtracting(CharacterSet(charactersIn: "/"))) ?? agentId) }

    /// Shoal's agent loop on this computer.
    public var agent: Agent { Agent(computer: self) }

    public init(agentId: String, baseURL: String = "https://dev.useshoal.com/api/v1", session: URLSession = .shared, getSession: @escaping SessionSource) {
        self.agentId = agentId
        self.baseURL = baseURL.hasSuffix("/") ? String(baseURL.dropLast()) : baseURL
        self.session = session
        self.getSession = getSession
    }

    /// The computer's live events, over a WebSocket kept open and reconnected.
    public func events(after: String? = nil, onConnect: (@Sendable () -> Void)? = nil) -> AsyncThrowingStream<ShoalEvent, Error> {
        ShoalEvents(session: session) { [self] from in
            var body: [String: JSONValue] = ["types": .array(appEvents.map { .string($0) })]
            if let from { body["after"] = .string(from) }
            let link = try await self.call("POST", "/stream", body: body)
            guard let url = link["url"]?.stringValue else { throw ShoalError(status: 0, code: nil, message: "No link in Shoal's answer") }
            return url
        }.events(after: after, onConnect: onConnect)
    }

    /// The computer's fields (without its long-lived keys).
    public func get() async throws -> JSONValue {
        try await call("GET", path)
    }

    func sessionNow(force: Bool = false) async throws -> ComputerSession {
        let task: Task<ComputerSession, Error> = lock.lock2 {
            if !force, let s = current, s.expiresAt.timeIntervalSinceNow > 60 {
                return Task<ComputerSession, Error> { s }
            }
            if let r = renewing { return r }
            let r = Task<ComputerSession, Error> { try await getSession() }
            renewing = r
            return r
        }
        do {
            let s = try await task.value
            lock.lock2 { current = s; renewing = nil }
            return s
        } catch {
            lock.lock2 { renewing = nil }
            throw error
        }
    }

    /// `bytes`, when given, is sent as the body in place of JSON: an upload.
    func call(_ method: String, _ p: String, query: String = "", body: [String: JSONValue]? = nil, bytes: Data? = nil) async throws -> JSONValue {
        var renewed = false
        while true {
            let s = try await sessionNow()
            guard let url = URL(string: baseURL + p + query) else { throw URLError(.badURL) }
            var req = URLRequest(url: url)
            req.httpMethod = method
            req.setValue("Bearer \(s.token)", forHTTPHeaderField: "Authorization")
            req.setValue("shoal-swift/0.3.10", forHTTPHeaderField: "User-Agent")
            if let bytes {
                req.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
                req.httpBody = bytes
            } else if let body {
                req.setValue("application/json", forHTTPHeaderField: "Content-Type")
                req.httpBody = try JSONEncoder().encode(body)
            } else if method == "POST" {
                req.setValue("application/json", forHTTPHeaderField: "Content-Type")
                req.httpBody = Data("{}".utf8)
            }
            let (data, res) = try await session.data(for: req)
            let status = (res as? HTTPURLResponse)?.statusCode ?? 0
            // A session ends early when the computer's key is rotated: get a new one and try once more.
            if status == 401 && !renewed {
                renewed = true
                _ = try await sessionNow(force: true)
                continue
            }
            let parsed = (try? JSONDecoder().decode(JSONValue.self, from: data)) ?? .object([:])
            if status >= 400 {
                throw ShoalError(status: status, code: parsed["error"]?["code"]?.stringValue,
                                 message: parsed["error"]?["message"]?.stringValue ?? "Shoal answered \(status)")
            }
            return parsed
        }
    }

    /// Upload a file for the agent, such as a photo the person took. A session writes under `uploads/` only, and
    /// can't read the computer's files.
    public var files: Files { Files(computer: self) }

    public struct Files: Sendable {
        let computer: ShoalComputer

        /// Writes `data` to `path` (under `uploads/`), up to 25 MB, then hand the path to `agent.run(_:files:)`.
        @discardableResult
        public func upload(_ path: String, data: Data) async throws -> JSONValue {
            let q = path.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed.subtracting(CharacterSet(charactersIn: "&=+?#"))) ?? path
            return try await computer.call("PUT", computer.path + "/files", query: "?path=" + q, bytes: data)
        }
    }

    /// The computer's browser: see it, and hand the person its live view, to watch the agent or take over for a login.
    public var browser: Browser { Browser(computer: self) }

    public struct Browser: Sendable {
        let computer: ShoalComputer

        /// `{state, tabs, controller ("agent" or "person"), ...}`.
        public func status() async throws -> JSONValue {
            try await computer.call("GET", computer.path + "/browser")
        }

        /// A page to open or embed in a `WKWebView` for 10 minutes: `"view"` to watch, `"control"` to take over.
        /// `{url, socket_url, token, mode, expires_at, viewport, restarted}`. A viewport (`["width": 390, "height": 844,
        /// "mobile": true]`) sets the browser's window and restarts the browser when it changes.
        public func liveView(mode: String = "view", viewport: [String: JSONValue]? = nil) async throws -> JSONValue {
            var body: [String: JSONValue] = ["mode": .string(mode)]
            if let viewport { body["viewport"] = .object(viewport) }
            return try await computer.call("POST", computer.path + "/browser/live_view", body: body)
        }

        /// The open tabs: `{tabs: [{tab, url, title}]}`. Driving the browser while in control goes through the live view page.
        public func tabs() async throws -> JSONValue {
            try await computer.call("POST", computer.path + "/browser/actions", body: ["action": .string("tabs")])
        }
    }

    /// Shoal's agent loop on one computer.
    public struct Agent: Sendable {
        let computer: ShoalComputer

        /// `{ enabled, settings, mcp_servers }`.
        public func get() async throws -> JSONValue {
            try await computer.call("GET", computer.path + "/agent")
        }

        /// Starts a run and returns at once.
        /// Starts a run and returns at once. `files` are up to 10 paths on the computer, such as a photo uploaded with
        /// `files.upload`; images go to models that can see them.
        public func run(_ input: String = "", files: [String] = [], continueFrom: String? = nil) async throws -> Run {
            var body: [String: JSONValue] = ["input": .string(input)]
            if let continueFrom { body["continue_from"] = .string(continueFrom) }
            if !files.isEmpty { body["files"] = .array(files.map(JSONValue.string)) }
            return Run(computer: computer, data: try await computer.call("POST", computer.path + "/runs", body: body))
        }

        public func run(id: String) async throws -> Run {
            Run(computer: computer, data: try await computer.call("GET", "\(computer.path)/runs/\(id)"))
        }

        /// The latest runs, newest first.
        public func runs(limit: Int = 20) async throws -> [Run] {
            guard case .array(let rows)? = try await computer.call("GET", computer.path + "/runs", query: "?limit=\(limit)")["runs"] else { return [] }
            return rows.map { Run(computer: computer, data: $0) }
        }

        /// Starts a run, waits for it and returns the answer. Throws if it fails or waits on an approval.
        public func ask(_ input: String, timeout: TimeInterval = 600) async throws -> String {
            var r = try await run(input)
            try await r.wait(timeout: timeout)
            if r.state == "approval" { throw ShoalError(status: 0, code: "approval", message: "Run \(r.id) is waiting for an approval") }
            if r.state == "question" { throw ShoalError(status: 0, code: "question", message: "Run \(r.id) asked a question and waits for the answer") }
            return r.answer ?? ""
        }
    }

    /// One run of the computer's agent.
    public struct Run: Sendable {
        let computer: ShoalComputer
        /// Every field as the API returned it.
        public private(set) var data: JSONValue

        public var id: String { data["id"]?.stringValue ?? "" }
        /// queued, running, approval, question, waiting (answered), failed or cancelled.
        public var state: String { data["state"]?.stringValue ?? "" }
        public var answer: String? { data["answer"]?.stringValue }
        public var error: String? { data["error"]?.stringValue }
        /// Steps waiting on a person: each `{ id, tool, action, args, expires_at }`.
        public var approvals: [JSONValue] { if case .array(let a)? = data["approvals"] { return a }; return [] }
        /// Questions it asked the person and waits on: each `{ id, question, choices, expires_at }`.
        public var questions: [JSONValue] { if case .array(let a)? = data["questions"] { return a }; return [] }
        /// True once the run has stopped. "waiting" means it answered and can be continued.
        public var finished: Bool { ["waiting", "done", "failed", "cancelled"].contains(state) }
        var runPath: String { "\(computer.path)/runs/\(id)" }

        public mutating func refresh() async throws {
            data = try await computer.call("GET", runPath)
        }

        /// Waits until the run stops, or stops for a person (an approval or a question). Throws if it failed or was cancelled.
        public mutating func wait(timeout: TimeInterval = 600, poll: TimeInterval = 2) async throws {
            let deadline = Date().addingTimeInterval(timeout)
            while !finished && state != "approval" && state != "question" {
                if Date() > deadline { throw ShoalError(status: 0, code: "timeout", message: "Run \(id) was still \(state) when the wait ended") }
                try await Task.sleep(nanoseconds: UInt64(poll * 1_000_000_000))
                try await refresh()
            }
            if state == "failed" || state == "cancelled" {
                throw ShoalError(status: 0, code: state, message: "Run \(id) \(state)" + (error.map { ": \($0)" } ?? ""))
            }
        }

        /// One page of steps after a cursor, waiting up to `wait` seconds (at most 25) for new ones: `{ events, next }`.
        public func steps(after: Int = 0, wait: Int = 0) async throws -> JSONValue {
            try await computer.call("GET", runPath + "/events", query: "?after=\(after)&wait=\(wait)")
        }

        /// This run as a conversation, oldest first: what a person should see. Notes to the agent, its helpers and its
        /// tool calls are left out.
        public func messages() async throws -> [ConversationMessage] {
            let v = try await computer.call("GET", runPath + "/messages")
            return ConversationMessage.list(v["messages"])
        }

        /// This run and the runs it carries on from (`continued_from`), oldest first, as one conversation.
        public func conversation() async throws -> Conversation {
            let v = try await computer.call("GET", runPath + "/conversation")
            let runs: [JSONValue]
            if case .array(let a)? = v["runs"] { runs = a } else { runs = [] }
            var more = false
            if case .bool(let b)? = v["more"] { more = b }
            return Conversation(runs: runs, messages: ConversationMessage.list(v["messages"]), more: more)
        }

        /// Sends the running agent a message; it reads it at its next step.
        public mutating func message(_ text: String = "", files: [String] = []) async throws {
            var body: [String: JSONValue] = ["input": .string(text)]
            if !files.isEmpty { body["files"] = .array(files.map(JSONValue.string)) }
            data = try await computer.call("POST", runPath + "/messages", body: body)
        }

        public mutating func cancel() async throws {
            data = try await computer.call("POST", runPath + "/cancel")
        }

        /// Answers a question it asked (agent.question): by id, or the only one waiting when `question` is nil. When
        /// it gave choices, the answer must be one of them. The run carries on from where it waited.
        public mutating func reply(_ question: String?, _ answer: String) async throws {
            guard let id = question ?? (questions.count == 1 ? questions[0]["id"]?.stringValue : nil) else {
                throw ShoalError(status: 0, code: "invalid_request", message: "Run \(self.id) has \(questions.count) questions waiting; pass the id of one.")
            }
            data = try await computer.call("POST", "\(runPath)/questions/\(id)", body: ["answer": .string(answer)])
        }

        /// Approves a waiting step: by id, or the only one waiting when `approval` is nil.
        public mutating func approve(_ approval: String? = nil, reason: String? = nil) async throws {
            try await decide("approve", approval, reason)
        }

        public mutating func deny(_ approval: String? = nil, reason: String? = nil) async throws {
            try await decide("deny", approval, reason)
        }

        private mutating func decide(_ decision: String, _ approval: String?, _ reason: String?) async throws {
            guard let id = approval ?? (approvals.count == 1 ? approvals[0]["id"]?.stringValue : nil) else {
                throw ShoalError(status: 0, code: "invalid_request", message: "Run \(self.id) has \(approvals.count) approvals waiting; pass the id of one.")
            }
            var body: [String: JSONValue] = ["decision": .string(decision)]
            if let reason { body["reason"] = .string(reason) }
            data = try await computer.call("POST", "\(runPath)/approvals/\(id)", body: body)
        }

        /// Starts a new run that carries on from this one's conversation.
        public func followUp(_ text: String = "", files: [String] = []) async throws -> Run {
            try await computer.agent.run(text, files: files, continueFrom: id)
        }
    }
}

extension NSLock {
    /// `withLock` needs iOS 16; this works on every platform the package supports.
    func lock2<T>(_ body: () throws -> T) rethrows -> T {
        lock()
        defer { unlock() }
        return try body()
    }
}


/// One entry of a run shown as a conversation. `from` is "person", "agent" or "shoal"; `type` is "message", "question",
/// "approval" or "status"; `text` is always set.
public struct ConversationMessage: Sendable, Identifiable, Equatable {
    public let id: String
    public let run: String
    public let seq: Int
    public let at: String?
    public let from: String
    public let type: String
    public let text: String
    public let question: Question?
    public let approval: Approval?
    /// On a person's message: the paths of the files it handed the agent, such as a photo.
    public let files: [String]

    /// A question it asked: `state` is "waiting", "answered" or "expired".
    public struct Question: Sendable, Equatable {
        public let id: String
        public let choices: [String]?
        public let state: String
        public let answer: String?
    }

    /// A step it asked to take: `state` is "waiting", "approved", "denied" or "expired".
    public struct Approval: Sendable, Equatable {
        public let id: String
        public let tool: String?
        public let action: String?
        public let state: String
    }

    init?(_ v: JSONValue) {
        guard let id = v["id"]?.stringValue else { return nil }
        self.id = id
        run = v["run"]?.stringValue ?? ""
        seq = Int(v["seq"]?.doubleValue ?? 0)
        at = v["at"]?.stringValue
        from = v["from"]?.stringValue ?? ""
        type = v["type"]?.stringValue ?? ""
        text = v["text"]?.stringValue ?? ""
        if let q = v["question"], let qid = q["id"]?.stringValue {
            var choices: [String]?
            if case .array(let a)? = q["choices"] { choices = a.compactMap(\.stringValue) }
            question = Question(id: qid, choices: choices, state: q["state"]?.stringValue ?? "", answer: q["answer"]?.stringValue)
        } else {
            question = nil
        }
        if let a = v["approval"], let aid = a["id"]?.stringValue {
            approval = Approval(id: aid, tool: a["tool"]?.stringValue, action: a["action"]?.stringValue, state: a["state"]?.stringValue ?? "")
        } else {
            approval = nil
        }
        if case .array(let a)? = v["files"] { files = a.compactMap(\.stringValue) } else { files = [] }
    }

    static func list(_ v: JSONValue?) -> [ConversationMessage] {
        guard case .array(let a)? = v else { return [] }
        return a.compactMap(ConversationMessage.init)
    }
}

/// A run and the runs it carries on from, oldest first. `more` is true when earlier runs were left out.
public struct Conversation: Sendable {
    public let runs: [JSONValue]
    public let messages: [ConversationMessage]
    public let more: Bool
}
