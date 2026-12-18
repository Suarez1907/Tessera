# Chat sessions API contract (P16b backend, P16c Android)

This is the shared contract for the conversational agent. The vps-runner side (P16b,
`ConversationalChatEngine`) and the Android side (P16c, `ChatViewModel` + `ChatScreen`)
are built against this page in parallel. Change this page in the same PR as any change
to the wire format.

The user writes in plain Turkish or English. For each message the engine decides one
route: answer directly, research the web, read the repo, or start a coding job. The
client shows the answer as it streams and never has to pick the route itself.

## Conventions

- Same server, port and auth as `/v2/jobs`: `Authorization: Bearer <runner token>`.
  A missing or wrong token gets `401` with `{"ok": false, "error": "..."}`.
- JSON bodies are UTF-8. Responses carry `"ok": true|false`.
- Streams use the same SSE framing as `GET /v2/jobs/{id}/events`:
  `id: N\nevent: <type>\ndata: <json>\n\n`, `: keepalive` comments, and replay of every
  event with an id above `Last-Event-ID` after a reconnect.
- Times are epoch milliseconds (`...AtMs`). Money is USD as a number (`costUsd`).
- Secrets never appear in any event. Tool output passes the same redaction as job logs.

## Endpoints

### `POST /v2/chat/sessions`

Creates a session.

Request:

```json
{
  "repo": "Suarez1907/Tessera",
  "baseBranch": "main",
  "modelProfile": "default",
  "maxBudgetUsd": 0.35
}
```

All fields are optional. `repo` is needed only for repo reads and coding jobs.
`maxBudgetUsd` caps the whole session, chat turns and any job it starts included.

Response `201`:

```json
{ "ok": true, "sessionId": "chat-1a2b3c4d5e6f", "createdAtMs": 1797627000000 }
```

### `POST /v2/chat/sessions/{sessionId}/messages`

Sends one user message. Returns at once; the answer arrives on the event stream.

Request:

```json
{ "text": "Bu repoda 429 hatasında yedek modele geçiliyor mu?", "clientMessageId": "a1" }
```

`clientMessageId` is chosen by the client and echoed back on every event of that turn,
so a retried send is not answered twice (the server ignores a repeated id within a
session).

Response `202`:

```json
{ "ok": true, "turnId": "turn-7", "clientMessageId": "a1" }
```

Only one turn runs at a time. A message sent while a turn is running gets `409` with
`{"ok": false, "error": "turn_in_progress", "turnId": "turn-6"}`.

### `GET /v2/chat/sessions/{sessionId}/events`

The session's SSE stream, for every turn. Supports `Last-Event-ID`.

### `GET /v2/chat/sessions/{sessionId}`

Returns the session's messages so far, for redrawing the screen:

```json
{
  "ok": true,
  "sessionId": "chat-1a2b3c4d5e6f",
  "messages": [
    { "role": "user", "text": "...", "turnId": "turn-7", "atMs": 1797627000000 },
    { "role": "assistant", "text": "...", "turnId": "turn-7", "route": "repo_read", "atMs": 1797627004000 }
  ],
  "costUsd": 0.004,
  "lastEventId": 42
}
```

### `POST /v2/chat/sessions/{sessionId}/cancel`

Stops the running turn. A coding job the turn already started keeps running and can be
stopped through `/v2/jobs`. Response `200` `{ "ok": true }`.

## Routes

The engine picks exactly one route per turn and says so in `route_decided`.

| route | what the engine does | tools allowed |
|---|---|---|
| `chat` | answers from the conversation alone | none |
| `web_research` | searches and reads pages, answers with sources | `web_search`, `web_fetch`, browser read tools |
| `repo_read` | reads the repo without changing it | read-only repo tools (`read_file`, `grep`, batch reads, repo map) |
| `coding_job` | starts a normal `/v2/jobs` job and reports on it | job start, then job events |

`coding_job` asks first. The engine sends `confirmation_required` and starts nothing
until the client posts the user's answer (below). Every other route runs at once.

### `POST /v2/chat/sessions/{sessionId}/confirm`

```json
{ "turnId": "turn-8", "accept": true }
```

`accept: false` ends the turn with a short assistant message. No answer within
10 minutes ends the turn the same way.

## Event types

Every `data` object has `turnId` and `clientMessageId`.

| event | data (besides `turnId`, `clientMessageId`) | client shows |
|---|---|---|
| `turn_started` | `atMs` | typing indicator |
| `route_decided` | `route`, `reason` (one short line) | small route chip |
| `tool_call` | `tool`, `summary` (one line, no secrets), `callId` | "searching…", "reading file…" row |
| `tool_result` | `callId`, `ok`, `summary`, `sources?` (list of `{title, url}`) | collapses the row |
| `delta` | `text` (append to the current assistant message) | streamed answer text |
| `confirmation_required` | `action: "start_coding_job"`, `prompt`, `branch`, `estimatedBudgetUsd` | approve / decline buttons |
| `job_started` | `jobId`, `branch` | link to the job |
| `job_progress` | `jobId`, `status`, `message` | status line under the message |
| `message_done` | `text` (full final text), `sources?`, `costUsd` | replaces the streamed text |
| `turn_error` | `code`, `message` | error bubble with retry |
| `turn_done` | `costUsd` (turn total), `atMs` | hides the typing indicator |

Every turn ends with exactly one `turn_done`, after `message_done` or `turn_error`.
`turn_error.code` is one of `budget_exceeded`, `model_unavailable`, `tool_failed`,
`cancelled`, `timeout`, `internal`.

## Limits

- `text` up to 16,000 characters; longer gets `413`.
- At most 20 tool calls per turn; then the engine answers with what it has.
- A session ends after 24 hours without a message. Its events stay readable for 7 days.
- Turns use the planner fallback chain, so a 429, 5xx or `model_not_found` on one model
  moves to the next instead of failing the turn.

## Android notes (P16c)

- Keep one SSE connection per open session; reconnect with the last seen event id.
- Use `clientMessageId` to match streamed events to the bubble the user just sent.
- Show `confirmation_required` as two buttons; send `/confirm` with the user's choice.
  Never confirm on the user's behalf.
- `sources` render as tappable links under the answer.

## Implementation notes (vps-runner, P16i)

What the live server does where it differs from, or goes beyond, the sections above:

- Session ids are `chat-` plus 12 hex characters. Sessions written earlier with bare UUID ids are still readable.
- `GET /v2/chat/sessions?limit=N` lists sessions, newest first (default 50, max 200).
- `route_decided` is emitted at the first tool call, or before the answer when there is no tool call. The
  engine does not pick the route before tools run, so the route comes from the first tool used.
- Answers are not token-streamed. The server sends one `delta` with the full text, then `message_done`.
- `costUsd` is always `0.0`. `maxBudgetUsd` is stored with the session but not enforced yet, and
  `confirmation_required.estimatedBudgetUsd` is that value or `null`.
- Confirm answers with no pending coding job return `409 {"ok": false, "error": "no_pending_confirmation"}`.
  A confirm for an unknown session returns `404`.
- `POST .../cancel` with no running turn returns `200` with `"cancelled": false`. Cancel takes effect at the next
  model or tool boundary. A model call that is already running finishes, and its answer is dropped.
- Events are kept in `<id>.events.jsonl` beside the session file, so `Last-Event-ID` replay survives a restart.
  The 24-hour idle end and 7-day retention are not implemented yet.
- The chat model is one OpenAI-compatible endpoint configured by `TESSERA_CHAT_BASE_URL`, `TESSERA_CHAT_API_KEY`
  and `TESSERA_CHAT_MODEL`. The planner fallback chain is not used. Without the three variables, a turn ends with
  `model_unavailable`, and `start_coding_job` is not offered.
- A confirmed coding job runs with the chat model as its `planner` and `worker` bindings, on a new branch
  `feat/chat-<12 hex>` from the session's `baseBranch` (default `main`). The job goes through the same validation
  and duplicate rule as `POST /v2/jobs`.
- `web_search`, `web_fetch` and `browser_open` are offered only when the host registers an implementation.
  Otherwise the model gets an "unavailable" tool result.
