import readline from "node:readline";

const input = readline.createInterface({input: process.stdin});
let turn = null;
let occupied = true;
const repaired = new Set();
let lastListPath;

function reply(id, result) {
  process.stdout.write(JSON.stringify({id, result}) + "\n");
}

function event(method, params) {
  process.stdout.write(JSON.stringify({method, params}) + "\n");
}

function reject(id, message) {
  process.stdout.write(JSON.stringify({id, error: {code: -32602, message}}) + "\n");
}

input.on("line", (line) => {
  const {id, method, params, result} = JSON.parse(line);
  switch (method) {
    case "model/list":
      setTimeout(() => reply(id, {data: [{id: "fixture-model", model: "fixture-model", isDefault: true,
        supportedReasoningEfforts: [{reasoningEffort: "low"}, {reasoningEffort: "high"}]}]}), 150);
      break;
    case "initialize":
      reply(id, {userAgent: "test-codex"});
      break;
    case "thread/start":
      if (params.ephemeral) {
        if (params.model !== "fixture-model" || params.approvalPolicy !== "never" ||
            params.sandbox !== "read-only" || params.config?.project_doc_max_bytes !== 0 ||
            params.config?.features?.shell_tool !== false || params.environments?.length !== 0) {
          reject(id, "Invalid prediction settings");
        } else reply(id, {thread: {id: "prediction", ephemeral: true}});
        break;
      }
      reply(id, {thread: {id: "fixture-thread", turns: []}, model: "fixture-model"});
      break;
    case "thread/list": {
      const cwd = params.cwd;
      lastListPath = cwd;
      if (!cwd || params.limit !== 75 || params.archived !== false) {
        reject(id, "Expected unarchived project history");
        break;
      }
      if (params.useStateDbOnly && cwd.endsWith("legacy")) {
        reject(id, "unknown field useStateDbOnly");
        break;
      }
      if (cwd.endsWith("empty-index")) {
        reply(id, {data: params.useStateDbOnly ? [] : [{id: "own", cwd}, {id: "wrong-project", cwd}]});
        break;
      }
      const data = [{id: "current", cwd}, {id: "sibling", cwd: cwd + "1"},
        {id: "child", cwd: cwd + "/module"}, {id: "missing"}];
      if (!params.useStateDbOnly) repaired.add(cwd);
      if (repaired.has(cwd)) data.push({id: "repaired", cwd});
      if (!params.useStateDbOnly && !cwd.endsWith("legacy")) data.push({id: "old-project", cwd});
      reply(id, {data});
      break;
    }
    case "thread/resume": {
      const threadId = params.threadId;
      if (threadId === "denied") reject(id, "permission denied");
      else if ((threadId === "shared" && occupied) || threadId === "legacy") {
        reject(id, `thread ${threadId} already has an active writer`);
      } else reply(id, {thread: {id: threadId, turns: [], status: {type: "idle"}}});
      break;
    }
    case "thread/read": {
      if (params.threadId === "own" || params.threadId === "wrong-project") {
        if (params.includeTurns !== false) reject(id, "unexpected transcript read");
        else reply(id, {thread: {id: params.threadId, cwd: lastListPath + (params.threadId === "own" ? "" : "1")}});
        break;
      }
      const turns = params.includeTurns ? [{id: "full", items: []}] : [];
      reply(id, {thread: {id: params.threadId, name: "Shared history", turns, status: {type: "notLoaded"}}});
      break;
    }
    case "thread/turns/list":
      if (params.threadId === "legacy") reject(id, "unsupported pagination");
      else if (params.sortDirection !== "desc" || params.itemsView !== "full") reject(id, "expected full items");
      else {
        reply(id, {data: [
          {id: "new", items: [{id: "answer", type: "agentMessage", text: "Latest answer"}]},
          {id: "old", items: [{id: "question", type: "userMessage", content: [{type: "text", text: "Earlier question"}]}]},
        ]});
        occupied = false;
      }
      break;
    case "thread/unsubscribe":
      if (params.threadId === "prediction") event("fixture/predictionReleased", {});
      reply(id, {});
      break;
    case "turn/start":
      if (params.threadId === "prediction") {
        const context = JSON.parse(params.input[0].text);
        const finishedTask = context.assistant === "已解决，所有测试通过";
        if (params.input.length !== 1 || context.user !== "查一下原因" ||
            context.assistant !== (finishedTask ? "已解决，所有测试通过" : "问题在 Example.kt") ||
            (finishedTask ? "effort" in params : params.effort !== "low") ||
            !params.outputSchema?.properties?.message || Object.keys(context).length !== 2) {
          reject(id, "Unexpected prediction input");
          break;
        }
        const finished = {id: "prediction-turn", status: "completed", items: [
          {type: "agentMessage", text: JSON.stringify({message: finishedTask ? "" : "再看一下调用链"})},
        ]};
        event("turn/completed", {threadId: "fixture-thread", turn: {...finished, status: "failed"}});
        event("turn/completed", {threadId: "prediction", turn: finished});
        reply(id, {turn: {id: finished.id, status: "inProgress"}});
        break;
      }
      if (turn !== null) {
        reject(id, "There is already an active turn");
        break;
      }
      turn = {id: "fixture-turn", status: "inProgress", items: []};
      event("turn/started", {threadId: params.threadId, turn});
      reply(id, {turn});
      break;
    case "turn/steer":
      if (params.expectedTurnId !== turn?.id) {
        reject(id, "Unknown active turn");
        break;
      }
      event("item/agentMessage/delta", {threadId: params.threadId, turnId: turn.id, itemId: "answer", delta: params.input[0].text});
      reply(id, {turnId: turn.id});
      process.stdout.write(JSON.stringify({id: "gate", method: "item/commandExecution/requestApproval",
        params: {threadId: params.threadId, turnId: turn.id, availableDecisions: ["acceptForSession", "decline"]}}) + "\n");
      break;
    case "turn/interrupt":
      event("turn/completed", {threadId: params.threadId, turn: {...turn, status: "interrupted"}});
      turn = null;
      reply(id, {});
      break;
    default:
      if (id === "gate" && result?.decision === "acceptForSession") {
        event("serverRequest/resolved", {threadId: "fixture-thread", requestId: id});
      }
  }
});
