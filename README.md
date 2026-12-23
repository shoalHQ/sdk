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

The mobile SDKs (Android, iOS, React Native) carry live events into apps. **Apps never hold a key.** The mobile SDKs open live-event links your backend makes with `stream_link` /
`streamLink`. Each link lasts a minute and carries only what your backend allowed, such as one agent's events.

## A first computer

```python
from shoal import Shoal

async with Shoal() as shoal:
    pc = await shoal.computer("agent-0042")
    await pc.agent.configure(provider="openai", model="gpt-5")
    print(await pc.agent.ask("What's on this computer?"))
```

The other languages read the same way; each folder's README has the details.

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
