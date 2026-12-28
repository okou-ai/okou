# PR Review Instructions

Review the requested PR against current repository practices and post findings
anchored to the inspected HEAD. When the caller explicitly requests pr-auto
marker-comment mode, use the full normal PR comment described below instead.

## Identify the Revision

1. Resolve `$ARGUMENTS` from a PR URL or number; if empty, look up the PR for the
   current branch. Use the resolved PR number literally in subsequent commands.
2. Read the title, body, author, URL, `headRefName`, and full `headRefOid`:

   ```bash
   gh pr view <PR_NUMBER> --repo okou-ai/okou --json title,body,author,url,headRefName,headRefOid
   gh pr diff <PR_NUMBER> --repo okou-ai/okou
   ```

3. Read the complete diff and relevant callers, tests, and contracts. Distinguish
   introduced defects from unchanged code and unsupported possibilities.
4. Fetch practice documents from `main`, recording the practice revision. Start
   with [the documentation guide and index](docs/docs.md) and read the matching
   documents below. Read-only documentation changes need their actual links and
   consumers, not every implementation guide.

## Select Practices by Behavior

A contents API read can fetch a guide at the recorded practice SHA:

```bash
gh api 'repos/okou-ai/okou/contents/docs/docs.md?ref=<PRACTICE_SHA>' --jq '.content' | base64 -d
```

| Changed behavior                                                              | Guidance                                                                                                                                                                                                                                       |
| ----------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Documentation additions, updates, moves, or removal                           | [Documentation boundary](docs/docs.md#documentation-boundary)                                                                                                                                                                                  |
| Production logic                                                              | [Code quality](docs/bad-smell.md) and [testing](docs/testing.md)                                                                                                                                                                               |
| Tests or coverage decisions                                                   | [Testing](docs/testing.md), then the matching surface guide                                                                                                                                                                                    |
| Fallbacks, defaults, removed paths, or rollout switches                       | [Fallbacks](docs/fallback.md)                                                                                                                                                                                                                  |
| Persistent/optimistic events and reconciliation                               | [Event sourcing](docs/chat.md#event-sourcing-and-optimistic-events)                                                                                                                                                                            |
| React/TypeScript signals, caches, refs, or async ownership                    | [Platform ccstate](docs/app/platform-ccstate.md), [effects and commands](docs/react.md#effects-and-ownership), [cache](docs/react.md#cache-and-resource-lifetimes) as applicable                                                               |
| Native iOS architecture, state, tasks, UI, or tests                           | [iOS development](docs/ios/ios-development.md), [iOS ccstate](docs/ios/ios-ccstate.md) for graphs/async work, [Mobile design specification](mobile/design/README.md) and [Mobile Design System](docs/ios/mobile-design-system.md) for UI, and [iOS testing](docs/ios/ios-testing.md) for tests/acceptance |
| Native Android architecture, state, UI, or tests                              | [Android development](docs/android/android-development.md), [CCState principles on Android](docs/android/android-ccstate.md), [Mobile design specification](mobile/design/README.md) and [Android Design System](docs/android/android-design-system.md) for UI, and [Android testing](docs/android/android-testing.md) |
| API signals or HTTP client handling                                           | [API ccstate](docs/api/api-ccstate.md) for server graphs, [Platform requests](docs/app/platform-ccstate.md#requests) for browser clients                                                                                                       |
| Requests, protocols, queue payloads, schema, persisted state, service workers | [Deployment compatibility](docs/deployment-compatibility.md)                                                                                                                                                                                   |
| Desktop-consumed API routes, Desktop floor, or Desktop response transforms    | [Desktop contract gate](docs/deployment-compatibility.md#desktop-contract-gate)                                                                                                                                                                |
| Database schema, raw results, SQL rewrites, transactions, concurrency         | [Database guide](docs/api/database.md)                                                                                                                                                                                                         |
| New user-facing behavior and containment                                      | [Feature switches](docs/deployment-compatibility.md#feature-switches)                                                                                                                                                                          |
| External identifiers and reference resolution                                 | [Externally managed references](docs/bad-smell.md#externally-managed-references)                                                                                                                                                               |
| Browser App/shared UI styling or interactions                                 | [Styles](docs/app/styles.md), [UI interaction contracts](docs/app/styles.md#ui-interaction-contracts), [semantic commands](docs/react.md#user-or-domain-event-use-a-semantic-command)                                                          |
| Chat-card recognition, registration, or rendering                             | [Chat cards](docs/chat.md#chat-cards)                                                                                                                                                                                                          |
| Runner build, release, deploy, architecture selection, or rollback            | [Runner architectures](docs/runner/runner-multi-architecture.md)                                                                                                                                                                               |
| React performance claims or subscription equality                             | [React measurements](docs/react.md#performance-measurement)                                                                                                                                                                                    |

For Platform requests, async ownership, module state, or runtime loading, read
[Platform ccstate](docs/app/platform-ccstate.md). API graph changes also require
[API ccstate](docs/api/api-ccstate.md).

For changed tests, follow the surface routes in [Testing](docs/testing.md).
API and Platform tests must also follow [external behavior](docs/testing.md#external-behavior).
Read the selected guide beyond its index.
Do not load unrelated references merely because they share a parent directory.

## Answer the Keyword Prompts

[`docs/reviews/`](docs/reviews/) holds prompts for patterns that need judgment
rather than lint. `scripts/review-prompts.mjs` greps the lines a PR adds and
returns the prompts whose keywords appear. Run it for every PR that changes
code. Use a checkout of the practice revision, never the PR branch, so that a PR
cannot change its own review:

```bash
MERGE_BASE=$(gh api 'repos/okou-ai/okou/compare/<PRACTICE_SHA>...<HEAD_SHA>' --jq '.merge_base_commit.sha')
REVIEW_CHECKOUT=$(mktemp -d)
git init --quiet "$REVIEW_CHECKOUT"
git -C "$REVIEW_CHECKOUT" remote add origin https://github.com/okou-ai/okou.git
git -C "$REVIEW_CHECKOUT" sparse-checkout set docs scripts
git -C "$REVIEW_CHECKOUT" fetch --quiet --depth 1 --filter=blob:none origin <PRACTICE_SHA> "$MERGE_BASE" <HEAD_SHA>
git -C "$REVIEW_CHECKOUT" checkout --quiet <PRACTICE_SHA>
node "$REVIEW_CHECKOUT/scripts/review-prompts.mjs" "$MERGE_BASE" <HEAD_SHA>
```

The script prints one file path per matched prompt, or nothing. Read every file
and check each line it lists. A match only says where to look: report a finding
when the code violates the prompt, and otherwise state briefly in the review why
the match is acceptable. If the script fails, include its error in the review
instead of treating the prompts as passed. Run it again when HEAD changes.

## Review Gates

### Check the Need for New Behavior

Use these questions to trace a concrete case when a change introduces timers,
polling, queues, retries, caches, recovery or synchronization.

1. Which user action or domain event starts the work?
2. What observable outcome or required guarantee would break without it?
3. Can the value be derived from an existing source of truth?
4. Who changes it, who needs the change, and how soon?
5. Which part cannot use the existing framework, component or utility?

If the extra behavior has no requirement, prefer removing it. Name the cost
or failure in the proposed implementation when reporting a finding. Preserve
security, isolation, cleanup and compatibility guarantees.

### Documentation Scope

Apply the [documentation boundary](docs/docs.md#documentation-boundary) to new
or expanded content in every changed file under `docs/`, including nested
implementation, archive, and attachment directories. Require reusable guidance;
flag feature descriptions, task plans, progress records, rollout/acceptance
receipts, and one-off evidence that belongs in source or the owning issue/PR
instead.

For changed files under `mobile/design/`, also enforce the
[mobile design authoring boundaries](mobile/design/README.md#what-belongs-in-mobiledesign):
flag bug-fix concurrency/race/coalescing state-machine prose, parser/storage/wire
internals, per-PR regression checklists appended to `## Verification`, duplicated
`shared/` rules, and temporary parity-gap hedges ("currently Android-only") or
incidental copy drift codified as permanent design rules. Pure internal bug fixes
that leave user-observable product UI and contracts unchanged should not edit
`mobile/design/`.

When consolidating [mobile design rules](mobile/design/README.md#authoring-rules),
check the relevant Android and iOS code and tests even in documentation-only
PRs. Keep the comparisons in the review.

- Trace the same input through related actions. Vary the entry point or
  starting state and compare the outputs. For a reply with a Markdown link,
  check which messages each copy or share action includes and whether it
  preserves the link syntax.
- For delayed results, follow the same item from the initial action through
  confirmation or refresh. Check what users see, keep, and can do while
  waiting, when the result is unknown, and after success or failure.
  Distinguish status checks from retries and verify which items a retry affects.

For cleanup and consolidation, verify that rules, reusable examples, and shared
contracts that still apply survive and that links and actual consumers follow
the new location. Documentation removal alone does not justify retiring runtime
protections, compatibility obligations, tests, data, or migration history.

### Correctness, Security, and Coverage

- Trace changed behavior through its real entry point and consumers. Check
  races, cancellation, ordering, auth, permissions, serialization, and failure
  outcomes where relevant.
- Require meaningful coverage for new behavior and regression fixes; confirm
  existing coverage still protects refactors. Identify the missing scenario,
  rather than requiring a new test solely from a commit prefix or filename.
- Tests should verify externally observable state or HTTP responses a production
  caller can obtain. Internal state and mock calls are not substitutes. Use the
  surface guide for external mocks, real infrastructure, and centralized cleanup.
- API tests that assert log output require `Changes Requested`, outside the
  logger's own suite and one redaction check; other surfaces may assert a log
  record that is their own documented contract. A PR that answers a log-noise
  issue by adding another outcome classifier must justify why the record is
  needed at all.
- Apply ccstate ownership rules to both API and Platform where used. Preserve
  callback-ref cleanup, await/signal ownership, and real page initialization.
- For native iOS, apply the Swift-specific graph, shared-Task, and teardown
  rules. Separate request phases from confirmed business and native interaction
  state; do not treat browser-specific APIs or lint rules as Swift requirements.
- Report concrete practice violations with the rule and source location. Do not
  infer a bug from function length, a search match, or a generic preference.

### Check Browser UI Overrides

For App and shared UI changes, apply the
[component guide](docs/app/styles.md#before-overriding-a-component) even when
no keyword matches. Compare the change with `@okouai/ui`, the relevant shadcn
and Base UI APIs, and the project's Tailwind utilities.

- Which wrapper, style or handler first changes the expected behavior? If the
  patch compensates for an earlier workaround, ask for that workaround to be
  removed or corrected at its source. Trace shared defects to the component
  that owns them.
- What concrete requirement still needs an override? Verify the narrowest
  change against that case and the default behavior it could disrupt.

### UI Interaction Contracts

For changed browser UI interactions, apply the
[implementation contracts](docs/app/styles.md#ui-interaction-contracts) and check:

- The final DOM retains appropriate HTML semantics. Composite controls use
  shared components and Base UI's supported keyboard, selection and focus
  behavior; editor input follows its editor APIs.
- Trace keyboard and pointer activation and dismissal through wrappers and
  callers for duplicate actions, swallowed callbacks, lost render props/refs,
  broad keyboard interception and missing focus restoration.
- Event cancellation and focus overrides have a concrete need and correct
  ownership. Preserve legitimate cancellation; verify the destination of a
  focus handoff and default focus return for ordinary dismissal.
- Evidence covers the applicable behavior: keyboard activation/navigation,
  Escape and focus return, modifier-key links and disabled/loading states.
  Apply the existing coverage requirements to the affected behavior, reusing
  adequate tests and adding focused regressions where needed. Record test or
  preview evidence and material gaps; green CI alone does not establish
  browser interaction correctness.

### Persisted Data and Compatibility

- Review schema, API contracts, response validation, and `jsonb(...).$type<...>()`
  together. For JSONB shape changes that old rows could violate, require a
  migration/backfill, a valid read boundary, or a supported no-migration rationale.
- Missing coverage for response-validated persisted changes requires
  `Changes Requested`. Check both old code after migration and new code before
  migration using the compatibility guide.
- Use the documented exposure window for the affected surface. Do not size a
  compatibility window from nominal pipeline duration or assume all components
  deploy together.

### Fallbacks and Optimistic Events

[Fallbacks](docs/fallback.md) owns the full criteria and severity rules:

- Reject defaults for states prevented by the owning type/schema or writer,
  fabricated values for corrupt rows, and readers for retired producers.
- Do not require compatibility, dual reads/writes, or rollback handling solely
  for a non-GA switch cutover. Check shared GA contracts separately.
- Every new fallback must be declared in a `Fallbacks` PR-body section. Missing
  declarations are P1 findings and require `Changes Requested`.
- A rollout fallback must name its surface, observed exposure window, removal
  condition, and follow-up issue or PR. Check those details against
  [deployment compatibility](docs/deployment-compatibility.md).
- Removing a fallback requires evidence such as a type/schema guarantee, writer
  ownership, production data, or a closed rollback window. Remove its branch,
  contract entry, and tests together; removal needs no fallback declaration.
- Flag negative tests that only pin retired behavior as still absent. Preserve
  rejection tests when fail-closed security is the actual product behavior.
- Persistent events reconcile optimistic events by shared ID. Do not require
  failure rollback, timeout removal, or other cleanup of optimistic projections
  contrary to [event sourcing](docs/chat.md#event-sourcing-and-optimistic-events).

## Findings and Verdict

Start the review body with `LGTM` or `Changes Requested`. Include:

- **Summary:** what the change does, in one to three sentences.
- **Findings:** concrete defects with priority, file/line, trigger, consequence,
  and supporting practice or evidence. Omit empty priority sections.
- **Testing:** coverage, conventions, verification observed, and material gaps.

When the diff introduces fallbacks, add **Fallbacks** before Testing. List every
new fallback with its surface, window, removal condition, declaration status,
and justified/not-justified verdict. Omit this section when none is introduced.

Use `Changes Requested` for P0/P1 blockers, missing required behavior coverage,
or undeclared new fallbacks. Use `LGTM` when no blockers remain. Separate
non-blocking observations and unverified concerns from demonstrated defects.

## Post Against the Inspected HEAD

Write the exact Markdown to a temporary body file. Before posting, re-read
`headRefOid`; if it changed, inspect the delta and update the review before
publishing. Never label a review of an old revision as covering the new one.

For a normal review, send a structured Reviews API request containing the
inspected `commit_id`, `body`, and `event` (`APPROVE` or `REQUEST_CHANGES`). Use
`COMMENT` when GitHub prohibits approving or requesting changes on one's own
PR, retaining the verdict and findings in the body. This keeps the review
anchored to the inspected commit even if another push races the final read.

For caller-requested pr-auto marker-comment mode:

- Post the complete review with `gh pr comment <PR_NUMBER> --repo okou-ai/okou
--body-file <REVIEW_BODY_FILE>`.
- Keep the verdict on the first line and the caller-provided marker lines near
  the top of the same comment; retain all findings and conditional fallbacks.
- Include the inspected HEAD in the body. A normal comment has no review-commit
  binding, so its stated revision is required evidence.

Return the PR URL, inspected SHA, verdict, and posted review/comment URL. Review
completion is not CI success, merge, deployment, or authorization to bypass
repository protection.
