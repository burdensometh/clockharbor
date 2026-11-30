# ClockHarbor

ClockHarbor is a Kotlin/JVM scheduler for persistent civil-time triggers. A schedule binds a cron rule, a versioned set of timezone transitions, a local-time policy and a controlled action. The service records what was due, what workers claimed and what actually fired. The receipts expose planned UTC, actual UTC and the unique ID of the committed effect.

## Build and run

Use JDK 21 and Gradle 8.10.2. The demo uses Python 3 and its SQLite module.

```sh
gradle --console=plain clean test installDist
bin=build/install/clockharbor/bin/clockharbor
"$bin" init --home var/state --profile configs/profile-wall-v1.json
"$bin" serve --home var/state --profile configs/profile-wall-v1.json
```

Run the worker in a separate process against the same state directory.

```sh
build/install/clockharbor/bin/clockharbor worker --home var/state --name worker-a --continuous
```

The default network address is `http://127.0.0.1:32870`. Choose port zero to let the kernel assign a port. The service prints its address on startup. All state is local to the supplied directory. Initialize a new directory once. Reopening preserves the time mode, pending window and claims. A manual deployment needs `POST /v1/advance` and `POST /v1/tick`; a wall clock deployment ticks automatically.

A worker can also handle a bounded number of jobs using `--tasks` and an optional idle wait using `--idle-ms`. It spawns the built-in `record` action in a separate JVM. The action writes controlled data to an independent SQLite effect ledger. The application exposes no arbitrary command or external callback execution.

## Publish a schedule

Register a timezone artifact with `POST /v1/zones`, then pass its returned `zoneId`, `version` and `sha256` to `POST /v1/schedules`. To install both together, submit a `clockharbor-seed-v1` document with `expectedPublication`, `zones` and `revisions` via `POST /v1/seed` or the `seed` command. All seed entries commit together after the publication compare-and-swap. Mutating HTTP requests require the numeric loopback host and `X-ClockHarbor-Control: 1`. Requests with a body use `Content-Type: application/json`.

A schedule revision contains these fields.

```json
{
  "scheduleId": "morning-check",
  "expectedRevision": 0,
  "effectiveAt": "2024-03-10T06:55:00Z",
  "cron": "30 2 10 3 *",
  "zoneId": "Fixture/HarborWest",
  "zoneVersion": "fixture2024a",
  "zoneSha256": "e1e1702fea364c2095ea27ee1fc0edb196f2ff803fbaa934ba07880d7787c419",
  "gapPolicy": "SHIFT_BY_GAP",
  "foldPolicy": "BOTH",
  "lateness": {"mode": "MAX_AGE", "maxAgeMillis": 120000},
  "action": {"id": "record", "subject": "morning-check", "text": "fixture"},
  "retry": {"maxAttempts": 3, "delayMillis": 1000}
}
```

This example matches the start clock in the demo profile. For wall clock runs, choose a future UTC minute and a timezone artifact that covers it. Registering an already known zone and version with identical content is idempotent. A matching version with different content is rejected. Use the actual installed provider version to freeze a timezone from the JDK.

```sh
"$bin" zone-versions --zone America/New_York
"$bin" freeze-zone --zone America/New_York --version VERSION --from 2024-01-01T00:00:00Z --until 2025-01-01T00:00:00Z > var/zone.json
"$bin" zone --file var/zone.json
```

## Scheduling contracts

- Cron has five fields in minute, hour, month day, month and weekday order. Weekdays are 0–6 with Sunday 0. Lists, ranges and stepped ranges or wildcards are supported. Bare `*` is unrestricted. Restricted month-day and weekday fields are ORed. A nonexistent day of month contributes no label. Local labels are minute aligned and use Gregorian civil dates from 2000 through 2099.
- The selected immutable revision owns projections whose resolved UTC falls in its half-open activation interval. A gap policy can skip a label or shift it by the offset difference. The skip record is anchored at the transition with no time eligible for firing. Fold ordinals are assigned across the two distinct UTC instants before policy selection. Two labels shifted to one instant remain two separate occurrence keys.
- The planner freezes its UTC interval, publication cutoff and effective as-of time when it opens a sweep. Each page atomically commits occurrence rows and its full ordered cursor. Only a completed window advances coverage. The `MAX_AGE` policy records a skip for a due instant strictly older than the as-of time minus the configured age. Zone coverage failure leaves the last complete frontier in place. Install a new revision with broader coverage before the current artifact's coverage ends.
- Claims are assigned in earliest due order with deterministic ties among currently eligible rows. A lease expires at its deadline. The current token fences renewals, worker authorization and ordinary completion. A known no-effect result follows the bound retry policy. A missing or uncertain reply can be reconciled with the independent effect ledger. The token and effect are checked with a consistent lock order. The same occurrence and action produce at most one committed effect, even if an earlier worker exited around the commit.
- A persistent drain closes admission for new work, retries and takeovers. It allows existing valid claims to complete or renew and accepts trusted effect evidence. Repeating a drain request ID reports the original epoch without closing a subsequently reopened gate. Explicit resume compares the current epoch and opens the next one. Timeout reports remaining in-flight keys and keeps the gate closed. The planner can still materialize new rows while drain is closed.

### Controlled action contract versions

The bound `record` action carries an explicit parameter contract version. Version 1 is the frozen legacy contract: its action object has exactly `id`, `subject` and `text`, and the action digest is the SHA-256 of those three fields with no version mentioned. Every v1 archive ever written therefore replays with its original digest, occurrence binding, pending effect and receipt identity; none of those are re-derived under a newer contract.

A revision that binds version 2 (or any later supported contract) publishes an action object that also includes `contractVersion`. The version is part of the canonical encoding, so two actions with identical `id`, `subject` and `text` under different contracts have different digests and can never be mistaken for the same binding, share a pending effect, or share a receipt. Each revision is executed under the contract version it was published with. An action object that omits `contractVersion` reads back as the legacy v1 contract, which keeps older archives readable on their own.

Publication is all-or-nothing with respect to contract versions. A single unsupported `contractVersion` anywhere in a batch rejects the whole batch before any entry commits, so no other legal revision in that batch activates and no zone is installed. An unsupported version is never accepted at publish time and never loads from a stored revision.

The logical clock persisted by each state directory never moves backward. Real execution writes wall-clock time in the effects ledger. Virtual time is only for scheduling and tests.

## Observation endpoints

| Request | Result |
| --- | --- |
| `GET /v1/status` | Clock, covered frontier, publication, open window, counts and drain epoch |
| `GET /v1/schedules`, `GET /v1/zones` | Known revisions and bound artifacts |
| `GET /v1/preview?schedule=ID&from=UTC&until=UTC` | Projected future occurrences without creating work |
| `GET /v1/trace?schedule=ID&nominal=LOCAL` | Candidate decisions by bound publication, including fold and revision exclusion |
| `GET /v1/occurrences`, `GET /v1/occurrence?key=KEY` | Due, skipped and terminal rows, with attempt history for a single key |
| `GET /v1/receipts` | Durable receipt-observation order with a pinned high-water mark |
| `GET /v1/timeline?from=UTC&until=UTC` | Actual fire order, with a half-open time range and deterministic ties |
| `GET /v1/events` | Durable, filtered journal of publication, window, claim, receipt and drain transitions |
| `GET /v1/dispatch`, `GET /v1/window?id=N` | Coverage lag, eligible work, retry and lease delays, or counts by window |
| `POST /v1/advance`, `POST /v1/tick`, `POST /v1/reconcile` | Explicit clock sampling, planner steps and evidence recovery |
| `POST /v1/drain`, `POST /v1/resume` | Claim barrier and expected-epoch resume |

Receipt and event pages return `next` and `through`. Forward those values unchanged to continue reading the same snapshot. For the timeline use `next.firedAtUtc` as `afterAt`, `next.sequence` as `afterSeq` and preserve `through`, the range and the schedule filter. Preview pages use `afterAnchor`, `afterKey` and the returned `publication`.

## Durable v1 artifacts and replay

SQLite files use WAL and versioned, checked tables. The separate effects database holds the action data and authoritative receipt. The scheduler records a receipt only when its effect matches the bound action and key. `chronicle-v1` is UTF-8 JSONL with a header, ordered typed rows and a footer containing the exact row count and SHA-256 of the prior records. Export captures both databases under a consistent lock order. Restore validates staged databases, cron projections, cursors, events and receipt evidence before publishing a new directory.

```sh
"$bin" export --home var/state --file var/portable-v1.jsonl
"$bin" restore --home var/restored --file var/portable-v1.jsonl
"$bin" audit --home var/restored
"$bin" export-receipts --home var/state --file var/fire-receipts-v1.jsonl
"$bin" check-receipts --file var/fire-receipts-v1.jsonl
python3 scripts/demo.py --bin "$bin" --out var/demo
"$bin" bench --home var/bench --plans 20000 --rows 100000
```

Use fresh output directories for the demo and benchmark. The committed sample [chronicle-v1.jsonl](fixtures/chronicle-v1.jsonl) comes from a real demo run. Its gate was closed, it contained a completed receipt and it contained an independent effect pending reconciliation. The committed timezone artifacts use fixed historical rules and version hashes. The demo restarts after a planner-page commit and drain-barrier commit, interrupts after a child effect commits, compares archive bytes after restore, and checks individual records in both databases. The benchmark compares a fixed sparse calendar workload, a dense committed recovery window and an indexed selection over mostly terminal occurrences against reference results.

The receipt artifact pins the journal's observed sequence at the start of export and emits observed receipts in that order. Its footer validates the exact count and byte digest. Each row includes the unique effect ID and original fire time. The checker reads the artifact without opening a live state directory.

## Production packages

| Package | Responsibilities |
| --- | --- |
| `calendar` | Cron, civil time, revision models, lateness and retry policies |
| `zones` | Zone artifacts, provider export, gap/fold resolution |
| `planner` | Revision publication, deterministic projection, preview and window paging |
| `journal` | SQLite transactions, v1 import/export, event log, durable progress and receipts |
| `claims` | Claim selection, lease fencing, evidence settlement and drain |
| `executor` | Controlled JVM execution and observation of child-process evidence |
| `service` | Loopback HTTP, operator views, runtime profiles and native entry points |
