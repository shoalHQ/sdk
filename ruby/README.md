# Shoal for Ruby

Give each of your AI agents its own computer.

```shell
gem install useshoal
```

```ruby
require "shoal"

shoal = Shoal::Client.new                    # reads SHOAL_API_KEY
pc = shoal.computer("agent-0042", blueprint: "bookkeeper")
pc.secrets.set("QUICKBOOKS_TOKEN", token)
server = pc.mcp                              # { url:, headers: } for your MCP client
```

Let Shoal run the agent on the computer, with your model key:

```ruby
agent = pc.agent
agent.configure(provider: "openai", model: "gpt-5", wake_on: ["mail"])
pc.set_mcp_servers([{ name: "crm", url: "https://crm.example.com/mcp",
                      headers: { "Authorization" => "Bearer {{secret:CRM_KEY}}" } }])
agent.set_skills([{ name: "reply-style", content: "Sign replies as Acme Support.", always: true }])

run = agent.run("File the receipts that arrived today")
run.events { |step| puts "#{step["kind"]} #{step["text"]}" }   # optional: watch it work
puts run.wait.answer
pc.files.upload("uploads/receipt.png", File.binread("receipt.png"))           # images and other files
agent.run("What is the total?", files: ["uploads/receipt.png"])
run.messages.each { |m| puts "#{m["from"]}: #{m["text"]}" }       # the conversation: what a person should see

puts agent.ask("How many receipts are filed?")                 # run and wait in one call
```

Check callbacks before trusting them:

```ruby
event = Shoal.verify_callback(request.raw_post, request.headers["Shoal-Signature"], ENV["SHOAL_CALLBACK_SECRET"])
```

Every failure is a `Shoal::Error` with `status`, `code` and `message`: `AuthenticationError`, `InvalidRequestError`,
`NotFoundError`, `ConflictError`, `RefusedError`, `NotAvailableError`, `ConnectionError`, `SignatureError`, and from
`run.wait`, `RunFailedError` and `RunTimeoutError`.

Standard library only. Ruby 3.0 or later.

Docs: https://dev.useshoal.com/docs

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```ruby
run.stream { |e| print e.text if e.type == "text" && e.thread == "main" }
```

## The browser

Drive the computer's browser from your code, with the same actions Shoal's agent has: `act(action, …)` runs any of them, and the common ones have their own methods. A stopped browser starts for an action.

```ruby
pc.browser.goto("https://news.ycombinator.com")
page = pc.browser.snapshot # the page as text, with refs
pc.browser.click(text: "new")
png = pc.browser.screenshot
```

## Live events

One WebSocket, kept open by the SDK: it pings, reconnects, and picks up after the last event it received.

```ruby
shoal.stream(types: ["mail.received", "agent.*"]) do |event|
  puts "#{event['type']} #{event['data']}"
end
```

`pc.stream` is one computer's events; call `close` on the stream to stop.
