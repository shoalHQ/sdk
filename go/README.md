# Shoal for Go

Give each of your AI agents its own computer.

```shell
go get github.com/shoalHQ/sdk/go
```

```go
import shoal "github.com/shoalHQ/sdk/go"

client, err := shoal.New() // reads SHOAL_API_KEY
pc, err := client.Computer(ctx, "agent-0042", &shoal.ComputerOptions{Blueprint: "bookkeeper"})
_, err = pc.Secrets().Set(ctx, "QUICKBOOKS_TOKEN", token, "")
server, err := pc.MCP() // URL and headers for your MCP client
```

Let Shoal run the agent on the computer, with your model key:

```go
agent := pc.Agent()
_, err = agent.Configure(ctx, shoal.AgentSettings{Provider: "openai", Model: "gpt-5", WakeOn: []string{"mail"}})
// MCP servers belong to the computer: code mode and the agent both call them.
_, err = pc.SetMCPServers(ctx, []shoal.RemoteMCPServer{{
	Name: "crm", URL: "https://crm.example.com/mcp",
	Headers: map[string]string{"Authorization": "Bearer {{secret:CRM_KEY}}"},
}})
_, err = agent.SetSkills(ctx, []shoal.Skill{{Name: "reply-style", Content: "Sign replies as Acme Support.", Always: true}})

run, err := agent.Run(ctx, "File the receipts that arrived today", "")
err = run.Follow(ctx, func(step shoal.RunEvent) error { fmt.Println(step["kind"], step["text"]); return nil })
err = run.Wait(ctx, 2*time.Second)
fmt.Println(run.Text())
_, err = pc.Files().Upload(ctx, "uploads/receipt.png", png) // images and other files
run, err = agent.RunWith(ctx, shoal.RunInput{Input: "What is the total?", Files: []string{"uploads/receipt.png"}})
msgs, err := run.Messages(ctx) // the conversation: what a person should see

answer, err := agent.Ask(ctx, "How many receipts are filed?") // run and wait in one call
```

Check callbacks before trusting them:

```go
event, err := shoal.VerifyCallback(body, r.Header.Get("Shoal-Signature"), os.Getenv("SHOAL_CALLBACK_SECRET"), 0)
```

Errors are `*shoal.Error` with `Status`, `Code` and `Message`; test them with `errors.Is(err, shoal.ErrNotFound)` and the
other sentinels. A failed or cancelled run makes `Wait` return a `*shoal.RunFailedError`.

No dependencies beyond the standard library. Go 1.21 or later.

Docs: https://dev.useshoal.com/docs

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```go
err = run.Stream(ctx, 0, func(e shoal.StreamEvent) error {
	if e.Type == "text" && e.Thread == "main" {
		fmt.Print(e.Text)
	}
	return nil
})
```

## The browser

Drive the computer's browser from your code, with the same actions Shoal's agent has: `act(action, …)` runs any of them, and the common ones have their own methods. A stopped browser starts for an action.

```go
b := pc.Browser()
_, err = b.Goto(ctx, "https://news.ycombinator.com")
page, err := b.Snapshot(ctx) // the page as text, with refs
_, err = b.Click(ctx, map[string]any{"text": "new"})
png, err := b.Screenshot(ctx, false)
```

## Live events

One WebSocket, kept open by the SDK: it pings, reconnects, and picks up after the last event it received.

```go
s := client.Stream(ctx, shoal.StreamOptions{Types: []string{"mail.received", "agent.*"}})
defer s.Close()
for s.Next() {
	e := s.Event()
	fmt.Println(e.Type, e.Data)
}
if err := s.Err(); err != nil {
	log.Fatal(err)
}
```

`pc.Stream(ctx, opts)` is one computer's events.
