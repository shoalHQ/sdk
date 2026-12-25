# Shoal for Java

Give each of your AI agents its own computer. Java 17 or later, no dependencies.

```xml
<dependency>
  <groupId>com.useshoal</groupId>
  <artifactId>shoal</artifactId>
  <version>0.3.10</version>
</dependency>
```

## Start

```java
import com.useshoal.*;
import java.util.List;
import java.util.Map;

Shoal shoal = Shoal.builder().build();               // reads SHOAL_API_KEY

// The same agent id always gets the same computer.
Computer pc = shoal.computer("agent-0042", Map.of("blueprint", "bookkeeper"));

// Hand your agent the computer's MCP server.
Map<String, Object> mcp = pc.mcp();                  // { url, headers, transport }

pc.secrets().set("STRIPE_KEY", System.getenv("STRIPE_KEY"));
```

## Shoal's agent

Every computer can run an agent of its own, with your organization's model key.

```java
Agent agent = pc.agent();
agent.configure(Map.of(
    "provider", "openai",
    "model", "gpt-5",
    "instructions", "You keep the books for Acme.",
    "wake_on", List.of("mail")));

String answer = agent.ask("Summarise today's mail");

Run run = agent.run("Pay the open invoices");
pc.files().upload("uploads/receipt.png", Files.readAllBytes(Path.of("receipt.png")));  // images and other files
agent.run("What is the total?", List.of("uploads/receipt.png"));
run.waitFor();                                       // stops at "question" and "approval" too
if ("question".equals(run.state())) run.reply(null, "Tuesday");
if ("approval".equals(run.state())) run.approve();
run.follow(step -> System.out.println(step.get("kind") + ": " + step.get("text")));
run.messages().forEach(m -> System.out.println(m.get("from") + ": " + m.get("text")));  // the conversation
```

MCP servers and skills:

```java
pc.setMcpServers(List.of(Map.of(   // the computer's: code mode and the agent call them
    "name", "crm",
    "url", "https://crm.example.com/mcp",
    "headers", Map.of("Authorization", "Bearer {{secret:CRM_TOKEN}}"))));

agent.setSkills(List.of(Map.of("name", "reply-style", "content", "Answer in two lines.", "always", true)));
```

## The reply as it is written

Follow a run live: each step, and between them the reply as the model writes it. It ends when the run stops or waits for a person.

```java
run.stream(e -> {
    if (e.isText() && e.thread().equals("main")) System.out.print(e.text());
});
```

## The browser

Drive the computer's browser from your code, with the same actions Shoal's agent has: `act(action, …)` runs any of them, and the common ones have their own methods. A stopped browser starts for an action.

```java
Browser b = pc.browser();
b.navigate("https://news.ycombinator.com");
var page = b.snapshot(); // the page as text, with refs
b.click(Map.of("text", "new"));
byte[] png = b.screenshot(false);
```

## Live events

One WebSocket, kept open by the SDK: it pings, reconnects, and picks up after the last event it received.

```java
try (EventStream events = shoal.stream(new EventStream.Options().types("mail.received", "agent.*"))) {
    events.forEach(e -> System.out.println(e.get("type") + " " + e.get("data")));
}
```

`pc.stream(options)` is one computer's events.

## Callbacks

```java
Map<String, Object> event = Callbacks.verify(rawBody, request.getHeader("Shoal-Signature"), System.getenv("SHOAL_CALLBACK_SECRET"));
```

## Errors

Every error is a `ShoalException`; catch the subclass you care about: `Authentication`, `InvalidRequest`, `NotFound`,
`Conflict`, `Refused`, `NotAvailable`, `Connection`, `Signature`, `RunFailed`, `RunTimeout`. `status()`, `code()` and
`body()` carry what the API returned.

## Tests

```sh
./test.sh
```
