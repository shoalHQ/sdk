# Shoal SDKs

Give each of your AI agents its own computer. These are the official clients for the
[Shoal API](https://dev.useshoal.com/docs), one folder per language.

| Language | Folder | Install |
|---|---|---|
| Python 3.9+ | [`python`](python) | `pip install useshoal` |
| TypeScript / JavaScript (Node 18+) | [`typescript`](typescript) | `npm install @useshoal/sdk` |
| Go 1.21+ | [`go`](go) | `go get github.com/shoalHQ/sdk/go` |
| Ruby 3.0+ | [`ruby`](ruby) | `gem install useshoal` |
| Java 17+ | [`java`](java) | Maven `com.useshoal:shoal` |
| PHP 8.1+ | [`php`](php) | `composer require useshoal/shoal` |
| Rust 1.75+ | [`rust`](rust) | `cargo add useshoal` |
| Android (Kotlin) | [`android`](android) | `com.useshoal:shoal-android` |
| iOS / macOS (Swift) | [`swift`](swift) | Swift Package Manager |
| React Native / Expo | [`react-native`](react-native) | `npm install @useshoal/react-native @useshoal/sdk` |

Every server SDK (Python, TypeScript, Go, Ruby, Java, PHP, Rust) covers the same API:

- **Computers**: get or create one per agent id, change it, upgrade it, delete it, and hand your agent its MCP server.
- **Secrets**: for one computer or the whole organization. Values go in and never come back.
- **Shoal's agent**: turn it on with your model, give it MCP servers and skills, start runs, wait for the answer,
  follow each step, answer approvals and carry a conversation on.
- **Live events**: one WebSocket the SDK keeps open, with pings, reconnects and catch-up, so nothing is missed.
- **Blueprints, events, usage and invoices.**
- **Callbacks**: check the `Shoal-Signature` header before you trust a call.

Each server SDK reads your key from `SHOAL_API_KEY`. Create one in the dashboard under Settings → API keys.

## Two ways to use a computer

A computer can be used **directly as an MCP server** (give your own agent `pc.mcp()`), or through **Shoal's agent
loop** on it (`pc.agent`: runs, steps, messages, approvals). Every server SDK does both.

Only Shoal's agent needs a connection to your app: an agent loop of your own already talks to your app itself. When
Shoal runs the agent, the app follows it and answers it. It sees `agent.said`, `agent.question`,
`agent.needs_approval`, `agent.sent`, then `agent.answered` or `agent.failed`, never the agent's tool calls.

**Apps never hold a key.** Your backend gives the app a one-minute `stream_link` / `streamLink` to watch, and passes
the person's answers on with `run.reply()` and `run.approve()`. For an app that answers the agent itself, a
`computer_session` / `computerSession` is a token for one computer, for up to a day: its agent's runs, questions,
approvals and events, and nothing else.

## A first computer

```python
from shoal import Shoal

async with Shoal() as shoal:
    pc = await shoal.computer("agent-0042")
    await pc.agent.configure(provider="openai", model="gpt-5")
    print(await pc.agent.ask("What's on this computer?"))
```

The other languages read the same way; each folder's README has the details.

## Callbacks or the live stream

The same events reach you two ways, in the same body (`id`, `type`, `org`, `agent_id`, `created_at`, `data`):

- **Callbacks** for a server with a public URL: Shoal POSTs each event, signed, and retries for two days. Good for
  push notifications and jobs, since nothing has to stay connected.
- **The live stream** for anything without a public address (a mobile app, a laptop, a server behind NAT): one
  WebSocket the SDK keeps open, catching up after a drop.

A common setup uses both: the app watches its agent live, and your server sends a push from the callback when the
app is closed. The event `id` is the same on both, so the app can skip one it already showed.

## Tests

Each folder runs its tests with its own toolchain and no network. `testserver/` is a stand-in server the
live-event tests run against (`python3 testserver/drive.py <client>`, needs `pip install websockets`):

```sh
cd python && pip install -e '.[dev]' && pytest
cd typescript && npm ci && npm test
cd go && go test ./...
cd ruby && ruby -Ilib -Itest test/test_shoal.rb
cd java && ./test.sh
cd php && php tests/run.php
cd rust && cargo test
cd react-native && npm install --legacy-peer-deps && npm test
cd android && gradle test
swift test   # the Swift package, from the root
```

## License

MIT
