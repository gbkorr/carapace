"""OpenCarapace's parts of the mock server (split out), as the
app's src/opencarapace has them: OpenCode's free models and OpenRouter's allowlist in one pool
(OpenCodeBackend.pool), the OpenRouter sign-in with a fake OpenRouter page and the loopback
callback (OpenRouterServer.kt), the allowlist setting (OpenRouterAllowlist), and the turns only
OpenCode gives ("overloaded"/"busy", "free limit"). mock_server.py calls these when it runs as
OpenCarapace (--flavor opencarapace; the pool with --oc-models). [M] is mock_server's module.
"""

import re
import secrets

M = None


def bind(main):
    """Called once by mock_server.py: its module (state, helpers), and the setting's default."""
    global M
    M = main
    M.ADMIN["settings"]["openRouterModels"] = list(OR_DEFAULTS)


# OpenRouterAllowlist.DEFAULTS: free models only.
OR_DEFAULTS = ["nvidia/nemotron-3.5-lightning:free", "z-ai/glm-5.3:free", "google/gemma-4-31b-it:free", "prime-intellect/intellect-4:free"]
OC_FREE = [("big-pickle", "Big Pickle", []), ("deepseek-v4.1-flash-free", "DeepSeek V4.1 Flash 1214", ["low", "high", "max"]),
           ("nemotron-3.5-lightning-free", "Nemotron 3.5 Lightning", []), ("nemotron-3.5-super-vl-free", "Nemotron 3.5 Super VL", [])]
# OpenRouter's catalog as GET /api/v1/models gives it, trimmed (the search list); "known": OpenCode has it.
# Paid ones too: the search must leave them out (free models only).
OR_CATALOG = [dict(id=i, name=n, context=c, prompt=p, completion=o, free=i.endswith(":free")) for i, n, c, p, o in [
    ("z-ai/glm-5.3", "Z.ai: GLM 5.3", 1048576, 0.45, 2.0), ("anthropic/claude-sonnet-5.6", "Anthropic: Claude Sonnet 5.6", 1000000, 2.0, 10.0),
    ("qwen/qwen4-35b-a3b", "Qwen: Qwen4 35B A3B", 1048576, 0.02, 0.15),
    ("nvidia/nemotron-3.5-lightning:free", "NVIDIA: Nemotron 3.5 Lightning (free)", 1000000, 0.0, 0.0),
    ("z-ai/glm-5.3:free", "Z.ai: GLM 5.3 (free)", 1048576, 0.0, 0.0), ("google/gemma-4-31b-it:free", "Google: Gemma 4 31B (free)", 262144, 0.0, 0.0),
    ("prime-intellect/intellect-4:free", "Prime Intellect: INTELLECT-4 (free)", 1048576, 0.0, 0.0),
    ("nvidia/nemotron-3-ultra-550b-a55b:free", "NVIDIA: Nemotron 3 Ultra (free)", 1000000, 0.0, 0.0),
    ("liquid/lfm-3-1.7b:free", "LiquidAI: LFM3-1.7B (free)", 262144, 0.0, 0.0)]]
OR_KNOWN = {m["id"] for m in OR_CATALOG if m["id"] != "liquid/lfm-3-1.7b:free"}
OR_SIGNIN = {"state": "idle", "message": None, "url": None, "since": 0, "pending": None}
# OpenCodeBackend.modelNames: the pool's OpenRouter ids.
MODEL_NAMES = r"openrouter/[A-Za-z0-9][A-Za-z0-9._-]{0,63}/[A-Za-z0-9][A-Za-z0-9._:-]{0,95}"


def or_public():
    return {k: OR_SIGNIN[k] for k in ("state", "message", "url", "since")}


def models():
    """OpenCodeBackend.pool in the mock: OpenCode's free models, then, while signed in to
    OpenRouter (the key not refused), the allowlist (OpenCode's effort levels where it knows them).
    No name says "(free)": every model is."""
    out = [dict(value=v, resolvedModel=v, family=v, displayName=n, description="OpenCode", supportsEffort=bool(lv), effortLevels=lv, legacy=False)
           for v, n, lv in OC_FREE]
    if not M.ADMIN["signed_in"] or M.ADMIN["auth"]["rejected"]:
        return out
    for i in M.ADMIN["settings"]["openRouterModels"]:
        if not i.endswith(":free"):  # free models only (OpenCodeBackend.pool)
            continue
        m = next((x for x in OR_CATALOG if x["id"] == i), None)
        v = "openrouter/" + i
        lv = ["low", "medium", "high"] if m and i in OR_KNOWN else []
        name = re.sub(r"\s*\(free\)$", "", m["name"].split(": ", 1)[-1]) if m else i
        ctx = m["context"] if m else 0
        desc = "OpenRouter" + (f" · {round(ctx / 1e5) / 10:g}M context" if ctx >= 1e6 else f" · {ctx // 1000}k context" if ctx else "")
        out.append(dict(value=v, resolvedModel=v, family=v, displayName=name, description=desc,
                        supportsEffort=bool(lv), effortLevels=lv, legacy=False))
    return out


def check_setting(k, v):
    """OpenRouterAllowlist's parse (strict): the setting's new value, or ValueError; None: not ours."""
    if k != "openRouterModels":
        return None
    if not isinstance(v, list) or not all(isinstance(x, str) and re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,63}/[A-Za-z0-9][A-Za-z0-9._:-]{0,95}", x) for x in v):
        raise ValueError("openRouterModels: a list of OpenRouter model ids")
    paid = [x for x in v if not x.endswith(":free")]
    if paid:  # the admin API saves only OpenRouter's free models
        raise ValueError(f"openRouterModels: only OpenRouter's free models (ids ending :free), not {paid[0]}")
    return list(dict.fromkeys(v))


def status():
    """OpenRouterServer.status: the sign-in's state in GET /api/admin/status."""
    return {"openrouter": dict(OR_SIGNIN)}


def signing_out():
    OR_SIGNIN.update(state="idle", message=None, url=None)


def page(h, parts, q):
    """OpenRouterServer.pageRoutes, and a fake OpenRouter sign-in page; True if it answered."""
    if parts[:2] == ["mock", "openrouter-auth"]:
        st = q.get("state", [""])[0]
        body = (f"<!DOCTYPE html><meta charset=utf-8><title>OpenRouter (mock)</title><h1>OpenRouter (mock)</h1>"
                f"<p>Allow OpenCarapace to use your account?</p><a id=allow href='/openrouter/callback/{st}?code=mock-code'>Allow</a>")
        h.send(200, body, "text/html; charset=utf-8")
        return True
    if parts[:2] == ["openrouter", "callback"]:
        if not M.is_loopback(h.client_address[0]):
            h.send(404, "Not found", "text/plain")
            return True
        ok = len(parts) == 3 and OR_SIGNIN.get("pending") and secrets.compare_digest(parts[2], OR_SIGNIN["pending"]) and q.get("code")
        if not ok:
            h.send(400, "<!DOCTYPE html><title>Not signed in</title><h1>Not signed in</h1><p>This sign-in link isn't valid (any more).</p>", "text/html; charset=utf-8")
            return True
        OR_SIGNIN.update(state="success", pending=None, url=None, since=M.now_ms())
        M.ADMIN["signed_in"] = True
        M.auth_clear()
        h.send(200, "<!DOCTYPE html><title>Signed in</title><h1>Signed in</h1><p>Signed in to OpenRouter. Return to OpenCarapace.</p>", "text/html; charset=utf-8")
        return True
    return False


def admin(h, method, p, q):
    """OpenRouterServer.adminRoutes: /api/admin/openrouter/…, with a fake OpenRouter."""
    if p == "start" and method == "POST":
        st = secrets.token_urlsafe(24)
        host = h.headers.get("Host") or f"127.0.0.1:{M.ARGS.port}"
        url = f"http://{host}/mock/openrouter-auth?state={st}"
        OR_SIGNIN.update(state="waiting", pending=st, url=url, message=None, since=M.now_ms())
        return h.send(200, dict(or_public(), url=url))
    if p == "cancel" and method == "POST":
        OR_SIGNIN.update(state="idle", pending=None, url=None, message=None)
        return h.send(200, or_public())
    if p == "check" and method == "POST":
        signed = M.ADMIN["signed_in"]
        key = {"label": "sk-or-v1-abc...xyz", "usage": 0.42, "limit": None, "limitRemaining": None, "isFreeTier": False} if signed else None
        return h.send(200, M.login_json(checked=signed, key=key))
    if p == "models" and method == "GET":
        qq = q.get("q", [""])[0].strip().lower()
        allowed = set(M.ADMIN["settings"]["openRouterModels"])
        free = [m for m in OR_CATALOG if m["free"]]  # the free ones only
        rows = [dict(m, known=m["id"] in OR_KNOWN, allowed=m["id"] in allowed) for m in free
                if (q.get("allowed", [""])[0] != "1" or m["id"] in allowed) and (not qq or qq in m["id"].lower() or qq in m["name"].lower())]
        return h.send(200, {"models": rows[:100], "total": len(free)})
    return h.err(404, "not found")


def turn(s, low, start):
    """The turns only OpenCode gives; True if [low] (the prompt, lowercase) named one."""
    if "overloaded" in low or ("busy" in low and "glm" in (s.model or "")):
        # OpenRouter's z-ai/glm-5.3:free answering 429 from its busy upstream pool (as in
        # the BLU's SSE through OpenCodeTranslator, testOpencarapace/resources/opencode/openrouter-overloaded-2.6.7.sse):
        # two retries with OpenRouter's words, then the app gives up (OpenCodeTranslator.RETRY_BUDGET).
        frames = [f for f in M.load_fixture("oc-openrouter-overloaded") if (f["msg"].get("event") or {}).get("type") != "result"]
        retry = next(f for f in frames if (f["msg"].get("event") or {}).get("subtype") == "retry")
        frames.append({"ms": retry["ms"] + 1500, "msg": dict(retry["msg"], event=dict(retry["msg"]["event"], attempt=3))})
        for f in frames:
            ev = f["msg"].get("event") or {}
            if ev.get("subtype") == "retry":
                ev["retry_at"] = M.now_ms() + 1500 * (ev["attempt"] - 1)
        M.replay_fixture(s, frames)
        M.sleep(1500, s)
        name = next((m["displayName"] for m in M.catalog_all() if m["value"] == s.model), s.model or "This model")
        M.result_event(s, f"{name} is busy right now. Pick another model and resend.", 0, "error", "provider.busy", True)
        M.finish(s, M.stats(s, 0, start, "provider.busy", "error", True))
        return True
    if "free limit" in low:
        # OpenCode's free models refused (OpenCodeTranslator: a `system/retry` from
        # session.retry.scheduled, then the `provider.free-limit` failure in plain words;
        # written from the translator's output). retry_at is set to now + 3 s.
        frames = M.load_fixture("oc-free-limit")
        for f in frames:
            ev = f["msg"].get("event") or {}
            if ev.get("subtype") == "retry":
                ev["retry_at"] = M.now_ms() + 3000
        M.replay_fixture(s, frames)
        M.finish(s, M.stats(s, 0, start, "provider.free-limit", "error", True))
        return True
    return False
