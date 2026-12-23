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

/// An error from Shoal: the HTTP status, Shoal's code (such as `refused` or `agent_off`) and its message.
public struct ShoalError: Error, LocalizedError, Sendable {
    public let status: Int
    public let code: String?
    public let message: String
    public var errorDescription: String? { message }
}

/// The computer's MCP server for an agent of your own. The header carries the current session.
public struct McpConfig: Sendable {
    public let url: URL
    public let headers: [String: String]
}

/// One computer in an iOS or macOS app, with sessions your backend makes, so no API key ships in the app. It can
/// use the computer two ways, and see what happens on it:
///
/// - `agent`: Shoal's agent loop on the computer: run, ask, follow steps, send messages, answer approvals.
/// - `mcp()`: the computer's MCP server, for an agent of your own.
/// - `events()`: the computer's live events.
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

    /// The computer's MCP server, with the current session. Call again when the session nears its end.
    public func mcp() async throws -> McpConfig {
        let s = try await sessionNow()
        let url = URL(string: s.mcpUrl ?? "\(baseURL)\(path)/mcp")!
        return McpConfig(url: url, headers: ["Authorization": "Bearer \(s.token)"])
    }

    /// The computer's live events, over a WebSocket kept open and reconnected.
    public func events(after: String? = nil, onConnect: (@Sendable () -> Void)? = nil) -> AsyncThrowingStream<ShoalEvent, Error> {
        ShoalEvents(session: session) { [self] from in
            let link = try await self.call("POST", "/stream", body: from.map { ["after": .string($0)] } ?? [:])
            guard let url = link["url"]?.stringValue else { throw ShoalError(status: 0, code: nil, message: "No link in Shoal's answer") }
            return url
        }.events(after: after, onConnect: onConnect)
    }

    /// The computer's fields (without its long-lived keys).
    public func get() async throws -> JSONValue {
        try await call("GET", path)
    }

    private func sessionNow(force: Bool = false) async throws -> ComputerSession {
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

    func call(_ method: String, _ p: String, query: String = "", body: [String: JSONValue]? = nil) async throws -> JSONValue {
        var renewed = false
        while true {
            let s = try await sessionNow()
            guard let url = URL(string: baseURL + p + query) else { throw URLError(.badURL) }
            var req = URLRequest(url: url)
            req.httpMethod = method
            req.setValue("Bearer \(s.token)", forHTTPHeaderField: "Authorization")
            req.setValue("shoal-swift/0.3.0", forHTTPHeaderField: "User-Agent")
            if let body {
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

    /// Shoal's agent loop on one computer.
    public struct Agent: Sendable {
        let computer: ShoalComputer

        /// `{ enabled, settings, mcp_servers }`.
        public func get() async throws -> JSONValue {
            try await computer.call("GET", computer.path + "/agent")
        }

        /// Starts a run and returns at once.
        public func run(_ input: String, continueFrom: String? = nil) async throws -> Run {
            var body: [String: JSONValue] = ["input": .string(input)]
            if let continueFrom { body["continue_from"] = .string(continueFrom) }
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
            return r.answer ?? ""
        }
    }

    /// One run of the computer's agent.
    public struct Run: Sendable {
        let computer: ShoalComputer
        /// Every field as the API returned it.
        public private(set) var data: JSONValue

        public var id: String { data["id"]?.stringValue ?? "" }
        /// queued, running, approval, waiting (answered), failed or cancelled.
        public var state: String { data["state"]?.stringValue ?? "" }
        public var answer: String? { data["answer"]?.stringValue }
        public var error: String? { data["error"]?.stringValue }
        /// Steps waiting on a person: each `{ id, tool, action, args, expires_at }`.
        public var approvals: [JSONValue] { if case .array(let a)? = data["approvals"] { return a }; return [] }
        /// True once the run has stopped. "waiting" means it answered and can be continued.
        public var finished: Bool { ["waiting", "done", "failed", "cancelled"].contains(state) }
        var runPath: String { "\(computer.path)/runs/\(id)" }

        public mutating func refresh() async throws {
            data = try await computer.call("GET", runPath)
        }

        /// Waits until the run stops, or stops for an approval. Throws if it failed or was cancelled.
        public mutating func wait(timeout: TimeInterval = 600, poll: TimeInterval = 2) async throws {
            let deadline = Date().addingTimeInterval(timeout)
            while !finished && state != "approval" {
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

        /// Sends the running agent a message; it reads it at its next step.
        public mutating func message(_ text: String) async throws {
            data = try await computer.call("POST", runPath + "/messages", body: ["input": .string(text)])
        }

        public mutating func cancel() async throws {
            data = try await computer.call("POST", runPath + "/cancel")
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
        public func followUp(_ text: String) async throws -> Run {
            try await computer.agent.run(text, continueFrom: id)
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
