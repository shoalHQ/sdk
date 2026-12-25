# Shoal for Rust

Give each of your AI agents its own computer. Async, on Tokio.

```toml
[dependencies]
useshoal = "0.3"
tokio = { version = "1", features = ["full"] }
serde_json = "1"
```

The crate is imported as `shoal`.

## Start

```rust
use serde_json::json;

let shoal = shoal::Shoal::new()?;                     // reads SHOAL_API_KEY

// The same agent id always gets the same computer.
let pc = shoal.computer("agent-0042", json!({ "blueprint": "bookkeeper" })).await?;

// Hand your agent the computer's MCP server.
let mcp = pc.mcp()?;                                  // { url, headers, transport }

pc.secrets().set("STRIPE_KEY", &std::env::var("STRIPE_KEY")?, "value").await?;
```

## Shoal's agent

Every computer can run an agent of its own, with your organization's model key.

```rust
let agent = pc.agent();
agent.configure(json!({ "provider": "openai", "model": "gpt-5", "wake_on": ["mail"] })).await?;

let answer = agent.ask("Summarise today's mail").await?;

let mut run = agent.run("Pay the open invoices").await?;
pc.files().upload("uploads/receipt.png", std::fs::read("receipt.png")?).await?;   // images and other files
agent.run_with("What is the total?", &["uploads/receipt.png"]).await?;
run.wait(Duration::from_secs(600), Duration::from_secs(2)).await?;   // stops at "question" and "approval" too
let messages = run.messages().await?;   // the conversation: what a person should see
if run.state() == "question" {
    run.reply(None, "Tuesday").await?;
}
if run.state() == "approval" {
    run.approve(None, None).await?;
}
```

MCP servers belong to the computer (`pc.set_mcp_servers(json!([...]))`, which code mode and the agent both call); skills to the agent (`agent.set_skills(json!([...]))`). Header values may
use `{{secret:NAME}}`.

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```rust
let mut s = run.stream(0);
while let Some(e) = s.next().await? {
    if let shoal::StreamEvent::Text { thread, text } = e {
        if thread == "main" { print!("{text}"); }
    }
}
```

## The browser

Drive the computer's browser from your code, with the same actions Shoal's agent has: `act(action, …)` runs any of them, and the common ones have their own methods. A stopped browser starts for an action.

```rust
let b = pc.browser();
b.goto("https://news.ycombinator.com").await?;
let page = b.snapshot().await?; // the page as text, with refs
b.click(json!({"text": "new"})).await?;
let png = b.screenshot(false).await?;
```

## Live events

One WebSocket, kept open by the SDK: it pings, reconnects, and picks up after the last event it received.

```rust
let mut events = shoal.stream(shoal::StreamOptions {
    types: Some(vec!["mail.received".into(), "agent.*".into()]),
    ..Default::default()
});
while let Some(event) = events.next().await? {
    println!("{} {}", event.kind, event.data);
}
```

`pc.stream(options)` is one computer's events.

## Callbacks

```rust
let event = shoal::verify_callback(&raw_body, signature_header, &secret, Duration::from_secs(300))?;
```

## Errors

Every call returns `shoal::Result`. `Error.kind` is one of `Authentication`, `InvalidRequest`, `NotFound`,
`Conflict`, `Refused`, `NotAvailable`, `Connection`, `Signature`, `RunFailed`, `RunTimeout`, `Api`; `status`, `code`
and `body` carry what the API returned.

## Tests

```sh
cargo test
```
