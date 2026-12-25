use crate::client::{seg, sse_frame, Transport};
use std::collections::VecDeque;
use crate::error::{Error, ErrorKind, Result};
use reqwest::Method;
use serde_json::{json, Value};
use std::time::{Duration, Instant};

/// The agent Shoal runs on a computer, with your organization's model key.
///
/// Settings use the API's field names: provider, model, instructions, effort, limits, wake_on, schedules,
/// ask_before, approval_timeout_secs, helpers, skills.
#[derive(Clone)]
pub struct Agent {
    t: Transport,
    path: String,
    runs: String,
}

impl Agent {
    pub(crate) fn new(t: Transport, computer: String) -> Agent {
        Agent { t, path: format!("{computer}/agent"), runs: format!("{computer}/runs") }
    }

    /// `{ enabled, settings (null while off), mcp_servers }`.
    pub async fn get(&self) -> Result<Value> {
        self.t.request(Method::GET, &self.path, None, &[], None).await
    }

    /// Replaces every setting and turns the agent on. provider and model are required.
    pub async fn configure(&self, settings: Value) -> Result<Value> {
        self.t.request(Method::PUT, &self.path, Some(&settings), &[], None).await
    }

    /// Changes only the settings given; the rest stay. Turns the agent on.
    pub async fn update(&self, settings: Value) -> Result<Value> {
        self.t.request(Method::PATCH, &self.path, Some(&settings), &[], Some(true)).await
    }

    /// Turns the agent off. Its runs stay readable.
    pub async fn turn_off(&self) -> Result<()> {
        let _: Value = self.t.request(Method::DELETE, &self.path, None, &[], None).await?;
        Ok(())
    }

    /// The computer's remote MCP servers.
    #[deprecated(note = "use Computer::mcp_servers, the same list")]
    pub async fn mcp_servers(&self) -> Result<Vec<Value>> {
        let v: Value = self.t.request(Method::GET, &format!("{}/mcp", self.path), None, &[], None).await?;
        Ok(list(&v, "servers"))
    }

    /// Replaces the computer's remote MCP servers.
    #[deprecated(note = "use Computer::set_mcp_servers, the same list")]
    pub async fn set_mcp_servers(&self, servers: Value) -> Result<Vec<Value>> {
        let v: Value = self.t.request(Method::PUT, &format!("{}/mcp", self.path), Some(&json!({ "servers": servers })), &[], None).await?;
        Ok(list(&v, "servers"))
    }

    pub async fn skills(&self) -> Result<Vec<Value>> {
        let v: Value = self.t.request(Method::GET, &format!("{}/skills", self.path), None, &[], None).await?;
        Ok(list(&v, "skills"))
    }

    /// Replaces them: each `{ name, description, content, enabled, always }`. The agent must be on.
    pub async fn set_skills(&self, skills: Value) -> Result<Vec<Value>> {
        let v: Value = self.t.request(Method::PUT, &format!("{}/skills", self.path), Some(&json!({ "skills": skills })), &[], None).await?;
        Ok(list(&v, "skills"))
    }

    /// Starts a run and returns at once. Use [`Run::wait`] for the answer.
    pub async fn run(&self, input: &str) -> Result<Run> {
        self.start(input, None).await
    }

    /// Starts a run with files: up to 10 paths on the computer (upload them with [`crate::Computer::files`] first).
    /// Images go to models that can see them.
    pub async fn run_with(&self, input: &str, files: &[&str]) -> Result<Run> {
        self.start_with(input, None, files).await
    }

    async fn start(&self, input: &str, continue_from: Option<&str>) -> Result<Run> {
        self.start_with(input, continue_from, &[]).await
    }

    async fn start_with(&self, input: &str, continue_from: Option<&str>, files: &[&str]) -> Result<Run> {
        let mut body = json!({ "input": input });
        if let Some(c) = continue_from {
            body["continue_from"] = json!(c);
        }
        if !files.is_empty() {
            body["files"] = json!(files);
        }
        let data = self.t.request(Method::POST, &self.runs, Some(&body), &[], None).await?;
        Ok(Run { agent: self.clone(), data })
    }

    /// Starts a run, waits up to ten minutes for it and returns the answer.
    pub async fn ask(&self, input: &str) -> Result<String> {
        let mut run = self.run(input).await?;
        run.wait(Duration::from_secs(600), Duration::from_secs(2)).await?;
        if run.state() == "approval" {
            return Err(Error::new(ErrorKind::RunTimeout, format!("Run {} is waiting for an approval", run.id())));
        }
        if run.state() == "question" {
            return Err(Error::new(ErrorKind::RunTimeout, format!("Run {} asked a question and waits for the answer", run.id())));
        }
        Ok(run.answer().unwrap_or_default().to_string())
    }

    /// The latest runs, newest first.
    pub async fn runs(&self, limit: u32) -> Result<Vec<Run>> {
        let v: Value = self.t.request(Method::GET, &self.runs, None, &[("limit", limit.to_string())], None).await?;
        Ok(list(&v, "runs").into_iter().map(|data| Run { agent: self.clone(), data }).collect())
    }

    pub async fn get_run(&self, id: &str) -> Result<Run> {
        let data = self.t.request(Method::GET, &format!("{}/{}", self.runs, seg(id)), None, &[], None).await?;
        Ok(Run { agent: self.clone(), data })
    }
}

fn list(v: &Value, key: &str) -> Vec<Value> {
    v.get(key).and_then(Value::as_array).cloned().unwrap_or_default()
}

/// One run of the computer's agent.
#[derive(Clone)]
pub struct Run {
    agent: Agent,
    /// Every field as the API returned it.
    pub data: Value,
}

impl Run {
    fn str(&self, k: &str) -> Option<&str> {
        self.data.get(k).and_then(Value::as_str)
    }
    pub fn id(&self) -> &str {
        self.str("id").unwrap_or_default()
    }
    /// queued, running, approval, question, waiting (answered), failed or cancelled.
    pub fn state(&self) -> &str {
        self.str("state").unwrap_or_default()
    }
    pub fn answer(&self) -> Option<&str> {
        self.str("answer")
    }
    pub fn error(&self) -> Option<&str> {
        self.str("error")
    }
    /// Steps waiting on a person: each `{ id, tool, action, args, expires_at }`.
    pub fn approvals(&self) -> Vec<Value> {
        list(&self.data, "approvals")
    }
    /// Questions the agent asked the person and waits on: each `{ id, question, choices, expires_at }`.
    pub fn questions(&self) -> Vec<Value> {
        list(&self.data, "questions")
    }
    /// True once the run has stopped. "waiting" means it answered and can be continued.
    pub fn finished(&self) -> bool {
        matches!(self.state(), "waiting" | "done" | "failed" | "cancelled")
    }

    fn path(&self) -> String {
        format!("{}/{}", self.agent.runs, seg(self.id()))
    }

    async fn post(&mut self, suffix: &str, body: Option<Value>) -> Result<()> {
        self.data = self.agent.t.request(Method::POST, &format!("{}{}", self.path(), suffix), body.as_ref(), &[], None).await?;
        Ok(())
    }

    pub async fn refresh(&mut self) -> Result<()> {
        self.data = self.agent.t.request(Method::GET, &self.path(), None, &[], None).await?;
        Ok(())
    }

    /// Waits until the run stops, or stops for a person: an approval (state "approval") or a question (state
    /// "question"). Errors with
    /// [`ErrorKind::RunFailed`] if it failed or was cancelled, [`ErrorKind::RunTimeout`] after `timeout`.
    pub async fn wait(&mut self, timeout: Duration, poll: Duration) -> Result<()> {
        let deadline = Instant::now() + timeout;
        while !self.finished() && self.state() != "approval" && self.state() != "question" {
            if Instant::now() >= deadline {
                return Err(Error::new(ErrorKind::RunTimeout, format!("Run {} was still {} when the wait ended", self.id(), self.state())));
            }
            tokio::time::sleep(poll).await;
            self.refresh().await?;
        }
        if matches!(self.state(), "failed" | "cancelled") {
            let mut e = Error::new(ErrorKind::RunFailed, format!("Run {} {}{}", self.id(), self.state(), self.error().map(|x| format!(": {x}")).unwrap_or_default()));
            e.body = Some(self.data.clone());
            return Err(e);
        }
        Ok(())
    }

    /// One page of steps after a cursor, waiting up to `wait_secs` (at most 25) for new ones: `{ events, next }`.
    pub async fn events(&self, after: u64, wait_secs: u32) -> Result<Value> {
        self.agent.t.request(Method::GET, &format!("{}/events", self.path()), None, &[("after", after.to_string()), ("wait", wait_secs.to_string())], None).await
    }

    /// The run live: each step as it happens and, between them, the reply as the model writes it. Read it with
    /// [`RunStream::next`]. Text pieces aren't stored: the whole reply still arrives as an "assistant" step. It ends
    /// when the run stops or waits for a person (an approval or a question); [`RunStream::run`] is then refreshed.
    pub fn stream(&self, after: u64) -> RunStream {
        RunStream { run: self.clone(), after, res: None, buf: String::new(), ready: VecDeque::new(), waits: false, settle: false, done: false }
    }

    /// This run as a conversation, oldest first: what a person should see. Each message has `id`, `run`, `seq`, `at`,
    /// `from` ("person", "agent" or "shoal"), `type` ("message", "question", "approval" or "status") and `text`; a
    /// question or approval also says how it ended. Notes to the agent, its helpers and its tool calls are left out.
    pub async fn messages(&self) -> Result<Vec<Value>> {
        let out: Value = self.agent.t.request(Method::GET, &format!("{}/messages", self.path()), None, &[], None).await?;
        Ok(out["messages"].as_array().cloned().unwrap_or_default())
    }

    /// This run and the runs it carries on from (`continued_from`), oldest first, as one conversation:
    /// `{ runs, messages, more }`. `more` is true when earlier runs were left out.
    pub async fn conversation(&self) -> Result<Value> {
        self.agent.t.request(Method::GET, &format!("{}/conversation", self.path()), None, &[], None).await
    }

    /// Sends the running agent a message; it reads it at its next step.
    pub async fn message(&mut self, text: &str) -> Result<()> {
        self.post("/messages", Some(json!({ "input": text }))).await
    }

    /// Sends the running agent a message with files on the computer.
    pub async fn message_with(&mut self, text: &str, files: &[&str]) -> Result<()> {
        self.post("/messages", Some(json!({ "input": text, "files": files }))).await
    }

    pub async fn cancel(&mut self) -> Result<()> {
        self.post("/cancel", None).await
    }

    /// Answers a question the agent asked (agent.question): by its id, or the only one waiting when `question` is
    /// None. When it gave choices, the answer must be one of them. The run carries on from where it waited.
    pub async fn reply(&mut self, question: Option<&str>, answer: &str) -> Result<()> {
        let id = match question {
            Some(q) => q.to_string(),
            None => {
                let waiting = self.questions();
                if waiting.len() != 1 {
                    return Err(Error::new(ErrorKind::InvalidRequest, format!("Run {} has {} questions waiting; pass the id of one.", self.id(), waiting.len())));
                }
                waiting[0].get("id").and_then(Value::as_str).unwrap_or_default().to_string()
            }
        };
        self.post(&format!("/questions/{}", seg(&id)), Some(json!({ "answer": answer }))).await
    }

    /// Approves a waiting step: by id, or the only one waiting when `approval` is None.
    pub async fn approve(&mut self, approval: Option<&str>, reason: Option<&str>) -> Result<()> {
        self.decide("approve", approval, reason).await
    }

    pub async fn deny(&mut self, approval: Option<&str>, reason: Option<&str>) -> Result<()> {
        self.decide("deny", approval, reason).await
    }

    async fn decide(&mut self, decision: &str, approval: Option<&str>, reason: Option<&str>) -> Result<()> {
        let id = match approval {
            Some(a) => a.to_string(),
            None => {
                let waiting = self.approvals();
                if waiting.len() != 1 {
                    return Err(Error::new(ErrorKind::InvalidRequest, format!("Run {} has {} approvals waiting; pass the id of one.", self.id(), waiting.len())));
                }
                waiting[0].get("id").map(|v| v.as_str().map(String::from).unwrap_or_else(|| v.to_string())).unwrap_or_default()
            }
        };
        let mut body = json!({ "decision": decision });
        if let Some(r) = reason {
            body["reason"] = json!(r);
        }
        self.post(&format!("/approvals/{}", seg(&id)), Some(body)).await
    }

    /// Starts a new run that carries on from this one's conversation.
    pub async fn follow_up(&self, text: &str) -> Result<Run> {
        self.agent.start(text, Some(self.id())).await
    }

    /// Starts a new run that carries on from this one, with files on the computer.
    pub async fn follow_up_with(&self, text: &str, files: &[&str]) -> Result<Run> {
        self.agent.start_with(text, Some(self.id()), files).await
    }
}

/// One piece of a live run ([`Run::stream`]). The main agent's thread is "main"; a helper's is its id.
#[derive(Debug, Clone)]
pub enum StreamEvent {
    /// A piece of the reply as the model writes it.
    Text { thread: String, text: String },
    /// A whole step, as [`Run::events`] gives it.
    Step { thread: String, step: Value },
}

/// A run, live. See [`Run::stream`].
pub struct RunStream {
    run: Run,
    after: u64,
    res: Option<reqwest::Response>,
    buf: String,
    ready: VecDeque<StreamEvent>,
    waits: bool,
    /// The stream ended, or a step waits for a person: see where the run is once what came is handed out.
    settle: bool,
    done: bool,
}

impl RunStream {
    /// The run, refreshed once the stream has ended.
    pub fn run(&self) -> &Run {
        &self.run
    }

    /// The next piece, or None once the run stops or waits for a person.
    pub async fn next(&mut self) -> Result<Option<StreamEvent>> {
        loop {
            if let Some(e) = self.ready.pop_front() {
                return Ok(Some(e));
            }
            if self.done {
                return Ok(None);
            }
            if self.settle {
                self.settle = false;
                self.run.refresh().await?;
                if self.run.finished() || matches!(self.run.state(), "approval" | "question") {
                    self.done = true;
                } else if !self.waits {
                    tokio::time::sleep(Duration::from_millis(500)).await;
                }
                continue;
            }
            if self.res.is_none() {
                let path = format!("{}/events", self.run.path());
                self.res = Some(self.run.agent.t.sse(&path, self.after).await?);
                self.buf.clear();
                self.waits = false;
            }
            let chunk = match self.res.as_mut() {
                Some(r) => r.chunk().await.map_err(|e| Error::new(ErrorKind::Connection, format!("The stream from Shoal broke: {e}")))?,
                None => None,
            };
            match chunk {
                Some(bytes) => {
                    self.buf.push_str(&String::from_utf8_lossy(&bytes).replace("\r\n", "\n").replace('\r', "\n"));
                    while let Some(at) = self.buf.find("\n\n") {
                        let raw: String = self.buf.drain(..at + 2).collect();
                        if let Some((event, data)) = sse_frame(&raw) {
                            self.take(&event, &data);
                        }
                        if self.waits {
                            break;
                        }
                    }
                    if !self.waits {
                        continue;
                    }
                }
                None => {
                    let rest = std::mem::take(&mut self.buf);
                    if let Some((event, data)) = sse_frame(&rest) {
                        self.take(&event, &data);
                    }
                }
            }
            self.res = None;
            self.settle = true;
        }
    }

    fn take(&mut self, event: &str, data: &str) {
        let v: Value = serde_json::from_str(if data.is_empty() { "{}" } else { data }).unwrap_or(Value::Null);
        let thread = v.get("thread").and_then(Value::as_str).filter(|t| !t.is_empty()).unwrap_or("main").to_string();
        match event {
            "delta" => self.ready.push_back(StreamEvent::Text { thread, text: v.get("text").and_then(Value::as_str).unwrap_or_default().to_string() }),
            "event" => {
                if let Some(n) = v.get("seq").and_then(Value::as_u64) {
                    self.after = n;
                }
                let kind = v.get("kind").and_then(Value::as_str).unwrap_or_default();
                // A step that waits for a person: the run waits too, and the stream would idle until they answer.
                let open = |k: &str| v.get(k).map_or(true, Value::is_null);
                if matches!(kind, "approval" | "question") && open("decision") && open("answer") {
                    self.waits = true;
                }
                self.ready.push_back(StreamEvent::Step { thread, step: v });
            }
            "end" => {
                if let Some(n) = v.get("next").and_then(Value::as_u64) {
                    self.after = n;
                }
            }
            _ => {}
        }
    }
}
