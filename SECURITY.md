# Security

## What the sandbox is, and isn't

Carapace and OpenCarapace run an AI coding agent with every permission granted, so the sandbox around each session is the boundary, not permission prompts. Android apps can't use Linux namespaces, so the sandbox is built in proot: each session can write only its own folders, sees and signals only its own processes, gets its own loopback address, and never sees the login token or API key. Only paired browsers reach the web UI, over HTTPS on the LAN; the app's admin page answers only inside the app.

It is **not** a boundary against a guest that sets out to escape. proot checks paths before the kernel acts on them, so a program racing symlink swaps against a syscall can reach the app's own files, and everything runs as one Android user. The isolation protects sessions from an agent's mistakes and from ordinary programs, for one owner's own devices. Don't pair devices you don't trust.

Details: [README → Security model](README.md#security-model-in-brief), [docs/design.md → Isolation](docs/design.md#3-isolation).

## Reporting a vulnerability

Please report security problems privately, through GitHub's private vulnerability reporting: the repository's **Security** tab → **Report a vulnerability**. Don't open a public issue for them.

Useful to include: the app (Carapace or OpenCarapace) and its version, the phone and Android version, what an attacker needs (a paired browser, code running in a session, a device on the LAN), and steps to reproduce.

In scope: getting out of a session in ways the limits above don't already describe, reaching another session, the login token or the OpenRouter key from a session, reaching the API or the admin page without pairing, and a page or site a session serves acting on the app's API. Problems in Claude Code, OpenCode or proot themselves belong to their projects.
