# Database Migrations

Generate migrations with `pnpm -F @okouai/db db:generate` and verify them with
`pnpm -F @okouai/db test:migration-consistency`. Do not edit an existing migration
or snapshot after it has shipped.

Transactional migrations start with a `1s` `lock_timeout` and a `10s`
`statement_timeout`. A migration that needs more time may override either
default with a later `SET LOCAL` statement in that migration. Non-transactional
migrations do not receive these defaults and must manage their own timeout
requirements.

For custom SQL such as a rename or data transform, run
`pnpm -F @okouai/db db:generate --custom --name=describe_change` from `turbo`.
Write the SQL in the generated file, align the schema exports, and verify the
migration against a development database with `pnpm -F @okouai/db db:migrate`.
Keep external API calls in [separate operators](../../../docs/api/database.md#select-the-matching-guidance).

## PostgreSQL validation versions

Development and CI use PostgreSQL 17. The migration wrapper can also be run
against a disposable PostgreSQL 18 database with pgvector installed. Set
`DATABASE_URL` to that cluster, then run from `turbo`:

```bash
pnpm -F @okouai/db test:migration-consistency
```

## Validation scope

`test:migration-consistency` runs `scripts/test-migration-consistency-schema.ts`
directly. It validates snapshots and journal ordering, replays migrations,
regenerates the current schema, compares the resulting schemas, and runs the
permanent current-schema validators against both database shapes. CI also
retains its separate migration immutability and JSONB contract checks.

Keep current storage contracts on both the replayed and generated schemas.
Exercise the promotion boundary with a small, isolated fixture. The production
runner journals a migration but skips SQL marked `-- okou:after-api-promotion`
before traffic moves. A normal rerun will skip that entry. Follow the
[post-promotion procedure](../../../docs/deployment-compatibility.md#explicit-post-promotion-ddl)
for the marked statements.

Keep the Browser and Email replay tests with the SQL replacements selected by
`migration-runner.ts`. Keep the billing preservation fixtures and check
that Feishu connections require an explicit organization on both schemas.
When retiring a cutover test, keep current storage and migration-runner
guarantees independently testable.

The standalone `test:migration-runner` and `test:migration-smoke-diagnostics`
commands cover timeouts, transactions, resumable batches and smoke diagnostics.
For historical investigations see the
[prior validation inventory](https://github.com/okou-ai/okou/blob/153b8054668c09ccf35b213dd38868adb719eb90/turbo/packages/db/MIGRATIONS.md)
and [earlier transition tests](https://github.com/okou-ai/okou/tree/71a4cb7efd16afc2ef4417ad876e58d8984cc8cc/turbo/packages/db/scripts).

## Migration patterns

### Bound a backfill by UUID

Mark a statement with `-- okou:batch-by-uuid` to have the migration runner send
one SQL query per batch. In a transactional migration, each query runs inside
the existing migration transaction and gets its statement timeout independently.
The entire migration and
journal still commit together; batching does not release transaction-held locks.
A loop inside one `DO` or `CALL` statement does not reset `statement_timeout`.

The runner binds `$1` to the previous UUID cursor, initially SQL `NULL`. Select a
bounded, materialized batch before joining other tables. Return exactly one
`next_cursor` UUID: the greatest selected ID, or SQL `NULL` when no targets
remain. Advance by selected rows even when none qualify for an update, so a gap
cannot skip later targets. Non-null cursors must strictly increase. This marker
also works in migrations marked `-- okou:non-transactional`. In that mode each
batch is a separately committed, atomic statement; earlier batches survive a
failure, and retry starts the cursor at SQL `NULL`. Every batch must therefore
be idempotent, including after a lost response or a journal failure. Keep related
writes in the same statement, manage the migration's statement timeout, and
advance by selected rows even when a batch changes nothing. No automatic retry
is performed. The journal is written only after all statements finish.

```sql
-- okou:batch-by-uuid
WITH batch AS MATERIALIZED (
  SELECT id FROM example_table
  WHERE ($1::uuid IS NULL OR id > $1::uuid) AND canonical_value IS NULL
  ORDER BY id LIMIT 1000
), updated AS (
  UPDATE example_table target SET canonical_value = target.legacy_value
  FROM batch WHERE target.id = batch.id AND target.canonical_value IS NULL
  RETURNING target.id
)
SELECT (SELECT id FROM batch ORDER BY id DESC LIMIT 1) AS next_cursor;
```

### Diagnose an opted-in batch timeout on the smoke clone

Add `-- okou:explain-on-timeout` to an individually replayable UUID batch in a
non-transactional migration. The marker alone does not enable diagnosis.
Production uses `db:migrate`; only the disposable production-smoke clone uses
`db:migrate:smoke`, which explicitly enables diagnostics.

After a marked batch exceeds its statement timeout, the smoke runner executes
`EXPLAIN (ANALYZE, BUFFERS, WAL, SETTINGS, FORMAT JSON)` once with the failed
batch's original cursor and a separate 30-second diagnostic deadline. This can
commit that batch on the clone. Do not mark SQL with external effects or SQL that
cannot safely be replayed after its failed statement rolls back. Transactional
migrations and non-batch statements do not support this marker.

The runner publishes only plan structure and numeric measurements, omitting
expressions, bound values and row contents. A failed diagnostic is reported
separately. The original migration failure remains authoritative: no subsequent
statement or journal write runs, the smoke check fails, production promotion
stops, and the workflow still deletes its clone.

### Add and validate a constraint online

Add the constraint with `NOT VALID` so PostgreSQL enforces it for new writes
without first scanning all existing rows. Validate existing rows separately:

```sql
ALTER TABLE "child_table"
ADD CONSTRAINT "child_table_parent_id_parent_table_id_fk"
FOREIGN KEY ("parent_id") REFERENCES "parent_table" ("id")
NOT VALID;
--> statement-breakpoint
ALTER TABLE "child_table"
VALIDATE CONSTRAINT "child_table_parent_id_parent_table_id_fk";
```

### Create an index without blocking writes

`CREATE INDEX CONCURRENTLY` cannot run inside a transaction, so the migration
must use the non-transactional marker:

```sql
-- okou:non-transactional
CREATE INDEX CONCURRENTLY IF NOT EXISTS "table_created_at_idx"
ON "table" ("created_at");
```

## Permanent triggers and functions

New database triggers are rejected by
[`api/no-database-trigger`](../../../docs/api/database.md#database-triggers) in SQL
migrations and production TypeScript. Existing shipped trigger migrations have
explicit ESLint exceptions; do not extend those exceptions for new behavior.
Keep write orchestration in application transactions and invariants in database
constraints.

The nine existing definitions in `EXPECTED_PERMANENT_TRIGGERS` have individual
`eslint-disable-next-line api/no-database-trigger` comments stating that they
predate 2026-09-29 and new triggers are prohibited. The inventory script is linted
despite the general test exclusion. Do not add exceptions for new triggers.

When a migration changes or removes an existing trigger or function, or adds a
function, update `EXPECTED_PERMANENT_TRIGGERS` or `EXPECTED_PERMANENT_FUNCTIONS`
in `scripts/test-migration-consistency-schema.ts` in the same change. Trigger keys
include the complete `pg_get_triggerdef` output, and function keys include the
MD5 of the function body. Changing trigger timing, the function it executes, an
`UPDATE OF` column list, or a function body therefore makes the permanent
inventory test fail until the expected inventory is updated.
