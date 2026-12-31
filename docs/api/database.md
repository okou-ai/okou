# Database Development Guide

This guide owns the shared database policy: concurrency, atomic SQL,
transactions, query shape, pooling, performance, external effects, recovery, and
transaction lint. It describes engineering constraints, not a claim of source or
production retirement completion.

## Select the Matching Guidance

- For schema changes, follow [DB migrations](../../turbo/packages/db/MIGRATIONS.md).
  Generate metadata with Drizzle. Never hand-edit journals or snapshots.
  Use SQL migrations for database-only transforms. Maintained numbered
  external-data operators are self-contained and dry-run by default. Retire
  accepted one-time operators and their dedicated support; recover an exact Git
  revision only after revalidating targets, prerequisites and authorization.
  Preserve shipped SQL, generated metadata and permanent schema invariants.
- For selections, decoding, or SQL rewrites, read [query contracts](query-contracts.md).
  TypeScript generics do not decode PostgreSQL results. Preserve nullability,
  precision, provenance, bindings, returned outcomes, and material query cost.
- For reactive reads, commands, and graph ownership, read [API ccstate](api-ccstate.md).
- For persisted shapes, deployment order, and old/new consumers, read
  [deployment compatibility](../deployment-compatibility.md).

## Concurrency and Coordination

Do not introduce PostgreSQL advisory locks. No advisory acquisitions may remain
in executable application code, retained operators, executable fixtures, or
functions in the final database schema. Historical SQL is not a live acquisition
merely because its text remains in the repository; preserve shipped migrations.
PostgreSQL's implicit row/index locks and statement atomicity remain normal SQL
behavior.

An advisory key is a second coordination protocol that every writer must know
and acquire in the same order. Broad keys serialize unrelated work, occupy
connections while waiting, and make deadlocks harder to reason about. Provider
I/O under a lock ties database contention to network latency.

Do not replace advisory locks with new coordination tables, persisted fields,
coordination state hidden in JSON, business triggers, explicit row locks, retry
loops, `NOWAIT`, `lock_timeout`, a generic mutex, or a claim/lease framework.
An earlier KEEP classification is not a permanent exemption; the proposed
subscription-table exception was withdrawn. No application-defined business
triggers may remain in the final schema; express transitions in the owning SQL.
Indexes or constraints over existing fields are allowed when the actual business
contract requires them. For narrowly scoped outgoing-schema trigger
compatibility, follow the
[trigger policy](database.md#database-triggers).

Enforce each invariant at the smallest sufficient boundary: an existing business
key, constraint, atomic statement, or necessary billing transaction. If a design
cannot meet these constraints, record its specific unresolved gap rather than
adding hidden coordination state or weakening correctness.

## Choose the Smallest Atomic Operation

| Required behavior                             | Preferred approach                                                                                            |
| --------------------------------------------- | ------------------------------------------------------------------------------------------------------------- |
| One row for an existing identity              | Existing primary/unique key and the intended `INSERT ... ON CONFLICT` outcome.                                |
| Increment or decrement                        | Atomic arithmetic, plus existing business deduplication where required.                                       |
| Conditional transition                        | `UPDATE ... WHERE ... RETURNING` over actual state or identity.                                               |
| Reject stale publication                      | An existing state/identity predicate when the accepted contract requires it.                                  |
| Several financial writes must commit together | One statement where reasonable; otherwise a necessary short billing transaction owned by one command.         |
| Independent resource preparation              | Separate preparation from publication; allow duplicate candidates when accepted.                              |
| Cleanup after unsuccessful publication        | Resolve uncertain commit state and clean only the attempt's exact unreferenced identities.                    |
| Avoid duplicate financial provider effects    | Existing stable operation identity and provider idempotency, with required recovery outside SQL transactions. |

These choices do not authorize new coordination tables, fields, JSON state,
triggers, mutexes, leases, explicit row locks, or retry machinery to replace an
advisory lock. Follow this concurrency policy rather than mechanically substituting
`FOR UPDATE`, `NOWAIT`, or a longer timeout.

## Atomic SQL Examples

Use the repository's Drizzle APIs and bound parameters. The tables below are
illustrative, not proposed schema additions.

### Deduplicate on the Existing Business Key

```sql
INSERT INTO webhook_receipts (org_id, provider, event_id)
VALUES ($1, $2, $3)
ON CONFLICT (org_id, provider, event_id) DO NOTHING
RETURNING id;
```

The existing unique key must express the actual tenant-scoped identity. A
returned row identifies the accepted insert; an empty result follows the
specified duplicate outcome. A preceding existence check is not arbitration.
Handle only the intended conflict, not unrelated constraint failures.

When a financial receipt and amount change must be atomic, do not consume the
identity independently of its business write. Use one atomic statement or the
necessary local billing transaction permitted by the API rules.

### Update from the Stored Value

```sql
UPDATE counters
SET value = value + $2
WHERE id = $1
RETURNING value;
```

Atomic arithmetic prevents lost updates, but does not deduplicate repeated
requests. Preserve the operation's existing business identity when needed.

### Let the State Transition Select the Winner

```sql
UPDATE jobs
SET state = 'claimed'
WHERE org_id = $1 AND id = $2 AND state = 'queued'
RETURNING id;
```

Only a returned row owns the transition. Preserve authorization and ownership
predicates, dependent-write consistency, and existing recovery. Changing a
status is not proof that a worker will finish. Do not add a new coordination
claim framework merely to remove a lock.

## Transaction Boundaries

Do not introduce new explicit application database transactions except for necessary
billing-related atomicity. The exception is limited to operations that directly
protect financial correctness, such as charges, refunds, credit or balance
accounting, and usage settlement. All new non-billing application transactions are
prohibited, even for short multi-statement writes, consistent read snapshots,
or transaction-local settings.

This rule covers ORM and driver transactions, handwritten SQL transaction
boundaries, and new execution paths through transaction-opening helpers.
Aliases, wrappers, or nested transactions do not create an exemption. Existing
non-billing transactions are cleanup work, not patterns to copy or extend into
new operations.

The deployment migration executor at
`turbo/packages/db/scripts/migration-runner.ts` is release infrastructure. Its
ordinary migrations keep schema changes, data changes, and the migration journal
atomic within each migration file. This executor is outside the application
transaction prohibition and cleanup inventory. It remains subject to normal
code-quality checks; do not use it as a transaction helper for runtime services.

Billing is not a blanket exemption. Document the financial invariant and why a
simpler atomic SQL operation cannot reasonably preserve it. A billing filename,
Stripe integration, or paid-entitlement check alone does not justify a
transaction. Do not include unrelated application writes in a billing
transaction.

A single SQL statement is already atomic. Remove its transaction wrapper, even
for billing. Remove read-only transactions unless a demonstrated necessary
billing snapshot or transaction-local setting requires them. Prefer conditional
writes, upserts, business-key uniqueness, atomic arithmetic, and gated CTEs over
read-then-write in application code. Preserve authorization, idempotency,
returned outcomes, snapshot and clock boundaries, and material query cost;
fewer transaction call sites alone do not prove correctness.

When a billing invariant requires multiple statements to commit together and
one statement cannot reasonably preserve it, keep a short, lightweight
transaction inside one owning command. A necessary billing snapshot or
transaction-local setting must meet the same documented necessity requirement.
Use `tx` only in that transaction callback and write its database statements
inline. Never pass it to a helper or sub-command, capture it in a returned
closure, or store it. Do not run external I/O such as fetch, Stripe, KMS, S3, or
Ably inside the transaction: prepare before it and publish after it. Do not
split one atomic business operation into independently committing sub-commands
merely to remove a transaction or `tx` parameters; use a transaction-free design
that preserves its required guarantees instead.

Shared transaction logic becomes pure builders that return values, conditions,
or SQL fragments, never functions that execute queries. Document the financial
invariant, billing snapshot, or billing transaction-local setting that requires
each remaining billing transaction. Follow
[query contracts](query-contracts.md)
for SQL rewrites; do not add locks, retries, or timeouts to compensate for a
changed transaction boundary.

The target ownership shape is one ccstate command obtaining `set(writeDb$)`,
opening and awaiting its necessary local transaction, and executing SQL directly
in that callback. Reads obtain `get(db$)` inside their owning node. Outside the
external database adapter, keep handles local: do not pass `db` or `tx` through
helpers, services, argument objects, injected contexts, callbacks, state, or
escaping closures. Exchange ordinary inputs and committed results between
commands; pure calculations and SQL builders accept ordinary values.

## Query Shape, Pooling, and Performance

For a slow endpoint or a rise in database load, start with
[API performance diagnosis](performance.md) to identify the work responsible.

Reduce database work by eliminating unnecessary queries first, keeping queries
simple, and verifying plan assumptions against production-like data before
shipping optimizations.

### Subtract Work Before Tuning SQL

Evaluate load-reduction options in order of leverage before rewriting SQL or
adding indexes:

1. **Skip work with no consumer.** Do not write search projections, sidebar
   ordering events, or background follow-ups for hidden, unfunded, or unconsumed
   records.
2. **Bypass the database on hot read paths.** For high-frequency reads over
   immutable or short-lived authorizations (such as hosted static assets,
   conditional catalog refreshes, or immutable content bundles), prefer signed
   short-lived tokens/cookies, weak ETag/digest checks, or prebuilt object-store
   snapshots over per-request PostgreSQL lookups.
3. **Reduce fan-out and polling frequency.** Coalesce bursty writes, throttle
   realtime refresh triggers, and run low-urgency maintenance at hourly or
   event-driven cadence rather than every minute.
4. **Bound scans and simplify queries.** Only after eliminating unnecessary
   traffic, narrow scans with watermarks and simplify query shapes or add
   targeted indexes.

### Keep Queries Simple and Bounded

- **Prefer simple single-table indexed lookups in Drizzle.** When an operation
  needs data from a few related tables, two or three small indexed Drizzle
  queries are usually easier to reason about, plan reliably, and maintain than
  a multi-table `LEFT JOIN`, correlated subquery, or handwritten raw SQL. Keep
  single-statement atomic SQL where an invariant requires atomicity (see
  [Choose the Smallest Atomic Operation](#choose-the-smallest-atomic-operation)).
- **Bound scans on append-only tables.** Tables such as `chat_events` grow
  continuously and retain historical rows with `run_id IS NULL` or unrevoked
  history. Narrow queries with a persisted or derived watermark (`seq_id`,
  `last_terminal_at`, or terminal cursor) rather than scanning an entire thread
  or partition.
- **Avoid ad-hoc application caches and cross-surface locks.** Do not add
  in-memory or distributed caches merely to hide an unindexed or fixable query:
  cache invalidation and consistency bugs cost more than a fast indexed lookup.
  In-memory caches that outlive a request are not allowed at all; see
  [No cross-request state](api-ccstate.md#no-cross-request-state). Reserve
  database-backed copies for provider responses, immutable hash-addressed data
  or explicit short-lived authorization grants. Avoid complex cross-tab or distributed locking schemes
  unless their benefit clearly outweighs the coordination complexity.

### Respect Serverless Connection Pools

The API Worker uses a request-scoped `pg` pool backed by Hyperdrive
(`min: 0`, `max: min(4, DB_POOL_MAX)` in `turbo/apps/api/src/worker.ts`). The standalone Node
server shares a pool across requests in `turbo/apps/api/src/lib/db.ts`.

- **Keep pool limits conservative.** Raising connection limits can move queueing
  to PostgreSQL and saturate the database during traffic spikes. Remove
  unnecessary queries, batch N+1 lookups, and keep indexed queries fast.
- **Keep each HTTP request to one active database connection at a time.**
  Execute a request's database queries sequentially. Avoid `Promise.all` and
  `Promise.allSettled` across distinct SQL-backed
  `ccstate` `computed` nodes (pure in-memory `computed` derivations and nodes
  sharing one already-loaded source read do not consume extra connections).
- **Default to serial execution (`concurrency = 1`) with fail-fast error
  handling** in cron handlers, maintenance sweeps, and batch preloaders. Do not
  fan out independent database handlers with `Promise.all` or
  `Promise.allSettled` inside a minute cron: simultaneous queries exhaust
  `DB_POOL_MAX`, trigger cold connection storms, and inflate pool acquisition
  wait times.
- **Do not mask real infrastructure failures with outer `try/catch` wrappers.**
  Let individual handlers settle expected external I/O retries, and allow
  database or ownership errors to surface immediately.
- **Pre-fetch shared inputs in one batch** before fan-out work when multiple
  items need the same lookup rows, rather than issuing N concurrent lookups.

### Verify Performance Hypotheses Against Reality

- **Separate real database CPU from false positives.** Before optimizing a
  slow SQL span, distinguish:
  - connection acquisition and new-connection latency vs server execution time;
  - Node event-loop stalls (for example synchronous parsing/validation of large
    snapshots stalling concurrent callbacks inside the same process) vs actual
    PostgreSQL latency; and
  - abusive traffic or runaway polling loops vs legitimate workload growth.
- **Test index and query-plan changes on a short-lived Neon branch cloned from
  production.** Execute the exact Drizzle/node-postgres parameterized query with
  `EXPLAIN (ANALYZE, BUFFERS)` across representative edge cases (long threads,
  empty matches, skewed statuses). Do not assume PostgreSQL will pick a generic
  plan in production without observing the real driver's custom-vs-generic plan
  behavior; drop the optimization if branch testing shows no material gain.
- **Preserve user experience.** Do not trade away visible responsiveness
  (such as stale foreground state after tab switch or jarring empty-state
  flashes) for marginal database savings; document any UX tradeoff up front.

## External Effects and Recovery

A database transaction cannot roll back a remote effect. A lost response or
failed local commit after remote success is an uncertainty window, not permission
to retain a lock or blindly repeat a payment. Reuse stable operation identities
and provider idempotency where available, and preserve the recovery required by
the accepted product contract.

A timeout does not prove that publication lost. Re-read authoritative state
before deleting an uncertain candidate. Cleanup must target only its exact
unreferenced IDs and object prefix, never another candidate adopted by name.

Do not introduce duplicate financial effects, stale credential publication,
permission resurrection, or a generic compensation framework as a prerequisite
for retirement. A final database CAS cannot undo a remote request that already
took effect.

## Verification and Cleanup

Trace all writers, callbacks, background work, retained operators, existing SQL,
constraints, provider identities, and supported old/new consumers. Identify the
observable guarantee before changing concurrency or transactions. Removing
call sites alone does not prove correctness or production completion.

Remove unused helpers, test hooks, and acceptance utilities with their callers.
Preserve shipped migration history; inspect the final schema and retained
execution paths rather than editing old SQL to make a search return zero.
Retire compatibility and operator paths against actual data-convergence and
deployment gates, not age, lower lock counts, or a CI reference.

Apply [deployment compatibility](../deployment-compatibility.md) only to an actual
changed consumer or schema boundary. Do not invent an App upgrade, Runner drain,
extra release, or fixed elapsed-time gate merely because those surfaces exist.
A source merge is not deployment evidence.

Tests use [production caller boundaries](../testing.md#external-behavior)
and follow [Testing](../testing.md). Do not hold production advisory locks, install
blocking triggers, inspect waiters, add internal gates, or assert lock acquisition.
Remove tests that only pin retired implementations with their unused fixtures.
Preserve authorization, financial correctness, idempotency, and exact-resource
cleanup through the caller's observable contract.

## Advisory Lock Lint

`api/no-new-advisory-lock` rejects literal PostgreSQL advisory lock/unlock calls
in its configured API/DB TypeScript and script scope, including shared, try,
and transaction variants. Do not add or broaden exemptions; remove any retained
exemption with its acquisition.

The rule is lexical. Dynamically assembled names, standalone SQL, and files
outside lint scope remain subject to the same policy in review. A lint pass is
not proof that the final database has no executable advisory acquisition.

## Connector Writes

Use `connectorMutation()` for `connectors` and `connectorPermissionMutation()`
for `connector_permission_grants` in each write's `RETURNING`. Pass `true` on
deletion. Shared writers can return either kind of row. The SQL publishers
exclude custom rows before reserving a sequence. Keep the checkpoint and event
on the same single-table field allowlist. Never serialize credential material.
`api/no-direct-connector-write` checks the builders and static SQL.

## Remote Device Writes

Use the commands in `remote-device-mutation.ts` for registration, directory
updates, revocation and deletion of `computer_use_hosts`. Include
`remoteDeviceMutation()` in `RETURNING`, or `remoteDeviceMutation(true)` for
a hard delete. Capture and publication share one explicit field list. Keep
credentials, network addresses, authorization and presence out of this list.
Only runtime updates that cannot change the directory may omit publication.
`api/no-direct-remote-device-write` checks Drizzle and SQL writes.

## Artifact Writes

Include `artifactMutation()` in the `RETURNING` projection of every insert,
update and soft deletion of `artifacts`. Use `artifactMutation(true)` on hard
deletion. The function receives the affected row, serializes the owner's
sequence within the workspace and records the same projection as the
snapshot. A skipped conditional write emits no event. The owner can differ
from the editor. A realtime notification wakes the owner to pull changes.

Keep `packages/db/src/functions/artifact-mutation.sql` and its migration
aligned. Detach artifacts during thread deletion before the foreign key can
clear the association without returning the changed rows.
`api/no-direct-artifact-write` guards Drizzle and SQL write sites.

## Chat Thread Writes

Use `chatThreadMutation()` from `@okouai/db/operations/chat-thread-mutation`
for every application write to `chat_threads`, including writes inside CTEs.
List changes must publish events from the affected rows in the same statement.
Use the runtime variant only for read markers and terminal timestamps. The
delete variant calls the database function that finishes foreign key actions
before reserving the event sequence. Keep that call inside the helper.

`api/no-direct-chat-thread-write` checks Drizzle targets, SQL templates and
standalone SQL in the API and DB packages. Review computed table names and
cross-module SQL builders explicitly when the target depends on runtime data.

## Transaction Lint

The [transaction policy](#transaction-boundaries) prohibits new explicit non-billing application transactions. Billing is not a directory-level exemption: the transaction must directly protect necessary financial correctness and demonstrate why a simple atomic SQL statement is insufficient.

### Enforcement

`api/no-db-transaction` is an error in the API and DB package configurations. It covers production source, scripts, tests and fixtures (`.ts`, `.tsx`, `.mts`, `.cts`, `.js`, `.jsx`, `.mjs`, `.cjs`), and standalone SQL. `api/db-transaction-exemptions` checks exemption syntax and ownership of one detected boundary on the next line. Package lint retains `--max-warnings 0`, with unused directives reported as errors.

Detection includes:

- `.transaction(...)`, `.begin(...)`, `.savepoint(...)`, optional calls, statically computed property names, nested transactions and transaction builders;
- direct `.bind`, `.call`, `.apply`, local callable aliases and callable destructuring; escaping references on recognizable DB handles;
- SQL `BEGIN`, `START TRANSACTION` and `SAVEPOINT` in strings, statically assembled strings, interpolated templates and `.sql` files.

SQL boundaries are recognized using PostgreSQL parsing and statement splitting outside comments, quoted strings/identifiers and dollar bodies. PL/pgSQL `BEGIN` blocks, quoted data, financial `transaction` fields, type references, `COMMIT`, and `ROLLBACK` are not transaction-opening violations. A valid opening statement before invalid trailing SQL remains detectable.

The deployment migration executor described above is excluded by the shared
detector used by both package lint and the independent CI scan. There is no
billing-directory, test-directory, migration-directory, or general script
exemption. The independent CI scan includes historical DB scripts that normal
package lint already ignores; an existing ignored path cannot hide a new
application transaction.

### Deletion-only Legacy Inventory

`turbo/db-transaction-baseline.json` is a cleanup ledger of existing transaction boundaries. Each entry has a unique ID, repository-relative file and named owner. It does not pin a main revision or fingerprint the transaction's callback, arguments, receiver or SQL body. Existing business code may change while the cleanup proceeds; transaction scope and semantics still require review.

Each existing boundary has this next-line marker:

```ts
// eslint-disable-next-line api/no-db-transaction -- Legacy transaction existing on 2026-10-09; id=TX-0001; new non-billing transactions are prohibited.
await db.transaction(async (tx) => {
  // Existing work; transaction scope and semantics still require review.
});
```

Place the marker immediately above the reported method/property or SQL literal line, including on a multiline method chain. In standalone SQL, use `-- eslint-disable-next-line ...` immediately before the opening statement.

The `lint-db-dependencies` CI job runs the independent collector with inline configuration disabled. It checks:

1. Every detected transaction has a valid, single-boundary legacy or billing exemption.
2. A legacy ID is used once, and its file and owner match.
3. Every retained inventory entry is still used; removing or converting a transaction requires deleting its legacy marker and inventory row.
4. The PR inventory is a subset of the inventory in the tested merge's base commit, with no added IDs or modified records. Total transaction counts are not an authorization check.

For transactions, storage and `waitUntil`, CI checks out the captured event commit. A PR merge must have exactly two parents. CI verifies the second parent against the event's PR head and uses the first parent as the base because the event's PR base SHA can be stale. Merge groups use the event's merge-group base SHA.

For initial activation only, the collector reads the supplied base/main source and verifies that registrations for each file and owner do not exceed its existing transaction boundaries. It does not trust the candidate ledger to authorize additional boundaries. Once enforcement is present on main, a missing inventory is an error. Bootstrap cannot be used to restore deleted IDs.

After activation, the inventory is deletion-only. Do not regenerate it, add or reuse IDs, or change an entry's file or owner to make a change pass. Removing a non-billing transaction or converting a necessary billing transaction requires deleting its legacy marker and ledger row. Callback edits do not require ledger updates. Legacy entries include billing and non-billing sites: registration is not a necessity review or a declaration of correctness.

### Necessary Billing Exceptions

A new necessary billing transaction uses a distinct explanation, not a legacy ID:

```ts
// eslint-disable-next-line api/no-db-transaction -- Billing atomicity: ledger debit and wallet balance update must commit together; single-statement alternative: independently validated writes cannot be safely expressed as one simple atomic statement.
await db.transaction(async (tx) => {
  // Only the financial writes covered by the invariant.
});
```

The comment must disable **only** `api/no-db-transaction`, on **the next line**, and include both the financial invariant and why a single-statement alternative is insufficient. File/block disables, `disable-line`, rule-less disables, multiple-rule exemptions, duplicate IDs, vague `billing` reasons and unused directives are rejected. These comments are the narrow exception to the repository's suppression prohibition; unrelated suppressions remain prohibited.

Lint validates the declaration, not the truth of its financial justification. Reviewers must reject unnecessary wrappers, entitlement checks presented as billing atomicity, unrelated business writes, external I/O, and copied boilerplate that does not explain the actual invariant.

### Local Verification and Limits

From `turbo/`, fetch the relevant base/main revision and run:

```sh
pnpm lint:transactions <full-base-main-sha>
```

Stage file deletions before running the Git-backed scan. This command is intentionally not a baseline-update command.

This is a static policy guard, not a runtime/data-flow proof. It rejects extra detected boundaries and unregistered, copied, moved or resurrected IDs. It intentionally allows an existing callback's business logic to change. Replacing a boundary within the same file and owner while transferring its sole ID cannot be distinguished from an edit; review must reject using that limitation to introduce a new transaction. Expanded transaction scope, external I/O, surrounding control flow, arbitrary reflection, dynamically generated property names or SQL, cross-file callable aliases, external callback bodies and new callers of old transaction-opening helpers also require review. CI workflow/rule/scanner changes themselves require review. Preserve authorization, concurrency, idempotency, cleanup and financial correctness when removing transactions.

## Legacy Storage Dependency Lint

New business code must not acquire dependencies on the legacy Storage entity
tables or their access modules. Use the owning entity's independent data model
and archive publication contract. Ordinary private R2/S3 objects, content bundles,
browser localStorage and IndexedDB are not legacy Storage entities. The shared
signed-URL cache also serves independent artifacts and previews, and is not
classified as a legacy entity merely because its name contains Storage.

From `turbo/`, run `pnpm lint:storage <full-base-main-sha>`. The
`lint-db-dependencies` CI job uses the same base as the transaction check.
The checker reads repository source and Git history only. It requires no
production database or object-store credentials.

`turbo/storage-dependency-baseline.json` records exact file/dependency reference
counts. It covers production JavaScript/TypeScript across the repository,
including mutable migration/operator scripts. Test directories, test files,
declaration files, build output and the checker itself are outside this scan.
Historical SQL migrations and non-JavaScript/TypeScript sources are unchanged.

The independent parser ignores inline lint configuration. It detects schema
imports through package or relative paths, imports of modules that directly
access legacy tables, re-exports, literal require/dynamic imports, import types,
literal SQL table references and legacy table properties on schema/query objects.
Imported binding references are counted using lexical scope, including renamed
imports, so an existing import does not exempt additional uses in the same file.
The DB schema aggregator is not classified as a Storage access module: importing
the general database connection must remain available to independent entities.

Outside explicitly approved one-time amendments, the candidate baseline may
only remove entries or lower counts relative to base/main. Current references
must match it exactly; remove stale entries and
lower counts when migrating a consumer. A deleted entry cannot be restored.
Initial activation additionally checks the candidate inventory against actual
base/main source. Once the checker exists on main, a missing main inventory
cannot reopen bootstrap. `node scripts/check-storage-dependencies.mjs --inventory`
prints the current reference inventory for inspection; it does not authorize or
automatically apply changes to the baseline.

An explicitly reviewed policy amendment may register exact file/dependency
ceilings in the checker. The candidate inventory acknowledges the amendment
in `amendments`; only an amendment absent from base/main can raise its named
ceilings once. Once base/main acknowledges it, ordinary reduction-only checks
apply again. Acknowledgments cannot be removed, so later reductions cannot
reuse an old approval to restore dependencies. Inventory output preserves them.
Unknown or duplicate amendment IDs are rejected. This does not exempt an entire
file or disable reference counting, exact inventory matching, or other guards.

This is a static dependency ratchet, not a runtime or complete data-flow proof.
It does not recursively classify callers of every existing wrapper. Reusing
existing callable aliases, changes hidden behind existing dependencies,
dynamically constructed module/property/table names, arbitrary SQL and other
languages still require review. Changes to the checker, its scope and CI wiring
require review as well. A passing check does not prove production data can be
deleted or replace rollout, retention and ownership acceptance.

## Database Triggers

`api/no-database-trigger` rejects `CREATE TRIGGER`, `CREATE OR REPLACE TRIGGER`,
`CREATE CONSTRAINT TRIGGER`, and `CREATE EVENT TRIGGER`. Keep write orchestration
explicit in the owning application SQL; use database constraints for invariants.
Any necessary transaction must follow the [transaction boundaries](#transaction-boundaries).

The rule runs on API and DB production TypeScript strings and templates, and on
DB `.sql` files through the normal ESLint command. Static string concatenations,
comments between SQL keywords, procedure bodies and literal `EXECUTE` statements
are checked. Comments, quoted identifiers, ordinary data strings, and
`DROP TRIGGER` are allowed. The rule neither executes SQL nor interprets SQL
assembled entirely at runtime.

Existing shipped migrations stay unchanged. The DB ESLint configuration lists
the eight historical migration files that created triggers explicitly; new
migrations are checked by default. These historical definitions include triggers
removed by later migrations. CI rejects any edits to these shipped SQL files,
including comment-only changes.

The nine surviving triggers are checked in `EXPECTED_PERMANENT_TRIGGERS` in
`scripts/test-migration-consistency-schema.ts`. Each current definition has one
`eslint-disable-next-line api/no-database-trigger` with the reason:
`Legacy trigger created before 2026-09-29; new database triggers are prohibited.`
Keep these exceptions local to the existing definitions; do not add new ones.
The inventory script is explicitly checked despite the general test exclusion.

Run the rule through the existing package ESLint command:

```sh
cd turbo/packages/db
pnpm exec eslint . --max-warnings 0
```
