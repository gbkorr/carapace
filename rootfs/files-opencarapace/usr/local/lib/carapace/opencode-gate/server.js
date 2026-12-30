// OpenCarapace's execution gate for OpenCode (android/README.md → Concurrency):
// the same per-session abstract socket and protocol as Carapace's Claude Code hooks
// (core/ExecSlots.kt → ExecGate). Before a tool that runs commands, ask the app for an execution
// slot (POST /pre, which waits until one is free); after it, give it back (POST /post). Loaded
// from the managed config (/etc/opencode/opencode.json → plugins); it does nothing unless the
// app started this OpenCode with CARAPACE_GATE=1 (the session's gate is open).
import { spawn } from "node:child_process";

/** OpenCode's tools that start processes: the shell tool and code mode (it can run commands). */
const GATED = new Set(["shell", "execute"]);

function post(path, body, timeoutS) {
  return new Promise((resolve, reject) => {
    const p = spawn("curl", ["-sS", "--max-time", String(timeoutS), "--abstract-unix-socket", "carapace-gate",
      "-H", "Content-Type: application/json", "--data-binary", "@-", "http://gate" + path], { stdio: ["pipe", "pipe", "pipe"] });
    let out = "", err = "";
    p.stdout.on("data", (d) => { out += d; });
    p.stderr.on("data", (d) => { err += d; });
    p.on("error", reject);
    p.on("close", (code) => (code === 0 ? resolve(out) : reject(new Error(err.trim() || "curl exited " + code))));
    p.stdin.end(JSON.stringify(body));
  });
}

function hookInput(ctx, event) {
  return { hook_event_name: event, tool_name: ctx.tool === "shell" ? "Bash" : ctx.tool, tool_use_id: ctx.id,
    session_id: ctx.sessionID, tool_input: { run_in_background: !!(ctx.input && ctx.input.background) } };
}

export default {
  id: "carapace-gate",
  setup(api) {
    if (process.env.CARAPACE_GATE !== "1") return;
    api.tool.hook("execute.before", async (ctx) => {
      if (!GATED.has(ctx.tool)) return;
      let answer;
      try {
        answer = JSON.parse(await post("/pre", hookInput(ctx, "PreToolUse"), 3600) || "{}");
      } catch (e) {
        throw new Error("OpenCarapace: the execution gate did not answer (" + e.message + ")");
      }
      const out = answer.hookSpecificOutput;
      if (out && out.permissionDecision === "deny") throw new Error(out.permissionDecisionReason || "refused by the execution gate");
    });
    api.tool.hook("execute.after", async (ctx) => {
      if (!GATED.has(ctx.tool)) return;
      try { await post("/post", hookInput(ctx, "PostToolUse"), 20); } catch (e) { /* the app releases the slot at the turn's end */ }
    });
  },
};
