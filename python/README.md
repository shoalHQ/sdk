# Shoal for Python

Give each of your AI agents its own computer.

```shell
pip install useshoal
```

```python
from shoal import Shoal

async with Shoal() as shoal:          # reads SHOAL_API_KEY
    pc = await shoal.computer("agent-0042", blueprint="bookkeeper")
    await pc.secrets.set("QUICKBOOKS_TOKEN", token)
    print(pc.status, pc.agent_id)
```

Let Shoal run the agent on the computer, with your model key:

```python
await pc.agent.configure(provider="openai", model="gpt-5", wake_on=["mail"])
await pc.mcp_servers.set([{"name": "crm", "url": "https://crm.example.com/mcp",
                                 "headers": {"Authorization": "Bearer {{secret:CRM_KEY}}"}}])
await pc.agent.skills.set([{"name": "reply-style", "content": "Sign every reply as Acme Support.", "always": True}])

run = await pc.agent.run("File the receipts that arrived today")
async for step in run.events():       # optional: watch it work
    print(step["kind"], step.get("text", ""))
print((await run.wait()).answer)

await pc.files.upload("uploads/receipt.png", open("receipt.png", "rb").read())   # images and other files
run = await pc.agent.run("What is the total?", files=["uploads/receipt.png"])
for m in await run.messages():       # the conversation: what a person should see
    print(m["from"], m["text"])

print(await pc.agent.ask("How many receipts are filed?"))   # run and wait in one call
```

Check callbacks before trusting them:

```python
from shoal import verify_callback, SignatureError

event = verify_callback(raw_body, request.headers["shoal-signature"], os.environ["SHOAL_CALLBACK_SECRET"])
```

Docs: https://dev.useshoal.com/docs/sdk-python

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```python
run = await pc.agent.run("Summarise this week's mail")
async for e in run.stream():
    if e.type == "text" and e.thread == "main":
        print(e.text, end="", flush=True)
print(run.state)  # refreshed when the stream ends
```

## The browser

Drive the computer's browser from your code, with the same actions Shoal's agent has: `act(action, …)` runs any of them, and the common ones have their own methods. A stopped browser starts for an action.

```python
await pc.browser.goto("https://news.ycombinator.com")
page = await pc.browser.snapshot()          # the page as text, with refs
await pc.browser.click(text="new")
png = await pc.browser.screenshot()
link = await pc.browser.live_view("view")   # for a person to watch
```

## Live events

One WebSocket, kept open by the SDK: it pings, reconnects, and picks up after the last event it received.

```python
async with shoal.stream(types=["mail.received", "agent.*"]) as events:
    async for event in events:
        print(event["type"], event["agent_id"], event["data"])
```

`pc.stream()` is one computer's events. `on_connect=` runs each time the connection is made.
