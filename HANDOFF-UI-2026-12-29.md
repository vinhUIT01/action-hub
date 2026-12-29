# Handoff: Action Hub UI redesign + notification ordering (2026-12-29)

Owner Morton. Secretary: Muse. Coder: ChatGPT Codex (workspace Đức Mạnh).
Model tiering (in task text): architect/reviewer/planner xhigh, executor medium; after root cause planner high, coder medium.

## Problems (owner words)
- App UI ugly.
- Notifications not clearly sorted: unclear which came before/after.
- Websocket status UI also unclear.

## Scope
1. Android app (`android/`): redesign main UI (status, config, levels) clean/modern; add notification history list sorted newest-first with clear timestamps (relative + absolute), kind badge/color (approval/manual/decision/info/test), unread/read state, grouping by day. Persist history locally.
2. Websocket UI: clear connection state (connected/connecting/reconnecting/offline), last connected time, last alert time, reconnect count/next retry, latency of last ACK if available.
3. iOS app is separate repo vinhUIT01/action-hub-ios — mirror history/sort + status UI there if environment allows, else leave checkpoint note.
4. Worker: only if needed for ordering (server ts + monotonic seq). Do not break protocol: hello/deviceId/since replay, __ping/__pong, ack, kinds/levels, dedupe by id.

## Invariants
- Never rotate APP_TOKEN/RELAY_TOKEN/VAPID. Upgrades must not lose secret/config or force re-entry (Android config+token preserved on reinstall; iOS backup outside container).
- No secrets/personal hub URL in repo. Alert payloads minimal, bell only.
- Levels unchanged: approval loud, manual/decision vibrate/sound, info/test silent.
- Bring-your-own-AI/model-agnostic, plain HTTP JSON API.

## Loop
Plan -> design -> execute -> verify in chunks, one PR per chunk. Build in CI/env, demo with screenshots. Leave checkpoint file updated each chunk so a limit stop can resume in same task. Work to usage limit; secretary resumes same task on renewal.

## Done when
- PRs merged-ready with CI green, screenshots of new UI + sorted history + websocket status, tests pass, upgrade-preserves-config verified in code/tests.
