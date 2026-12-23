import Foundation

/// One event: `{ id, type, org, agent_id, created_at, data }`, the same body your server gets as a callback, so the
/// app can drop one it already showed from a push. An agent run's steps are `agent.event`.
public struct ShoalEvent: Decodable, Sendable, Identifiable, Equatable {
    public let id: String
    public let type: String
    /// The organization's slug.
    public let org: String?
    public let agentId: String?
    public let createdAt: String
    public let data: JSONValue

    enum CodingKeys: String, CodingKey {
        case id, type, org, data
        case agentId = "agent_id"
        case createdAt = "created_at"
    }
}

/// Shoal's live events in an iOS or macOS app, from links your backend makes, so no API key ships in the app.
///
/// The stream keeps one WebSocket open, pings it, and on a drop asks for a new link and picks up after the last
/// event, so nothing is missed and nothing comes twice.
///
/// ```swift
/// let shoal = ShoalEvents { after in try await myAPI.shoalLink(after: after).url }
/// for try await event in shoal.events() {
///     print(event.type, event.data)
/// }
/// ```
public final class ShoalEvents: @unchecked Sendable {
    /// Asks your backend for a connect link (made there with the server SDK's `stream_link`), passing on the last
    /// event id to pick up after. Return the link's `url`.
    public typealias LinkSource = @Sendable (_ after: String?) async throws -> String

    static let pingEvery: UInt64 = 30_000_000_000 // the server answers the text "ping" with "pong"
    static let idleLimit: UInt64 = 75_000_000_000 // no message for this long: the connection is gone
    static let seenMax = 1000 // a reconnect replays from the last event, so a few can come twice

    private let getLink: LinkSource
    private let session: URLSession
    private let lock = NSLock()
    private var seen = Set<String>()
    private var order: [String] = []
    private var _lastEventId: String?

    /// The id of the last event received.
    public var lastEventId: String? { locked { _lastEventId } }

    // NSLock.withLock needs iOS 16; this works on every platform the package supports.
    private func locked<T>(_ body: () -> T) -> T {
        lock.lock()
        defer { lock.unlock() }
        return body()
    }

    public init(session: URLSession = .shared, getLink: @escaping LinkSource) {
        self.session = session
        self.getLink = getLink
    }

    /// The events, for as long as the sequence is iterated. Starts after `after` when given, else from now.
    /// `onConnect` is called each time the connection is made, the first time and after a reconnect.
    public func events(after: String? = nil, onConnect: (@Sendable () -> Void)? = nil) -> AsyncThrowingStream<ShoalEvent, Error> {
        if let after { locked { _lastEventId = after } }
        return AsyncThrowingStream { continuation in
            let task = Task {
                var backoff: UInt64 = 500_000_000
                func pause() async {
                    try? await Task.sleep(nanoseconds: UInt64(Double(backoff) * (0.5 + Double.random(in: 0..<0.5))))
                    backoff = min(backoff * 2, 30_000_000_000)
                }
                while !Task.isCancelled {
                    let url: URL
                    do {
                        let raw = try await getLink(lastEventId)
                        guard let u = URL(string: Self.withAfter(raw, lastEventId)) else { throw URLError(.badURL) }
                        url = u
                    } catch is CancellationError {
                        break
                    } catch {
                        await pause()
                        continue
                    }
                    let ws = session.webSocketTask(with: url)
                    ws.resume()
                    let pinger = Task {
                        while !Task.isCancelled {
                            try? await Task.sleep(nanoseconds: Self.pingEvery)
                            try? await ws.send(.string("ping"))
                        }
                    }
                    defer {
                        pinger.cancel()
                        ws.cancel(with: .normalClosure, reason: nil)
                    }
                    while !Task.isCancelled {
                        guard let text = await Self.receive(ws) else { break } // closed, failed, or silent
                        if text == "pong" { continue }
                        guard let m = try? JSONDecoder().decode(Frame.self, from: Data(text.utf8)) else { continue }
                        if m.op == "hello" {
                            backoff = 500_000_000
                            onConnect?()
                        } else if m.op == "event", let e = m.event, remember(e.id) {
                            locked { _lastEventId = e.id }
                            continuation.yield(e)
                        }
                    }
                    if Task.isCancelled { break }
                    await pause()
                }
                continuation.finish()
            }
            continuation.onTermination = { _ in task.cancel() }
        }
    }

    private struct Frame: Decodable {
        let op: String
        let event: ShoalEvent?
    }

    /// The next text message, or nil when the connection ended or stayed silent past the limit.
    private static func receive(_ ws: URLSessionWebSocketTask) async -> String? {
        await withTaskGroup(of: String?.self) { group in
            group.addTask {
                switch try? await ws.receive() {
                case .string(let s)?: return s
                case .data(let d)?: return String(data: d, encoding: .utf8) ?? ""
                default: return nil
                }
            }
            group.addTask {
                try? await Task.sleep(nanoseconds: ShoalEvents.idleLimit)
                return nil
            }
            let first = await group.next() ?? nil
            group.cancelAll()
            return first
        }
    }

    private func remember(_ id: String) -> Bool {
        locked {
            guard seen.insert(id).inserted else { return false }
            order.append(id)
            if order.count > Self.seenMax { seen.remove(order.removeFirst()) }
            return true
        }
    }

    /// A link from a backend may not carry where to pick up: add it (the server checks it against the link's scope).
    static func withAfter(_ url: String, _ after: String?) -> String {
        guard let after, !url.contains("?after="), !url.contains("&after=") else { return url }
        let encoded = after.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed) ?? after
        return url + (url.contains("?") ? "&" : "?") + "after=" + encoded
    }
}

#if canImport(Combine)
import Combine

/// Live events for SwiftUI: the latest events and whether the stream is connected.
///
/// ```swift
/// @StateObject var live = ShoalEventsModel { after in try await myAPI.shoalLink(after: after).url }
/// List(live.events) { Text($0.type) }.task { await live.run() }
/// ```
@MainActor
public final class ShoalEventsModel: ObservableObject {
    @Published public private(set) var events: [ShoalEvent] = []
    @Published public private(set) var connected = false
    @Published public private(set) var error: Error?
    private let source: ShoalEvents
    private let keep: Int

    public init(keep: Int = 100, session: URLSession = .shared, getLink: @escaping ShoalEvents.LinkSource) {
        self.keep = keep
        self.source = ShoalEvents(session: session, getLink: getLink)
    }

    /// Reads the stream until the calling task is cancelled (`.task { await model.run() }` does that for you).
    public func run() async {
        do {
            for try await e in source.events(onConnect: { [weak self] in Task { @MainActor in self?.connected = true } }) {
                events.append(e)
                if events.count > keep { events.removeFirst(events.count - keep) }
            }
        } catch {
            self.error = error
        }
        connected = false
    }
}
#endif
