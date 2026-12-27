# Schedule (work in progress)

External kmet extension port of [pi-schedule](https://github.com/pungggi/pi-schedule)
v0.4.0 (MIT; original copyright notice retained in `LICENSE`). SCI host loading
and unload are verified. Native Jolt execution and subprocess races still need
verification before production use.

The `schedule` tool manages interval, daily-local-time, and one-shot jobs.
Kinds are `prompt`, `shell`, `notify`, and `message`; actions are `create`,
`list_active`, `list`, `cancel`, `enable`, `disable`, `run_now`, `history`, and `trust`.
`list_active` shows only jobs that can still fire; `list` adds paused and
finished ones.
See `src/skills/schedule/SKILL.md` for the tool workflow.

![schedule demo](demo.webp)

## Safety and persistence

- Jobs default to `session` scope: they fire only while the session that created
  them is open, and other kmet instances neither see nor run them. They return
  when that session is resumed; forks and clones do not inherit them. `project`
  and `global` jobs are shared: whichever open instance gets there first runs
  them. Jobs created before `session` scope existed keep their shared scope.
- kmet has no public session-id call, so `schedule.session` reads the host
  internal `kmet.app.extensions.core/get-session`. If the id is unknown (print
  and server modes, or a changed host), creating a session job is an error and
  existing ones do not fire.
- Session jobs live in `<agent-dir>/schedule/sessions/<session-id>.edn`, which
  is not removed when the session is deleted. Global jobs live in `<agent-dir>/schedule/schedules.edn`; project jobs in
  `<cwd>/.kmet/schedule.edn`. Runs use `runs.ednl`, trust uses `trusted.edn`.
- Project jobs never auto-fire until their canonical project root is trusted.
  Inspect project schedules before granting trust: shell jobs execute code.
  Explicit `run_now` bypasses that automatic trust gate.
- Shell jobs force `mutate`. Prompt tiers are `read_only`, `suggest`, and
  `mutate`. Strict read-only allows only known read tools plus schedule
  list/history; arbitrary execution tools are blocked.
- Privileges are reserved before submission and activated when the host consumes
  the exact registered prompt, whether it starts a run or is a follow-up drained
  into a live one. Prompts consumed together get the strictest of their tiers.
  An unrelated turn settling cannot discard a queued task's restriction;
  aborting the queue discards both.
- A shell timeout kills the command's whole process group. Without `setsid`
  (macOS) it kills the descendants found in the process table, which can miss
  children whose parent already exited.
- Persisted shell output is redacted. Transient agent context is not;
  do not assume redaction removes secrets from the session transcript.
- Persistence uses same-directory atomic replacement for stores and trust.
  Mutations read the latest row inside the lock: stale run completion preserves
  a concurrent disable and cannot resurrect a cancelled job. Creation caps
  are checked inside the insertion lock.
  Delivery locks and idempotency records reduce duplicate runs, but delivery
  and persistence are not transactional: this is not an exactly-once service.
- The scheduler only runs while kmet is running; it is not an OS service.

## Development

With the sibling `kmet` checkout available:

```sh
bb test
# From the kmet checkout:
bb lint ../kmet-extensions/extensions/schedule/src ../kmet-extensions/extensions/schedule/test
bb format-check ../kmet-extensions/extensions/schedule/src ../kmet-extensions/extensions/schedule/test
```

Tests use offline fake host APIs and artifacts under `target/`. From the kmet
checkout, verify isolated SCI loading without adding the extension to settings:

```sh
bb -e "(require '[kmet.app.extensions :as e]) (prn (e/load-extension! \"../kmet-extensions/extensions/schedule/src\")) (e/unload-all-extensions!)"
```

The extension artifact root is `src/` (it contains `extension.edn`), not the
outer development directory. No user settings are changed by this check.
