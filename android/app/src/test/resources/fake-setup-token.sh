#!/usr/bin/env bash
# A stand-in for `claude setup-token` under a pty (LoginFlowTest): ANSI noise, the sign-in URL as
# an OSC 8 hyperlink and as text, then waits for a code ending in CR. "good-code#state" prints a
# fake token; anything else fails like a wrong code.
printf '\033[?25l\033[2J\033[H\033[1mWelcome to Claude Code\033[0m\r\n'
printf 'Browser didn'"'"'t open? Use the url below to sign in (c to copy)\r\n\r\n'
printf '\033]8;;https://claude.ai/oauth/authorize?code=true&client_id=abc&state=xyz\007https://claude.ai/oauth/authorize?code=true&client_id=abc&state=xyz\033]8;;\007\r\n\r\n'
printf '\033[38;5;246mPaste code here if prompted >\033[39m '
IFS= read -r -d $'\r' code
if [ "$code" = "good-code#state" ]; then
    printf '\r\n\033[32m✓\033[39m Long-lived authentication token created successfully!\r\n\r\n'
    printf 'Your OAuth token (valid for 1 year):\r\n\r\n\033[1msk-ant-oat01-%s\033[0m\r\n\r\n' "$(printf 'A%.0s' $(seq 1 95))"
    printf 'Store this token securely.\r\n'
    sleep 5
    exit 0
fi
printf '\033[31mOAuth error: Invalid code. sk-ant-should-be-redacted\033[39m\r\n'
exit 1
