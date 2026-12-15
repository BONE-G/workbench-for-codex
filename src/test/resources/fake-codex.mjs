import readline from "node:readline";

const input = readline.createInterface({input: process.stdin});
let turn = null;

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
    case "initialize":
      reply(id, {userAgent: "test-codex"});
      break;
    case "thread/start":
      reply(id, {thread: {id: "fixture-thread", turns: []}, model: "fixture-model"});
      break;
    case "turn/start":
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
