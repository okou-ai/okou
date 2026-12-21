# API Performance Diagnosis

Use this guide for a slow interaction, an endpoint regression, or a rise in
database load. It owns the investigation method. The [database guide](database.md#query-shape-pooling-and-performance)
owns query design, pooling, and plan verification. Workflow entry points should
read these guides from the same revision of `main`. Inspect the code that
actually served the request at its **deployed revision**.

Keep diagnosis read-only. Use the caller's authorized telemetry and source
access. Do not replay production requests, provision infrastructure, change
code or data, or publish findings as part of diagnosis. If a source is
unavailable, state which conclusion it limits and continue with other evidence.

## Choose the Starting Point

- **Screenshot or slow action.** Extract the selected operation, environment,
  time zone, method, route template and timing label. Map an action to its API
  calls from the client if necessary. Distinguish one observation from a mean
  or percentile. Separate client elapsed time, time to first useful output and
  response completion, especially for streams. If server time explains little,
  inspect client sequencing, network transfer and rendering.
- **Specific request.** Start with the narrowest known interval and correlate
  the request if possible. A similar trace can illustrate a mechanism but
  cannot identify the original request. Ask for missing details only when they
  change which operation to investigate.
- **Database load.** Verify Neon's active production primary for the interval.
  Exclude previews and replicas. Compare active core-hours, time-weighted
  allocated cores and CPU utilization together. Scaling can lower utilization
  while total work rises. Compare peak and quiet periods against matching
  local hours over 7 and 30 days where available. Then find which routes,
  scheduled jobs or webhooks changed in volume or cost per call.

## Measure the Affected Population

1. Fix a half-open time window and record its time zone. If unspecified, use
   the last 24 hours of production ending at least three minutes behind now.
   Verify dataset region, retention and export lag. For Axiom, supply finite
   UTC `startTime` and `endTime` and filter `_time` first in each query branch.
   When matching a request-start dashboard, allow for emission lag in the
   transport window and reapply the exact window to the request start field.
   Flag incomplete, estimated or truncated results and gaps in coverage.
   Filter named fields and project only the columns needed for diagnosis.
2. Count [foreground request records](../../turbo/apps/api/src/app-factory-core.ts)
   once each. In `okou-cf-logs-prod`, filter `resource.cloudflare.script_name`
   to `okou-api-production` and parse the [log body](../../turbo/apps/api/src/lib/log.ts).
   Select `okou_runtime=cloudflare-workers` and
   `axiom_dataset=vm0-request-log-prod`. Exclude invocation and lifecycle
   records. Check the separate `vm0-request-log-prod` dataset for legacy
   traffic when relevant. Keep runtimes, environments and traffic sources
   separate until coverage and overlap are understood.
3. Group by method, sanitized `path_template` and `api_commit_sha` where
   available. Keep unknowns visible. Report counts, 5xx rate and P50/P95
   from individual `request_time_ms` values. Separate successes from failures
   when comparing latency. Never average percentiles, deduplicate requests
   by trace ID or substitute sampled spans for total requests.
4. Compare with a healthy window under similar traffic, region and input
   sizes. Separate changes in request mix from regressions within a group.
   Check polling loops, retries and unusual traffic before attributing growth
   to a deployment. Qualify conclusions from small samples.

## Reconstruct What the Caller Waited For

Select fast, typical and tail samples for the same operation. Check the
[deployed sampling configuration](../../.github/scripts/api-worker-preview.cjs)
and report matched traces and missing coverage. In `okou-cf-traces-prod`,
filter `resource.faas.name` to `okou-api-production`. Match the
[Worker's `api.request` span](../../turbo/apps/api/src/worker.ts) by
`http.request.method`, `http.route` and the custom `okou.api.commit_sha`.
Use the trace ID to find related spans, then check parentage and timing
before assigning work to a single request. Leave ambiguous matches
unattributed. Inspect legacy `vm0-traces-prod` server and database spans
separately.

- Order spans by start time and normalize units (Worker trace durations are
  nanoseconds). Follow the actual awaits from route to service to dependency.
  Check queueing, startup, authorization, database calls, object storage,
  external HTTP, Runner work, computation and serialization as relevant.
- Clip intervals to the response boundary. Exclude background work after
  response and remove parent/child double counting. Measure overlapping
  intervals once and use dependencies to identify which work delayed the
  response. Report ambiguous overlap and unexplained gaps separately.
  For example, if two calls start together and finish at 80 and 100 ms,
  removing the shorter one saves no wait at a barrier that needs both.
- Compare calls per request, time per call and input size. Look for repeated
  authorization, redundant reads, N+1 calls, serial network waits and
  unbounded fan-out. Group by stage and operation. A later preview check can
  use the same HTTP verb as an earlier file loop. Counting both as loop
  iterations overstates the effect of file count.

## Follow the Evidence

**Database.** Filter Worker spans to `db.system.name=postgresql` and group
by operation name and calling route.
Compare observed call counts, cumulative elapsed time and per-call P50/P95.
Use known `okou.outcome` values for the error rate and report missing outcomes
separately. Cumulative span time measures neither CPU usage nor user wait.
Check [pool instrumentation](../../turbo/apps/api/src/lib/db-instrumentation.ts)
for `vm0.db.pool.acquire.duration_ms` and its coverage. Acquisition can
already be inside a query span. Missing timing is unknown. Worker operation
names can cover several statements, so confirm query shape in deployed code.
Apply the [database performance rules](database.md#query-shape-pooling-and-performance)
and preserve [atomicity](database.md#choose-the-smallest-atomic-operation).
Keep plan changes provisional until the [required isolated checks](database.md#verify-performance-hypotheses-against-reality)
are separately authorized and complete.

**Storage or external calls.** Check who consumes the result and which work
must finish before responding. First remove unused work, reuse results within
the request, batch calls or narrow their scope. For example, replacing one
object existence check per file with a paginated listing requires equivalent
permissions, prefix isolation, exact key matching and missing-file behavior.
Check metadata requirements, concurrent changes and the cost of listing
unrelated objects. If batching cannot preserve the contract, evaluate bounded
concurrency against rate limits, ordering, cancellation and failure semantics.

**Application or network.** Check whether multiple unrelated operations stall
together. Correlate gaps with runtime and client evidence before assigning
them to cold starts, synchronous work or network delay. If the timeline
cannot distinguish causes, specify the smallest additional measurement.

## Report and Verify

Lead with the dominant wait or load driver, its impact and confidence. Give
the population and baseline, then one representative timeline with call
counts, wall time, shares and unattributed time. Link to the deployed code.
Separate observations, inferences and estimates. Omit raw URLs, identifiers,
payloads, SQL values and credentials.

Recommend the smallest change that addresses the measured cause. Explain
which alternative the evidence rules out. Check that caching, locks, retries,
longer timeouts or deferred work would actually help without hiding errors,
stale results or a later wait. For a structural change, define the target
behavior first and apply [deployment compatibility](../deployment-compatibility.md)
to the transition and rollback.

Specify how to compare the same workload before and after, including boundary
cases, results, error rate, calls per request and P50/P95. Verify production
effects separately from estimates and isolated benchmarks. Drop a proposal
that fails to preserve behavior or deliver a material improvement.
