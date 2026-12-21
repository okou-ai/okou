# Presentation Registry publication

`publish-presentation-template-archives.mjs` builds, verifies and publishes the
configured `Template-artifact/main` presentation runbooks. Build and publish
tooling must come from the same dispatched Okou commit. The production workflow
serializes publications; never rerun a publisher pinned to retired tooling.

## Formats and CI updates

The same `publish-presentation-template-archives.yml` workflow publishes either
family independently. Its `format` choice defaults to `html`:

| Format    | Configuration                                | Source directory               | Archive roots and resource IDs                             |
| --------- | -------------------------------------------- | ------------------------------ | ---------------------------------------------------------- |
| `html`    | `../presentation-template-release.json`      | `Template-Presentation`        | Existing style roots and `template:html-ppt-*-runbook` IDs |
| `pptx`    | `../presentation-template-release-pptx.json` | `Template-Presentation-Native` | `*-native` roots and `template:pptx-*-runbook` IDs         |
| `website` | `../website-template-release.json`           | `Template-Website`             | `<slug>` roots and digest-pinned `template:<slug>` IDs     |

The HTML configuration publishes 36 packages, including one shared by all eight
Ambient scenes, the standalone Chalkboard presentation-lite package from
`Template-Presentation-Lite/chalkboard/html`, and seven standalone locked-material
CMF packages (`presentation-cmf`) under `Template-Presentation/cmf-*`. The native
configuration also lists 36 packages. The eight Ambient selections share
one native archive and choose their scene with the same color token as HTML.
Chalkboard and each CMF material have individual native archives. Plain remains
deferred in both formats. Existing hash namespaces and historical digest-pinned
downloads are unchanged. Native hash namespaces are
independent; their `storageId` values do not create or resolve Storage rows.
The native build checks the generator, type declarations, locked npm manifests
and default JSON palette, not HTML layout/CSS files. Bloom retains its original
nested `assets/bloom/palettes.json`; the other native packages use the flat
`assets/palettes.json`. The build archives the complete tracked native package
without conversion or rewriting its contents.

Updates follow the existing manual CI release model, not an automatic publication
on every source push. Dispatch from Okou `main`, select the format, and inspect the
recorded Template-artifact commit and verified bundle before approving production.
The publish job downloads that same bundle, verifies it again, then advances only
the selected resources. Both configurations are bundled with the same dispatched
tooling. Build, verify and publish commands accept `--format html|pptx`; omitting
it retains HTML, and a bundle from the other format is rejected.

### First native release for Ambient, Chalkboard and CMF

1. Merge the source packages in Template-artifact and deploy the API and Runner
   CLI with the nine new download IDs. Keep existing HTML authoring active for
   the 16 affected styles during this step. The general native reader floor
   predates these IDs, so verify both serving API revisions and the Runner CLI.
2. Follow the initial publication procedure below. Verify a pull for each new
   ID, including `template:pptx-ambient-runbook` with the `depth` palette.
3. Once the downloads work and older incompatible readers have drained, enable
   native authoring in the shared catalog. Keep the existing HTML resources
   available to earlier runs and Web slides.

For the **first publication of a new presentation template** (HTML or native PPTX),
also select `initialize_missing_heads=true`. This explicit option is supported for
`html` and `pptx` (rejected for `website`) and defaults to false. The production
database must already include `1561_presentation_pptx_resource_heads.sql`, and the
serving API/CLI must recognize the native resource IDs. For PPTX the CI cutover
gate additionally checks both serving API commits against the native config's
main-owned `readerPreparationCommit`, without changing HTML's reader floor or
the global rollback policy. Only approve the initial publication after verifying
those prerequisites and the bundle's source commit.
Subsequent native updates leave initialization disabled. Missing HEADs then fail
for reconciliation instead of being silently reconstructed.

For example, after the publisher changes are merged to main:

```bash
gh workflow run publish-presentation-template-archives.yml \
  --repo okou-ai/okou --ref main \
  -f format=pptx -f initialize_missing_heads=true
```

This dispatch still requires the normal production approval. For later native
updates use `-f initialize_missing_heads=false`; for HTML updates select
`-f format=html`. Neither operation updates the other format's HEADs.

A local build/verify rehearsal uses the same format explicitly:

```bash
node .github/scripts/release/publish-presentation-template-archives.mjs build \
  --format pptx --source-dir /path/to/checkout/Template-Presentation-Native \
  --source-commit <full-source-commit> --output-dir /tmp/native-bundle
node .github/scripts/release/publish-presentation-template-archives.mjs verify \
  --format pptx --output-dir /tmp/native-bundle
```

These commands need Node.js and the dependencies described below. A local bundle
is not a production publication or proof of successful PowerPoint generation.

## Website templates

`website` publishes industry website templates from `Template-Website`. These
resources are **digest-pinned in Core**, like the original website packages, so a
website publication is archive-only: it uploads
`registry-archives/v1/<sha256>.tar.gz` and inserts the immutable
`registry_resource_archives` row, and never reads or writes a HEAD (the HEAD
table only accepts presentation runbook IDs). Website ids are exactly
`template:<slug>`; the build requires `SKILL.md`, a JSON-object `template.json`
and `design-system.md`. The eleven original Website Studio skins stay in
`deferredTemplates`: their pinned archives already exist and are not
republished. Every other `Template-Website` directory must be listed in
`templates` (publish) or `deferredTemplates` (hold), or the build fails.
Website `storageId` values are UUIDv5 in the URL namespace of
`https://github.com/okou-ai/Template-artifact/tree/main/Template-Website/<slug>`;
like the native ids they only salt the version-ID hash.

```bash
gh workflow run publish-presentation-template-archives.yml \
  --repo okou-ai/okou --ref main -f format=website -f initialize_missing_heads=false
```

After the production publication, the `VERIFIED`/`PUBLISHED` receipts give each
package's SHA-256 and version id. Pin those in Core
(`WEBSITE_TEMPLATE_ITEMS`, the website archive digests and
`CURRENT_WEBSITE_TEMPLATE_ARCHIVE_VERSION_IDS`) in a follow-up change; the pinned
download route then serves the archive. Publishing alone changes nothing users
can see.

## Independent publication

Publication writes only the private bucket's
`registry-archives/v1/<sha256>.tar.gz`, immutable `(resource_id, sha256)` archive
metadata, and that resource's independent HEAD. It does not read or write legacy
Storage tables, prefixes or manifests. Existing historical rows and objects stay
available to their remaining owners.

Archives are conditionally created with `If-None-Match: *` and read back before
any database publication. The returned bytes must exactly match the verified
bundle. A missing PUT response is resolved with one GET, without replaying the
mutation. Conflicting objects or immutable metadata fail instead of being
replaced. Original packages are not repacked.

The independent HEAD is published last. Existing HEADs use their observed digest
and PostgreSQL `xmin`, rejecting concurrent changes even when a competing writer
restores the original digest. Explicit native initialization observes absence,
registers verified archive metadata, then conditionally inserts the HEAD. A
competing initial publisher wins rather than being overwritten. Publication uses
conditional statements, without transactions, explicit row locks or coordination
records. There is no all-template atomic snapshot: an interruption can leave
verified immutable candidates or some resources already published.

Investigate uncertain results before rerunning. Reuse the **same verified
bundle**, rather than rebuilding mutable source, to finish a partial publication.
Already-correct objects, archive metadata and HEAD timestamps are preserved. A
changed HEAD is a conflict, not permission to undo another writer's publication.
No command deletes historical objects or index rows.

The configured `storageId` values remain only as fixed hash namespaces for the
existing opaque version-ID algorithm and verified bundle format. They do not
resolve a Storage entity or bind archive lifetime to a Storage row.

## Historical archive recovery

Use authorized read-only access to find the exact `(resource_id, sha256)` in
`registry_resource_archives` and record its `version_id`, `archive_bytes`,
`file_count`, and `total_bytes`. Retrieve `registry-archives/v1/<sha256>.tar.gz`
using private-bucket read access. Verify SHA-256 on the original compressed
bytes and check the recorded size and file metadata. The Registry download API
serves compiled pinned digests and current presentation HEADs.

If an object or index row is missing, recover its original bytes and opaque
version ID from an independently verified copy and its publication receipt.
For the initial backfill, retain the audited legacy copies until a replacement
recovery copy is verified. Later publication artifacts can supply the original
bytes within their CI retention window. Rehearse recovery in an isolated bucket
and database, leaving the current HEAD in place. Track recovery copies and
retention before legacy data cleanup in [#45716](https://github.com/okou-ai/okou/issues/45716).

## Reader and rollback gate

The first independent-only publication requires all of these checks:

1. Verify both production API domains serve the independently indexed reader
   from #45172 or a descendant. Record the verified traffic cutover and the
   outgoing artifact's request limit; allow its full five-minute request drain
   before retiring the old writer. A merge or a version tag alone is insufficient.
2. Ensure the current main-owned `registry-archive-reader` rollback floor is
   active. The supported rollback resolver rejects APIs before that reader,
   before provider or host access. The floor is the reader's merged main commit,
   not a branch-only SHA or the later publisher-retirement commit.
   Drain any rollback that resolved its target before this floor became active;
   installing a new floor does not invalidate an already-resolved rollback.
3. Read every page of active `publish-presentation-template-archives.yml` runs
   (`queued`, `in_progress`, `pending`, `waiting`, `requested`). Drain attempts
   pinned to the old-only or dual publisher before first publication. Do not
   approve or rerun those attempts after retirement. Workflow concurrency does
   not make a later rerun of old tooling safe.
4. Recheck the accepted independent archive/HEAD coverage and any movement since
   reader acceptance. Reconcile unexplained divergence before publication; do
   not rerun the historical Storage backfill against independently advanced HEADs.

The publication job fetches full main history and verifies both serving API
commits against the main-owned floor before retrieving the database URL. This
fresh compatibility check does not replace the recorded request/publisher drain.
It also requires the approved `user-artifact-private-prod` bucket. Deployment,
first production publication and its acceptance remain separately authorized
operations; merging this code does not dispatch a publisher.

## Configuration

The `build` and `verify` commands require `tar` only. `publish` additionally
requires `postgres` and `@aws-sdk/client-s3`, plus:

- `DATABASE_URL`: the reviewed production database writer.
- `R2_ACCOUNT_ID`.
- `R2_PRIVATE_ARTIFACTS_BUCKET_NAME`, `R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID`,
  `R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY`.

The target bucket must remain private. No legacy-bucket credentials are required
or passed by the production job. `R2_ENDPOINT` is optional and accepts only the
native account endpoint or a loopback HTTP object fixture. SDK requests use one
attempt and bounded deadlines.

The database role needs SELECT on `registry_resource_archives` and
`registry_resource_heads`, INSERT on the former, and UPDATE on the latter.
Explicit first-time native initialization additionally needs INSERT on
`registry_resource_heads`. The publisher does not grant those privileges. It
needs no legacy-table privileges or archive UPDATE/DELETE privilege. Do not
create roles, revoke shared privileges or grant production privileges as part of
deploying this code.

## Isolated checks

```bash
node --test .github/scripts/__tests__/publish-presentation-template-archives.test.mjs
bash .github/scripts/tests/verify-registry-publisher-cutover-test.sh
bash .github/scripts/tests/resolve-production-rollback-target-test.sh

# From turbo/packages/db, with a disposable local PostgreSQL database:
DATABASE_URL=postgresql://user@127.0.0.1:5432/publication_test \
  pnpm test:registry-resource-publication
```

The publication integration invokes the real build/publish child commands using
PostgreSQL constraints and a loopback S3 peer. The publisher has only the new
index privileges and private-bucket credentials. Coverage includes original
bytes, retained archives, lost PUT responses, immutable-object conflicts,
idempotent reruns, partial-publication recovery and competing publishers,
including a changed-and-restored HEAD. It owns its schemas, fixture roles, files
and HTTP lifetime. The migration-consistency pipeline runs this check on its
isolated database.

Physical Storage/R2 reclamation remains later work. In particular, retain old
objects for outstanding signed URLs (currently 48 hours) and account separately
for other Storage consumers before deleting anything.
