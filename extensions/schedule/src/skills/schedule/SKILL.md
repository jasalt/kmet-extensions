---
name: schedule
description: 'Schedule recurring agent tasks and actions — POLLS (CI / build / deploy / test / PR status), periodic checks, security reviews, version checks, reminders, scans. Owns the `schedule` tool (create / list_active / list / cancel / run_now / history) AND the design choices: kind (prompt/shell/notify/message), every-vs-dailyAt, tier (read_only/suggest/mutate), wakeOn for shell, missed-window policy, session/project/global scope, and how to write a self-contained prompt that survives as an isolated run. Use when the user wants to POLL, WATCH, or CHECK something repeatedly — "poll the CI/build/deploy/tests", "check every N minutes", "check periodically", "watch for", "watch the", "keep an eye on", "monitor", "ping me when", "alert me if", "tell me if X", "see if it is done yet", "wait until" — or says "every day", "hourly", "daily at", "schedule", "recurring", "periodic", "remind me", "cron", or wants automated / repeating agent work.'
---

# Schedule — recurring agent tasks

This skill drives the **`schedule`** tool. The tool is purely mechanical (it
stores and fires jobs). The *value* comes from choosing the parameters well
and writing a prompt that still makes sense when it fires with zero chat
context. That's what this file covers.

## How firing works (read this first)

What fires depends on **`kind`**:
- **prompt** — isolated agent turn (below)
- **shell** — runs `command` first (`bash -lc`); agent turn only if `wakeOn` says so
- **notify** / **message** — human-visible only; **no** agent turn

For **prompt** (and shell wakes), the job is an **isolated turn** — a brand-new
user message with **no prior conversation**. kmet injects a contract header,
then your instruction:

```
[scheduled-task]
runId: …  jobId: …  name: …  action: prompt  schedule: …  tier: read_only
## Task
<your prompt, verbatim>
## Contract
- Isolated run. Focus only on this task.
- If tools fail or data is missing, report it; do NOT invent findings.
- If nothing is actionable, say so (e.g. "No findings").
- Prefer evidence over unsupported claims.
- Don't touch other schedules.
PRIVILEGE: read_only   →  mutating tools are BLOCKED for this turn
```

Two consequences shape every decision below:

1. **Your prompt must be fully self-contained.** No "as we discussed". No
   references to earlier turns. State the goal, the scope, and the expected
   output in the prompt itself.
2. **Privilege is enforced structurally**, not just by wording. A fired turn
   literally cannot call the blocked tools (see the tier table). So pick the
   tier by what the task *actually needs to run*, not by vibe. Quiet shell /
   notify / message fires never enter the privilege stack.

Firing triggers: on **session start** when due (and the agent is idle), and
every **30 seconds** while a session stays open and the agent is idle. There
is **no background OS daemon** — jobs fire only while kmet is open.

## The tool at a glance

```
schedule
  action: create | list_active | list | cancel | enable | disable | run_now | history
  name          (create) short label
  kind          (create) prompt | shell | notify | message   (default prompt)
  prompt        (create) task/reminder text; optional shell follow-up
  command       (create, kind=shell) shell command via bash -lc
  wakeOn        (create, kind=shell) always | failure | success | never
  successPrompt / failurePrompt   (shell) outcome-specific agent text
  timeoutMs     (shell) default 60000, max 600000
  once          (create) one-shot delay ("10m"/"30s"), then terminate (xor every/dailyAt)
  maxRuns       (create) cap deliveries (ok+error) before auto-disable
  every         (create) "30m" | "2h" | "1d"   (xor dailyAt/once)
  dailyAt       (create) "09:00" local time   (xor every/once)
  scope         session | project | global   (default session)
  tier          read_only | suggest | mutate  (default read_only; shell forces mutate)
  missedWindow  catch_up_one | skip           (default catch_up_one)
  id            (cancel/enable/disable/run_now/history)
  limit         (history, default 10, max 50)
```

**Interval rules:** min `1m`, max `90d`; `once` allows seconds (`30s`) up to `90d`.
**Always `list_active` before `create`** to avoid duplicate jobs (no auto-dedup).
**Terminated jobs** (once fired / maxRuns reached) are disabled and skipped by due scans; re-enable clears the flag, or cancel + recreate.

## Decisions

### `kind` — what should fire?

| Want | kind | Notes |
|---|---|---|
| Agent does the work (review, summarize, draft) | **prompt** (default) | Isolated contract + tier enforcement |
| Run a command; wake agent only sometimes | **shell** | No model tokens on quiet success; use `wakeOn=failure` for CI |
| Nudge the human only | **notify** | UI/console; no agent turn |
| Drop a note into the session | **message** | Display-only custom message; no agent turn |

**Shell rules:**
- Requires `command`. Always stored as `tier=mutate`.
- `wakeOn` default: `always` if any follow-up text (`prompt` / `successPrompt` / `failurePrompt`) is set, else `never`.
- Prefer **`wakeOn=failure`** for polls (pipeline, deploy, tests) so green stays silent.
- Follow-up priority: `successPrompt` → `failurePrompt` → `prompt` → generic review text.
- **Never embed secrets in `command`** — it is stored verbatim (it must re-run) and is visible in `list`. Persisted shell *output* is scrubbed of common credential shapes, but the redaction is pattern-based, not a guarantee; use env vars or a credentials file.
- **Windows shell:** jobs run via Git Bash (MSYS) — the bare `bash` is ambiguous (PATH can resolve to the WSL launcher). Override the binary with `KMET_SCHEDULE_SHELL=/absolute/path/to/bash`.

Do **not** use `kind=shell` for open-ended investigation — use `kind=prompt` with `tier=mutate` so the agent chooses commands.

### Lifecycle — `once` vs recurring vs `maxRuns`

| Want | Use |
|---|---|
| Fire one time, then stop | **`once="10m"`** (relative; seconds allowed) |
| Recurring heartbeat / review | **`every`/`dailyAt`** (open-ended) |
| Bounded poll — stop after N checks | **`every` + `maxRuns=N`** |

A job that reaches its end state is **terminated** (`once` → one fire; `maxRuns` → after N deliveries, counting ok+error). Terminated = disabled + excluded from due scans. `run_now` refuses a terminated job (recreate instead); `enable` clears the flag to resume a `maxRuns` job.

### `every` vs `dailyAt`

| Want | Use | Examples |
|---|---|---|
| Relative cadence / heartbeat | `every` | polls, health checks, heartbeats: `30m`, `2h`, `1d` |
| A specific wall-clock time | `dailyAt` | morning reviews, end-of-day reports: `09:00`, `17:30` |

Rule of thumb: **polls → `every`; reports/reviews → `dailyAt`.** `dailyAt` is
local timezone and DST-safe.

### `scope`

- **session** (default): belongs to the session that created it. Fires only
  while that session is open, and again after it is resumed; other open kmet
  instances never see or run it. Forks and clones do not inherit it. Use for
  polls, reminders and anything tied to the current conversation. No trust gate.
- **project** and **global** jobs are **shared**: any open kmet instance may
  fire them, and you cannot choose which. Pass one of these explicitly when the
  job must outlive this session (daily reviews, standing checks).
- **project**: lives at
  `<project>/.kmet/schedule.edn`, tied to this repo. Use for anything
  repo-specific (security review, deps, tests). Launch kmet from the project
  root so the cwd is right. **Auto-fire requires trust**: a project file can
  arrive with a cloned repository, so project jobs only auto-fire after
  `schedule action=trust` (or an interactive create in that project). Note
  `.kmet/` is typically gitignored, so project jobs are machine-local, not
  team-shared.
- **global**: lives in `~/.kmet/agent/schedule/`, independent of any project.
  Use for cross-project / personal reminders and checks. Global jobs
  auto-fire without the trust gate.

### `tier` — pick by what the task must *run*

| Tier | Tools blocked on the fired turn | Use when |
|---|---|---|
| **read_only** (default) | everything except the known-read allowlist (`read`, and the opt-in `grep`/`find`/`ls`) — **`bash`**, **`run_code`**, **`clojure_eval`**, unknown tools all fail closed | Read/search/analyze only. **Cannot run shell commands or scripts.** |
| **suggest** | `bash`, `run_code`, `clojure_eval` | Drafting patches or proposals in-message (edit/write allowed) but not executing shell. |
| **mutate** | none | The task must change files **or run shell** (`git`, `npm`, `gh`, scripts). This is the **only** tier that allows `bash`; use sparingly — it runs unattended. |

> ⚠️ The biggest gotcha: a task that needs the **shell** (e.g. `npm outdated`,
> `git log`, running a script) **must be `tier="mutate"`**. Both `read_only`
> **and** `suggest` block `bash` **and** `run_code` — `suggest` only unlocks
> `edit`/`write` for drafting, it does **not** unlock the shell. Default to
> the **lowest tier the task can actually succeed at.** A fully-blocked batch
> ends the turn early (no wasted retry).

### `missedWindow` — what happens when a fire is overdue

- **catch_up_one** (default): fire once for the missed slot, then reschedule.
  Right when you don't want to miss a beat (reviews, reports).
- **skip**: only fire if still within grace (interval: `max(2×tick, 25% of period)`,
  capped at 15m; daily: 1h); otherwise roll forward **without firing**. Right
  when stale results are useless (hourly status polls, heartbeats).

## Writing the prompt (the part that matters)

Each fire is isolated, so the prompt is the whole brief. Checklist:

- **Goal in one line.** What is this run trying to produce?
- **Scope & inputs.** Which files/paths/packages/commands? Don't assume cwd context.
- **Expected output.** "Summarize findings", "list outdated packages with current→latest", "report No findings if clean".
- **Constraints.** "Focus only on `src/auth/`", "ignore devDependencies".
- **Escape hatch.** Tell it to say "No findings" when there's nothing — otherwise the model may fabricate to seem useful.

Good prompt (self-contained):

```
Review the code in src/auth/ for security issues (injection, auth bypass,
secrets). Summarize concrete findings with file:line. If none, reply exactly
"No findings". Do not modify anything.
```

Bad prompt (depends on context that won't exist):

```
check the thing we talked about and tell me if it's still broken
```

## Recipes

**`kind=prompt` + `read_only` — pure read/search, no shell (no `git`/`npm`/`gh`):**

```text
# Daily STATIC security review of auth code (no git → read_only is valid)
schedule action=create name="security-review"
  prompt="Review the code under src/auth/ for security issues (injection, auth bypass, exposed secrets). Cite file:line. If none, reply 'No findings'. Do not modify anything."
  dailyAt="09:00" scope="project" tier="read_only"

# Daily scan for hardcoded secrets across src/ (read/search only)
schedule action=create name="secret-scan"
  prompt="Search src/ for hardcoded secrets, API keys, passwords, and credentials. List each hit as path:line with the token redacted. If none, reply 'No findings'."
  every="1d" scope="project" tier="read_only" missedWindow="catch_up_one"
```

**`kind=shell` — direct command, wake only when useful:**

```text
# Poll CI every 5m; wake agent only on failure (quiet when green)
schedule action=create name="ci-poll" kind="shell"
  command="gh run list --limit 1 --json conclusion -q '.[0].conclusion'"
  wakeOn="failure"
  failurePrompt="Latest CI run failed. Inspect jobs/logs and propose or apply fixes."
  every="5m" missedWindow="skip"

# Run tests later and always review output
schedule action=create name="test-pass" kind="shell"
  command="npm test"
  wakeOn="always"
  prompt="Review this test output. If failed, fix; if passed, summarize."
  every="1d" scope="project"
```

**`kind=notify` — human reminder, zero agent tokens:**

```text
schedule action=create name="stretch" kind="notify"
  prompt="Stand up and stretch for 2 minutes." every="1h"
```

**`kind=prompt` + `mutate` — agent must drive the shell:**

```text
# Daily dependency check — agent runs `npm outdated`, so tier=mutate
schedule action=create name="pkg-outdated"
  prompt="Run `npm outdated` for prod deps. Report meaningful updates as current→latest with a one-line rationale. If nothing meaningful, reply 'No findings'."
  every="1d" scope="project" tier="mutate" missedWindow="skip"

# Morning standup prep — reads git log, so tier=mutate
schedule action=create name="standup-prep"
  prompt="Read recent git log (last ~2 days) and draft 3 standup bullets: done, next, blockers. One line each."
  dailyAt="09:15" scope="global" tier="mutate"
```

## Guardrails & verification

- **Limits:** max 50 jobs per scope; max 10 creates/minute; max 5 fires at
  session start, 3 per tick. Creating a tight loop (e.g. `every 1m`) will spam
  the session — don't.
- **Verify a job works before trusting it:**
  - `schedule action=run_now id=<id>` — fires once immediately and reports the
    **actual** status (`ok` / `locked` / `error` / `skipped`), never fake success.
  - `schedule action=history id=<id>` — append-only forensic trail of past runs.
  - `schedule action=list_active` — jobs that can still fire: next/last run, run
    count, last status. Use this by default.
  - `schedule action=list` — the same plus paused and finished jobs; use it to
    find one to re-enable or cancel.
- **Privilege failures are silent-ish.** If a `read_only` job tries to run
  `bash`, the call is blocked and the run likely errors. Check `history` if a
  job's `lastStatus` is `error`.
- **Stop noise:** `action=disable` pauses a job (keeps it); `action=cancel`
  deletes it. Don't leave noisy jobs running.
- **Storage:** session jobs in `~/.kmet/agent/schedule/sessions/<session-id>.edn`,
  global jobs in `~/.kmet/agent/schedule/schedules.edn`, project
  jobs in `<project>/.kmet/schedule.edn`, run history in
  `~/.kmet/agent/schedule/runs.ednl`. A corrupt store is quarantined (renamed
  `*.corrupt-<ts>`), never silently wiped.
