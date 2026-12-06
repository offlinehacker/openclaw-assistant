# Hermes response compatibility investigation

Investigated 2026-12-06. No application code changed; no backend requests or SSH performed by this investigator.

## Scope and revision evidence

- Existing `/tmp/opencode/hermes-src` remote is public `https://github.com/NousResearch/hermes-agent`; initial checkout HEAD was `2bd378ed1b8d6bf2192cb26e0a55ff3091e6bd19` (committed 2026-11-05), about one month stale.
- Anonymous HTTPS fetch refreshed remote refs without changing that checkout. Public main HEAD was `176cdc802191d29e6128661bf8235d99a8931c1a`, committed 2026-12-05 23:59:37 -05:00.
- During investigation, the coordinating agent reported deployed revision **`a6d60eda2aa6d0bf59189a79647ca8e35600a141`**. Its Git author date is 2026-12-01 16:45:55 -08:00 and commit date 2026-12-01 20:20:31 -08:00. The source findings below were checked against this exact revision, not inferred from latest main. Deployment identity is supplied by the coordinating agent, not independently verified here.
- This is a source/protocol comparison, not a live reproduction. Backend completion versus client disconnection timing still needs the coordinating agent's trace.

## Highest-confidence cause: JSON null interpreted as terminal finish reason

At the reported deployed revision, the chat SSE writer unconditionally starts with:

```text
data: {"id":"chatcmpl-…","object":"chat.completion.chunk",…,
       "choices":[{"index":0,"delta":{"role":"assistant"},"finish_reason":null}]}

```

Its `_chunk` helper includes `finish_reason` even when its value is `None`; the role-only first frame precedes every content delta. [Pinned source, lines 1168–1174](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_openai_routes.py#L1168-L1174).

Android `app/src/main/java/com/openclaw/assistant/backend/HermesApiServerClient.kt`:

- Lines 360–364: when the chunk contains no content token, any non-null `finish` returns `AgentEvent.Completed(collected.toString())`.
- Line 404: `contentOrNullSafe()` uses `try { content }`, which does **not** make JSON null into Kotlin null.
- Official serialization documentation explicitly states that `JsonNull.content` is the **string `"null"`**, whereas `contentOrNull` returns null: [official API reference](https://kotlinlang.org/api/kotlinx.serialization/kotlinx-serialization-json/kotlinx.serialization.json/-json-primitive/content.html). Context7 documentation was consulted before checking this library behavior.
- Therefore the normal initial role frame maps to `Completed("")`; lines 213–214 immediately return from the flow and close the response before later text is consumed. Reasoning-only chunks with null finish reasons have the same issue.

**Action:** use actual null-aware primitive extraction, and regression-test role-only and reasoning-only chunks with explicit JSON-null finish reasons followed by real text and a terminal frame. This is a concrete client compatibility defect, not evidence that upstream recently broke the protocol. Blame attributes the existing role-frame/wire shape to `bfc48f8089` (2026-09-02); do not label it a December change.

## JSON fallback: client gap exists, upstream switch not established

Android chooses its parser solely from the **requested** `stream` flag (lines 202–219), never from the response Content-Type. A successful JSON `chat.completion` body received after `stream:true` is fed into `SseParser`, ignored as non-SSE lines, and EOF produces `Completed("")`. Non-streaming extraction already handles `choices[0].message.content`, but is unreachable in that case.

However, the reported deployed upstream handler explicitly coerces the request's `stream` value and branches to `_write_sse_chat_completion` when true ([lines 886 and 966–1008](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_openai_routes.py#L886-L1008)). The successful JSON completion response is in its non-streaming branch ([lines 1045–1064](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_openai_routes.py#L1045-L1064)).

**No source evidence found that this revision normally changes successful `stream:true` chat requests into JSON completions.** Treat response-type fallback as defensive compatibility work, not the proven incident cause. Confirm actual response headers/body before attributing this to Hermes or a proxy. Pre-stream errors may return JSON with non-2xx status; Android already checks HTTP status.

## Runs events: replay + live feed, not a finite snapshot

At the reported deployed revision:

- `_RunStream.attach()` registers a live subscriber and returns retained events newer than the cursor; backlog limit is 1000 events. [Pinned source, lines 191–234](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_runs.py#L191-L234).
- `/v1/runs/{id}/events` reads `Last-Event-ID` or `last_seq`, sends `: open`, replays retained events, then waits for live events with keepalive comments. A finished run can replay and close immediately. The connection is **not just a snapshot**. [Pinned handler, lines 1282–1372](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_runs.py#L1282-L1372).
- Frames use `id: <sequence>` and a JSON payload containing `seq`, `event`, `run_id`, `timestamp`, and event-specific fields. `_run_event` constructs the JSON event discriminator ([lines 251–253](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_runs.py#L251-L253)).
- Text is `{"event":"message.delta",…,"delta":"…"}`. Final output is `{"event":"run.completed",…,"output":"…","usage":…}`; final output can exist even without deltas. Android supports these fields. [Execution code](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_runs.py#L1093-L1217).
- Terminal statuses include `run.failed`, `run.cancelled`, and `run.interrupted`. Android handles the first but not the latter two; it then reports success at EOF. Approval requests, queued handoff events, and replay truncation are also not completion.
- Overflow, transport errors, and a queued handoff can end this subscription without proving the run completed. Android currently converts **every EOF** to `Completed(collected)` (line 278), without polling status, reconnecting with a cursor, or checking for a terminal event.

**Action:** preserve sequence IDs, recover after `replay.truncated`/unexpected EOF using `GET /v1/runs/{id}`, distinguish cancelled/interrupted/failed from completion, and never retry POST merely because the event connection closed. Pollable status includes final `output` ([projection source](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_authority_runs.py#L68-L97)).

## Actual upstream changes and dates

Dates below are author dates unless a separate commit date is shown; they are not deployment dates.

| Date | Upstream change | Compatibility significance |
|---|---|---|
| 2026-09-24 | [`e42b61be43`](https://github.com/NousResearch/hermes-agent/commit/e42b61be434cdb620b964837108091169554eb28): emit final response on chat SSE when no deltas streamed | Fixes an upstream empty-stream case in recovery paths. Present in reported deployed source; Android must stay connected past the first frame to receive fallback text. |
| Authored 2026-09-05; committed 2026-09-25 | [`52a2835136`](https://github.com/NousResearch/hermes-agent/commit/52a2835136d44896427a20b97103cffefacb94aa): fan out and replay run SSE events | Adds retained sequence/cursor replay and per-subscriber queues. Not a change to finite snapshots. |
| 2026-10-22 | [`8397dafbcc`](https://github.com/NousResearch/hermes-agent/commit/8397dafbcc85ed27d8b9ec4ed970158fe5520389): budget-exhausted chat reports `length`, not `cancelled` | Terminal reasons must distinguish partial output and failure from ordinary `stop`; does not justify ending on JSON null. |
| 2026-11-14 | [`dbbd1d0f48`](https://github.com/NousResearch/hermes-agent/commit/dbbd1d0f48): redact agent errors in streamed chat completions | Actual recent chat API change; changes error sanitization, not first-frame schema or transport selection. |
| 2026-12-01 | [`a35e9b464e`](https://github.com/NousResearch/hermes-agent/commit/a35e9b464e), [`6a0961befe`](https://github.com/NousResearch/hermes-agent/commit/6a0961befe): queued cold-start shutdown and API worker count fixes | Executor/shutdown lifecycle corrections; source does not establish a successful-response format change. |

## Verified follow-up: `default` means different things on Chat and Runs

The coordinating agent's live reproduction at reported deployed revision `a6d60eda2a` established:

- Chat Completions with `model:"default"` returned `HERMES_OK`, starting with the role-only/null-finish frame described above.
- Native Runs with `model:"default"` emitted `run.failed` after approximately 1.7 seconds, reporting provider HTTP 400: `Model default isn't included in OpenCode Go`.
- `/v1/models` advertised only `hermes-agent`.

The source explains this difference; **`default` is not a universal Hermes model alias**:

| Request model | Chat Completions, bare-model passthrough disabled | Native Runs |
|---|---|---|
| `"default"` | No configured alias → ignores bare model and uses gateway default | No configured alias → forwards literal `default` as `requested_model` |
| Omitted | No explicit model override; uses gateway default | No explicit model override; uses configured/session runtime |
| `"hermes-agent"` when that is the advertised virtual model | Suppresses literal provider-model override; gateway default unless an explicit alias route applies | Same virtual-model suppression; configured/session runtime unless an alias route applies |

Primary evidence at the deployed revision:

- [`api_server.py` lines 1060–1069](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server.py#L1060-L1069): `direct_model_requests` defaults to false for OpenAI-compatible surfaces; native Runs always honors explicit model requests.
- [`api_server_openai_routes.py` lines 785–799](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_openai_routes.py#L785-L799): Chat passes `allow_bare_model=self._direct_model_requests`.
- [`api_server_runs.py` lines 833–838](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_runs.py#L833-L838): Runs calls the same override extractor without changing its `allow_bare_model=True` default.
- [`api_server_request_options.py` lines 51–78](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server_request_options.py#L51-L78): a nonblank model becomes `requested_model` unless it equals `virtual_model`, and either provider or bare-model allowance is enabled.
- [`api_server.py` models handler](https://github.com/NousResearch/hermes-agent/blob/a6d60eda2aa6d0bf59189a79647ca8e35600a141/gateway/platforms/api_server.py#L2314-L2329): inventory contains the virtual model and configured route aliases, not an implicit `default` entry.

**Client recommendation:** omit `model` when configuration is unset/blank instead of manufacturing `"default"` (currently `modelName` and both request builders do this). If existing UI/persisted `"default"` values mean “use server default,” normalize that sentinel to omission too, unless the user deliberately selected an advertised alias literally named `default`. Keep explicit real model IDs and advertised aliases intact. Hardcoding `hermes-agent` is less robust than omission because the virtual model can be overridden/profile-specific. A real user-selected model may also behave differently on Chat if bare-model passthrough remains disabled.

Only the `default` failure/success pair above was live-tested by the coordinating agent; omitted/virtual-model behavior is verified from source, not claimed as an additional live test. With session continuation, omission does not necessarily reset an already selected session model.

This is a **second independent compatibility defect**: the JSON-null fix addresses immediate empty Chat output; it does not fix a Runs request that explicitly selects the nonexistent provider model `default`.

## Minimal confirmation checklist

1. Replay the pinned initial role-only chunk into the actual Android mapper: it must **not** emit completion.
2. Capture only redacted status, Content-Type, event names, finish reasons and timing from the incident endpoint. Do not retain authorization headers, tool arguments, or full transcripts.
3. If response is JSON despite requesting streaming, parse that body directly; do not silently produce empty success or repeat the user turn.
4. If Runs SSE closes without a terminal event, poll the existing run ID and recover its output/status rather than declaring success.
