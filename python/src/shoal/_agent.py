from __future__ import annotations

import asyncio
import json
import time
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, AsyncIterator, Dict, List, Literal, Optional, TypedDict
from urllib.parse import quote

from ._errors import ShoalError

if TYPE_CHECKING:  # pragma: no cover
    from ._client import _Transport

__all__ = ["Agent", "AgentSettings", "Run", "StreamEvent", "Approval", "RemoteMCPServer", "Skill", "RunFailedError", "RunTimeoutError"]

#: A run in one of these states has stopped: "waiting" means it answered and can be continued.
FINISHED = frozenset({"waiting", "done", "failed", "cancelled"})


class Skill(TypedDict, total=False):
    name: str  # a–z, 0–9 and -
    description: str  # when to use it; the agent picks a skill by this line
    content: str  # the instructions
    enabled: bool  # default True
    always: bool  # True: in every run; False (default): read when a task needs it


class RemoteMCPServer(TypedDict, total=False):
    name: str  # what the agent sees its tools under: a–z, 0–9 and _
    url: str  # https, Streamable HTTP
    headers: Dict[str, str]  # values may use {{secret:NAME}}
    tools: List[str]  # only these tools; empty means all
    # Read back only:
    status: str  # Ready, Unchecked, Unreachable, Unauthorized or Incompatible
    detail: str
    tools_found: List[str]


class AgentSettings(TypedDict, total=False):
    provider: str  # openai, google, ...: the organization needs a model key for it
    model: str
    instructions: str
    effort: Literal["low", "medium", "high"]
    limits: Dict[str, int]  # model_calls, work_secs, input_tokens, output_tokens, per run
    wake_on: List[Literal["mail", "request"]]
    schedules: List[Dict[str, str]]  # {name, cron (UTC), input}
    ask_before: List[str]  # actions a person approves first, such as "browser"
    approval_timeout_secs: int
    helpers: Dict[str, Any]  # {enabled, max_live, background, model, types: [{name, description, instructions, max_steps}]}
    skills: List[Skill]


@dataclass
class StreamEvent:
    """
    One piece of a live run. type "text": a piece of the reply as the model writes it (text, thread). type "step": a
    whole step, as events() gives it (step). The main agent's thread is "main"; a helper's is its id.
    """

    type: Literal["text", "step"]
    thread: str = "main"
    text: str = ""
    step: Optional[Dict[str, Any]] = None


class RunFailedError(ShoalError):
    """The run ended as failed or cancelled."""

    def __init__(self, run: "Run"):
        super().__init__(f"Run {run.id} {run.state}: {run.error or 'no reason given'}", code=run.state)
        self.run = run


class RunTimeoutError(ShoalError):
    """The run didn't finish within the time you gave."""

    def __init__(self, run: "Run"):
        super().__init__(f"Run {run.id} is still {run.state}", code="timeout")
        self.run = run


@dataclass
class Approval:
    """A step the agent is waiting on a person to approve."""

    id: str
    tool: Optional[str]
    action: Optional[str]
    args: Any
    expires_at: Optional[str]


@dataclass
class Question:
    """A question the agent asked the person and waits on. Answer it with `run.reply(question.id, answer)`."""

    id: str
    question: str
    choices: Optional[List[str]]
    expires_at: Optional[str]


# The events meant for a person, as an app shows them. A stream link for an app carries only these.
APP_EVENTS = [
    "agent.said",
    "agent.question",
    "agent.needs_approval",
    "agent.answered",
    "agent.failed",
    "agent.sent",
]


@dataclass
class Run:
    """One run of the computer's agent. Get one with `await pc.agent.run(...)`."""

    id: str
    state: str  # queued, running, approval, question, waiting (answered), failed or cancelled
    answer: Optional[str] = None
    error: Optional[str] = None
    origin: Optional[str] = None
    continued_from: Optional[str] = None
    created_at: Optional[str] = None
    updated_at: Optional[str] = None
    usage: Dict[str, int] = field(default_factory=dict)
    approvals: List[Approval] = field(default_factory=list)
    questions: List[Question] = field(default_factory=list)
    helpers: List[Dict[str, Any]] = field(default_factory=list)
    _agent: "Agent" = field(repr=False, compare=False, default=None)  # type: ignore[assignment]

    @classmethod
    def _from(cls, agent: "Agent", d: Dict[str, Any]) -> "Run":
        known = {k: d.get(k) for k in cls.__dataclass_fields__ if not k.startswith("_") and k in d}
        known["approvals"] = [Approval(**a) for a in d.get("approvals") or []]
        known["questions"] = [Question(**q) for q in d.get("questions") or []]
        known["usage"] = d.get("usage") or {}
        known["helpers"] = d.get("helpers") or []
        return cls(**known, _agent=agent)

    def _load(self, d: Dict[str, Any]) -> "Run":
        fresh = Run._from(self._agent, d)
        for k in self.__dataclass_fields__:
            if not k.startswith("_"):
                setattr(self, k, getattr(fresh, k))
        return self

    @property
    def _path(self) -> str:
        return f"{self._agent._runs}/{quote(self.id, safe='')}"

    @property
    def finished(self) -> bool:
        return self.state in FINISHED

    async def refresh(self) -> "Run":
        return self._load(await self._agent._t.request("GET", self._path))

    async def wait(self, *, timeout: Optional[float] = 600, poll: float = 2.0, raise_on_failure: bool = True) -> "Run":
        """
        Wait until the run stops, or stops for a person: an approval or a question. Returns the run; read
        `run.answer`, or `run.approvals` and `run.questions` when it waits on someone.
        Raises RunFailedError if it failed or was cancelled, RunTimeoutError after `timeout` seconds.
        """
        deadline = None if timeout is None else time.monotonic() + timeout
        while not self.finished and self.state not in ("approval", "question"):
            if deadline is not None and time.monotonic() >= deadline:
                raise RunTimeoutError(self)
            await asyncio.sleep(poll)
            await self.refresh()
        if raise_on_failure and self.state in ("failed", "cancelled"):
            raise RunFailedError(self)
        return self

    async def events(self, *, after: int = 0, follow: bool = True) -> AsyncIterator[Dict[str, Any]]:
        """
        The run's steps, oldest first: input, assistant text, tool calls and results, approvals, state changes.
        With `follow`, keeps waiting for new steps until the run stops.
        """
        cursor = after
        while True:
            page = await self._agent._t.request("GET", f"{self._path}/events", params={"after": cursor, "wait": 20 if follow else 0})
            for e in page.get("events") or []:
                yield e
            cursor = page.get("next", cursor)
            if not follow:
                return
            if not page.get("events"):
                await self.refresh()
                if self.finished:
                    return

    async def stream(self, *, after: int = 0) -> AsyncIterator[StreamEvent]:
        """
        The run live: each step as it happens and, between them, the reply as the model writes it (type "text").
        Text pieces are not stored: the whole reply still arrives as an "assistant" step. Ends when the run stops or
        waits for a person (an approval or a question); the run is refreshed, so read its state afterwards.
        """
        cursor = after
        while True:
            waits = False
            frames = self._agent._t.sse(f"{self._path}/events", after=cursor)
            try:
                async for event, data in frames:
                    if event == "delta":
                        d = json.loads(data)
                        yield StreamEvent("text", thread=d.get("thread") or "main", text=d.get("text") or "")
                    elif event == "event":
                        step = json.loads(data)
                        cursor = step.get("seq", cursor)
                        yield StreamEvent("step", thread=step.get("thread") or "main", step=step)
                        # A step that waits for a person: the run waits too, and the stream would idle until they answer.
                        if step.get("kind") in ("approval", "question") and not step.get("decision") and not step.get("answer"):
                            waits = True
                            break
                    elif event == "end":
                        cursor = json.loads(data or "{}").get("next", cursor)
            finally:
                await frames.aclose()
            await self.refresh()
            if self.finished or self.state in ("approval", "question"):
                return
            if waits:
                continue
            await asyncio.sleep(0.5)

    async def messages(self) -> List[Dict[str, Any]]:
        """
        This run as a conversation, oldest first: what a person should see. Each message has id, run, seq, at,
        from ("person", "agent" or "shoal"), type ("message", "question", "approval" or "status") and text;
        a question or approval also says how it ended. Notes to the agent, its helpers and its tool calls are left out.
        """
        return (await self._agent._t.request("GET", f"{self._path}/messages"))["messages"]

    async def conversation(self) -> Dict[str, Any]:
        """
        This run and the runs it carries on from (continued_from), oldest first, as one conversation:
        {"runs": [...], "messages": [...], "more": bool}. more is True when earlier runs were left out.
        """
        return await self._agent._t.request("GET", f"{self._path}/conversation")

    async def message(self, text: str = "", *, files: Optional[List[str]] = None) -> "Run":
        """Send the running agent a message, with files on the computer if you like; it reads it at its next step."""
        body: Dict[str, Any] = {"input": text}
        if files:
            body["files"] = list(files)
        return self._load(await self._agent._t.request("POST", f"{self._path}/messages", json=body))

    async def cancel(self) -> "Run":
        return self._load(await self._agent._t.request("POST", f"{self._path}/cancel"))

    async def reply(self, question: Optional[str], answer: str) -> "Run":
        """
        Answer a question the agent asked (agent.question): by its id, or the only one waiting when it is None.
        When it gave choices, the answer must be one of them. The run carries on from where it waited.
        """
        if question is None:
            if len(self.questions) != 1:
                raise ShoalError(f"Run {self.id} has {len(self.questions)} questions waiting; pass the id of one.")
            question = self.questions[0].id
        return self._load(
            await self._agent._t.request("POST", f"{self._path}/questions/{quote(question, safe='')}", json={"answer": answer})
        )

    async def approve(self, approval: Optional[str] = None, *, reason: Optional[str] = None) -> "Run":
        """Approve a waiting step: by id, or the only one waiting."""
        return await self._decide("approve", approval, reason)

    async def deny(self, approval: Optional[str] = None, *, reason: Optional[str] = None) -> "Run":
        return await self._decide("deny", approval, reason)

    async def _decide(self, decision: str, approval: Optional[str], reason: Optional[str]) -> "Run":
        if approval is None:
            if len(self.approvals) != 1:
                raise ShoalError(f"Run {self.id} has {len(self.approvals)} approvals waiting; pass the id of one.")
            approval = self.approvals[0].id
        body: Dict[str, Any] = {"decision": decision}
        if reason:
            body["reason"] = reason
        return self._load(await self._agent._t.request("POST", f"{self._path}/approvals/{quote(approval, safe='')}", json=body))

    async def follow_up(self, text: str = "", *, files: Optional[List[str]] = None) -> "Run":
        """Start a new run that carries on from this one's conversation."""
        return await self._agent.run(text, continue_from=self.id, files=files)


class _List:
    def __init__(self, agent: "Agent", sub: str, key: str):
        self._agent = agent
        self._sub = sub
        self._key = key

    async def list(self) -> List[Dict[str, Any]]:
        return (await self._agent._t.request("GET", f"{self._agent._path}/{self._sub}"))[self._key]

    async def set(self, items: List[Any]) -> List[Dict[str, Any]]:
        """Replace the whole list."""
        return (await self._agent._t.request("PUT", f"{self._agent._path}/{self._sub}", json={self._key: list(items)}))[self._key]


class Agent:
    """
    The agent Shoal runs on a computer, with your organization's model key.

        await pc.agent.configure(provider="openai", model="gpt-5", wake_on=["mail"])
        run = await pc.agent.run("Summarise today's mail")
        print((await run.wait()).answer)
    """

    def __init__(self, t: "_Transport", computer_path: str):
        self._t = t
        self._path = f"{computer_path}/agent"
        self._runs = f"{computer_path}/runs"
        self.mcp_servers = _List(self, "mcp", "servers")
        """The computer's remote MCP servers: the same list as pc.mcp_servers, which is where to set them now."""
        self.skills = _List(self, "skills", "skills")
        """Instructions the agent follows for a kind of task. The agent must be on to set them."""

    async def get(self) -> Dict[str, Any]:
        """{enabled, settings, mcp_servers}. settings is None while the agent is off."""
        return await self._t.request("GET", self._path)

    async def configure(self, *, provider: str, model: str, **settings: Any) -> Dict[str, Any]:
        """Replace every setting and turn the agent on. See AgentSettings for the fields."""
        return await self._t.request("PUT", self._path, json={"provider": provider, "model": model, **settings})

    async def update(self, **settings: Any) -> Dict[str, Any]:
        """Change only the settings given; the rest stay. Turns the agent on."""
        return await self._t.request("PATCH", self._path, json=settings, retry=True)

    async def turn_off(self) -> None:
        """Turn the agent off. Its runs stay readable; settings come back when you configure it again."""
        await self._t.request("DELETE", self._path)

    async def run(self, input: str = "", *, files: Optional[List[str]] = None, continue_from: Optional[str] = None) -> Run:
        """
        Start a run and return at once. Use `await run.wait()` for the answer. `files` are up to 10 paths on the
        computer (upload them with pc.files first); images go to models that can see them.
        """
        body: Dict[str, Any] = {"input": input}
        if files:
            body["files"] = list(files)
        if continue_from:
            body["continue_from"] = continue_from
        return Run._from(self, await self._t.request("POST", self._runs, json=body))

    async def ask(self, input: str, *, timeout: Optional[float] = 600) -> str:
        """Start a run, wait for it and return the answer. Raises if it fails, times out or waits for an approval."""
        run = await (await self.run(input)).wait(timeout=timeout)
        if run.state == "approval":
            raise ShoalError(f"Run {run.id} is waiting for an approval: {', '.join(a.tool or a.id for a in run.approvals)}", code="approval")
        if run.state == "question":
            raise ShoalError(f"Run {run.id} asked: {run.questions[0].question if run.questions else 'a question'}", code="question")
        return run.answer or ""

    async def runs(self, *, limit: int = 20) -> List[Run]:
        """The latest runs, newest first."""
        return [Run._from(self, d) for d in (await self._t.request("GET", self._runs, params={"limit": limit}))["runs"]]

    async def get_run(self, run_id: str) -> Run:
        return Run._from(self, await self._t.request("GET", f"{self._runs}/{quote(run_id, safe='')}"))
