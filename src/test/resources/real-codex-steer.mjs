import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import http from "node:http";
import path from "node:path";
import readline from "node:readline";

const [executable, scratch] = process.argv.slice(2);
const profile = path.join(scratch, "codex-provider-test");
mkdirSync(profile);
const requests = [];
const events = [];
let child;
let finishFirstResponse;
let holdReviewResponse = false;
let reviewResponseHeld = false;
let requestId = 0;
const pending = new Map();
const sockets = new Set();

const fixture = http.createServer(async (req, res) => {
  if (!req.url.endsWith("/responses") || req.method !== "POST") {
    res.writeHead(404).end();
    return;
  }
  let body = "";
  for await (const part of req) body += part;
  requests.push(body);
  const number = requests.length;
  const responseId = `resp_fixture_${number}`;
  const itemId = `msg_fixture_${number}`;
  const text = number === 1 ? "First draft." : "Follow-up received in the running turn.";
  const message = {type: "message", id: itemId, role: "assistant", status: "completed",
    content: [{type: "output_text", text, annotations: []}]};
  const response = {id: responseId, object: "response", created_at: 1, model: "gpt-5", output: [],
    status: "in_progress"};
  res.writeHead(200, {"Content-Type": "text/event-stream", "Cache-Control": "no-cache", "Connection": "keep-alive"});
  let sequence = 0;
  const emit = (type, data) => res.write(`event: ${type}\ndata: ${JSON.stringify({type, sequence_number: sequence++, ...data})}\n\n`);
  emit("response.created", {response});
  emit("response.output_item.added", {output_index: 0, item: {...message, status: "in_progress", content: []}});
  const finish = () => {
    if (res.destroyed || res.writableEnded) return;
    emit("response.output_text.delta", {item_id: itemId, output_index: 0, content_index: 0, delta: text});
    emit("response.output_item.done", {output_index: 0, item: message});
    emit("response.completed", {response: {...response, output: [message], status: "completed", usage: {
      input_tokens: 20, input_tokens_details: {cached_tokens: 0}, output_tokens: 10,
      output_tokens_details: {reasoning_tokens: 0}, total_tokens: 30,
    }}});
    res.end();
  };
  if (number === 1) finishFirstResponse = finish;
  else if (holdReviewResponse) {
    holdReviewResponse = false;
    reviewResponseHeld = true;
  }
  else finish();
});
fixture.on("connection", (socket) => {
  sockets.add(socket);
  socket.on("close", () => sockets.delete(socket));
});

function rpc(method, params) {
  return new Promise((resolve, reject) => {
    const id = ++requestId;
    const timer = setTimeout(() => {
      pending.delete(id);
      reject(new Error(`Timed out: ${method}`));
    }, 7000);
    pending.set(id, {resolve, reject, timer});
    child.stdin.write(JSON.stringify({id, method, params}) + "\n");
  });
}

async function waitFor(condition, description) {
  const deadline = Date.now() + 8000;
  while (Date.now() < deadline) {
    const result = condition();
    if (result) return result;
    await new Promise((resolve) => setTimeout(resolve, 20));
  }
  const state = events.slice(-10).map((message) => [message.method, message.params?.error?.message ?? "",
    message.params?.turn?.status ?? ""]).flat().join(" ");
  throw new Error(`Timed out: ${description} (${state})`);
}

try {
  await new Promise((resolve, reject) => {
    fixture.once("error", reject);
    fixture.listen(0, "127.0.0.1", resolve);
  });
  const catalog = path.join(profile, "models.json");
  writeFileSync(catalog, JSON.stringify({models: [{
    slug: "gpt-5", display_name: "Media test model", description: "Local fixture",
    default_reasoning_level: "medium", supported_reasoning_levels: [{effort: "medium", description: "Medium"}],
    shell_type: "shell_command", visibility: "list", supported_in_api: true, priority: 1,
    base_instructions: "Process synthetic test inputs.", model_messages: {instructions_template: "Process synthetic test inputs."},
    support_verbosity: false, supports_reasoning_summaries: false, supports_parallel_tool_calls: false,
    context_window: 100000, experimental_supported_tools: [], truncation_policy: {mode: "tokens", limit: 10000},
    input_modalities: ["text", "image", "audio"],
  }]}));
  writeFileSync(path.join(profile, "config.toml"), `model = "gpt-5"
model_catalog_json = ${JSON.stringify(catalog)}
model_provider = "fixture"
approval_policy = "never"
sandbox_mode = "read-only"
[model_providers.fixture]
name = "Local test fixture"
base_url = "http://127.0.0.1:${fixture.address().port}/v1"
wire_api = "responses"
requires_openai_auth = false
request_max_retries = 0
stream_max_retries = 0
`);
  const args = process.platform === "win32" ? ["-c", "features.prefer_mxc=true", "app-server"] : ["app-server"];
  child = spawn(executable, args, {cwd: scratch, windowsHide: true,
    env: {...process.env, CODEX_HOME: profile, NO_PROXY: "127.0.0.1", no_proxy: "127.0.0.1"},
    stdio: ["pipe", "pipe", "pipe"]});
  child.stderr.resume();
  const output = readline.createInterface({input: child.stdout});
  output.on("line", (line) => {
    const message = JSON.parse(line);
    if (message.method) {
      events.push(message);
      return;
    }
    const entry = pending.get(message.id);
    if (!entry) return;
    clearTimeout(entry.timer);
    pending.delete(message.id);
    if (message.error) entry.reject(new Error(message.error.message));
    else entry.resolve(message.result);
  });
  await rpc("initialize", {clientInfo: {name: "studio_steer_fixture", version: "0.1.0"}, capabilities: {experimentalApi: true}});
  child.stdin.write(JSON.stringify({method: "initialized"}) + "\n");
  const models = await rpc("model/list", {limit: 30});
  assert.ok(models.data.some(item => item.model === "gpt-5" && item.inputModalities?.includes("audio")), "fixture model advertises audio");
  const image = path.join(scratch, "media-fixture.png");
  const audio = path.join(scratch, "voice-fixture.wav");
  const wav = Buffer.alloc(44 + 3200);
  wav.write("RIFF");
  wav.writeUInt32LE(wav.length - 8, 4);
  wav.write("WAVEfmt ", 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(16000, 24);
  wav.writeUInt32LE(32000, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write("data", 36);
  wav.writeUInt32LE(wav.length - 44, 40);
  writeFileSync(audio, wav);
  const {thread, model} = await rpc("thread/start", {cwd: scratch, ephemeral: true, sandbox: "read-only", approvalPolicy: "never"});
  const {turn} = await rpc("turn/start", {
    threadId: thread.id, cwd: scratch,
    input: [{type: "text", text: "First synthetic prompt.", text_elements: []},
      {type: "localImage", path: image}, {type: "localAudio", path: audio}],
    model, approvalPolicy: "never", approvalsReviewer: "user", sandboxPolicy: {type: "readOnly", networkAccess: false},
    collaborationMode: {mode: "default", settings: {model, reasoning_effort: null, developer_instructions: null}},
  });
  await waitFor(() => finishFirstResponse, "running first Responses request");
  const media = JSON.parse(requests[0]).input.flatMap(item => Array.isArray(item.content) ? item.content : []);
  assert.ok(media.some(item => item.type === "input_image" && JSON.stringify(item).includes("data:image/")), "local image reaches the model as image input");
  assert.ok(media.some(item => item.type === "input_audio" && JSON.stringify(item).includes("data:audio/")), "local audio reaches the model as audio input");
  console.log("Real Codex app-server converted mixed text, image and audio to native model inputs.");
  // 第一个任务仍在等待响应，在同一连接上启动并完成另一个任务，再回到第一个任务插入消息。
  const {thread: parallel} = await rpc("thread/start", {
    cwd: scratch, ephemeral: true, sandbox: "read-only", approvalPolicy: "never",
  });
  const otherText = "Independent workbench task";
  const {turn: otherTurn} = await rpc("turn/start", {
    threadId: parallel.id, input: [{type: "text", text: otherText, text_elements: []}],
  });
  const otherDone = await waitFor(() => events.find(event => event.method === "turn/completed" &&
    event.params.threadId === parallel.id && event.params.turn.id === otherTurn.id), "parallel task completed");
  assert.equal(otherDone.params.turn.status, "completed");
  assert.ok(!events.some(event => event.method === "turn/completed" && event.params.threadId === thread.id));
  assert.ok(!requests.some(request => request.includes(otherText) && request.includes("First synthetic prompt.")));
  console.log("Two tasks shared one Codex app-server and the second finished while the first was still running.");
  const reply = readFileSync(path.join(scratch, "question-reply.txt"), "utf8");
  const answers = JSON.parse(reply.split("\n")[1]);
  assert.deepEqual(answers.map(item => JSON.parse(item.questionItemId)),
    [["request_user_input_async", "call_choices", 0], ["request_user_input_async", "call_choices", 1]]);
  assert.equal(answers[1].answer, '用引号 " 和 <标签> 测试。');
  const insertId = "7e4c591a-102c-4c75-8ff4-30b1310b63e4";
  const insertText = "Synthetic message sent while the first response is pending.";
  const inserted = await rpc("turn/steer", {threadId: thread.id, expectedTurnId: turn.id,
    clientUserMessageId: insertId, input: [{type: "text", text: insertText, text_elements: []}]});
  assert.equal(inserted.turnId, turn.id);
  const steering = await rpc("turn/steer", {threadId: thread.id, expectedTurnId: turn.id,
    input: [{type: "text", text: reply}, {type: "localAudio", path: audio}]});
  assert.equal(steering.turnId, turn.id);
  finishFirstResponse();
  await waitFor(() => requests.some(request => JSON.parse(request).input.some(item =>
    item.role === "user" && Array.isArray(item.content) && item.content.some(part => part.text === reply))),
    "question reply delivered to the model");
  const completed = await waitFor(() => events.find((event) => event.method === "turn/completed" &&
    event.params.turn.id === turn.id), "same turn completed");
  assert.equal(completed.params.turn.status, "completed");
  const echoed = events.filter(event => event.method === "item/completed" && event.params.turnId === turn.id &&
    event.params.item.type === "userMessage" && event.params.item.content.some(input => input.text === insertText));
  assert.equal(echoed.length, 1, "the original turn emits one copy of the inserted message");
  assert.equal(echoed[0].params.item.clientId, insertId, "steering keeps the client message ID");
  assert.ok(requests.some(request => request.includes(insertText)), "inserted message reached the model");
  const turns = events.filter((event) => event.method === "turn/started" && event.params.threadId === thread.id);
  assert.equal(turns.length, 1);
  console.log("Real Codex app-server preserved the steering ID and delivered the message and question reply in one turn.");

  const reviewThread = (await rpc("thread/start", {cwd: scratch, sandbox: "read-only", approvalPolicy: "never"})).thread;
  holdReviewResponse = true;
  const review = await rpc("review/start", {threadId: reviewThread.id, delivery: "inline",
    target: {type: "custom", instructions: "Review this synthetic test."}});
  await waitFor(() => reviewResponseHeld, "running review model request");
  const reviewStart = events.find((event) => event.method === "turn/started" && event.params.threadId === reviewThread.id);
  await rpc("turn/interrupt", {threadId: reviewThread.id, turnId: reviewStart?.params.turn.id ?? review.turn.id});
  await waitFor(() => events.some((event) => event.params?.threadId === reviewThread.id &&
    event.method === "thread/status/changed" && event.params.status.type === "idle"), "review thread returned to idle");
  const snapshot = (await rpc("thread/read", {threadId: reviewThread.id, includeTurns: true})).thread;
  const last = snapshot.turns.at(-1);
  assert.equal(snapshot.status.type, "idle");
  assert.equal(last?.status, "interrupted");
  const resumedPrompt = "NEW_MESSAGE_AFTER_INTERRUPTED_REVIEW";
  const next = await rpc("turn/start", {threadId: reviewThread.id, input: [{type: "text", text: resumedPrompt, text_elements: []}]});
  assert.notEqual(next.turn.id, review.turn.id);
  await waitFor(() => requests.some((request) => request.includes(resumedPrompt)), "new message after interrupted review");
  console.log("Real Codex app-server accepted a new turn in the same thread after interrupting a code review.");
  await waitFor(() => events.some((event) => event.method === "turn/completed" &&
    event.params.turn.id === next.turn.id), "new turn completed");
  const list = await rpc("thread/list", {cwd: scratch, limit: 75, archived: false});
  assert.ok(list.data.some(({id}) => id === reviewThread.id), "project history includes the persisted thread");
  const header = (await rpc("thread/read", {threadId: reviewThread.id, includeTurns: false})).thread;
  assert.equal(path.relative(scratch, header.cwd), "");
  assert.deepEqual(header.turns, []);
  const resumed = await rpc("thread/resume", {threadId: reviewThread.id, excludeTurns: true});
  assert.equal(path.relative(scratch, resumed.thread.cwd), "");
  assert.deepEqual(resumed.thread.turns, []);
  const recent = await rpc("thread/turns/list", {
    threadId: reviewThread.id, cursor: resumed.turnsBackwardsCursor ?? undefined,
    sortDirection: "desc", limit: 2, itemsView: "full",
  });
  assert.deepEqual(recent.data.map(({id}) => id), [next.turn.id, last.id]);
  assert.ok(recent.data[0].items.some((item) => item.type === "userMessage" &&
    item.content.some((input) => input.text === resumedPrompt)));
  console.log("Real Codex app-server listed a project thread and restored its latest turns with full items.");
} finally {
  for (const entry of pending.values()) clearTimeout(entry.timer);
  child?.kill();
  for (const socket of sockets) socket.destroy();
  fixture.close();
}
