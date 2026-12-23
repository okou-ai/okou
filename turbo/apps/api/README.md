```
pnpm install
pnpm --filter api dev
```

```
open http://localhost:3001
```

`GET /` returns the Hono greeting plus the built-in model names backed by
`built_in_model_keys`. It does not return vendors or API key values.

Set `OTEL_EXPORTER_OTLP_ENDPOINT` or `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` to
export Hono request spans and `pg` query spans.

## Outbound HTTP

Declare the responses a call site handles with the shared `accept` helper:

```ts
import { accept } from "@okouai/connectors/accept";

const response = await accept(fetch(url), [200, 404]);
if (response.status === 404) {
  return null;
}
return await response.json();
```

An undeclared status throws `HttpStatusError`; transport failures propagate
unchanged. Provider adapters may decode `HttpStatusError.response` when they
translate provider errors into an existing domain result. The helper does not
consume the body, retry, impose a deadline, or present an error to the user.

API work continues after the HTTP client disconnects. Do not forward the
incoming request's abort signal or add application-level HTTP timeouts. Internal
signals still own service shutdown, cache invalidation, streams, and cleanup.
Durable job leases and browser protocol deadlines belong to their own lifecycle.
Use fetch's default redirect handling unless a protocol requires reading the
redirect itself.

## APNs delivery on Workers

Production signs in the API Worker and calls the private `APNS` service.
Only that service constructs Apple's device URL. Keep its public endpoints,
logs and traces disabled because automatic HTTP spans include the token path.
The service has no signing keys. The API never falls back to direct delivery
in production. Preview deployments omit the service and APNs credentials.

The API build emits the transport alongside the API. Production deploys the transport before
binding the API. Keep the v1 RPC contract compatible with earlier API releases.
Use a new service name for a breaking change so the prior API can roll back.

After release, check `apns_accepted` for alerts and badge updates and inspect
the bounded `phase` and `errorType` on failures. Apple acceptance alone does
not confirm device receipt. Verify receipt separately on a registered device.

## Scheduled queue monitor

The private `okou-api-tasks-{staging,production}` Worker hosts a Cloudflare
Workflow. Each environment binds only its own API's `ApiTaskRunner` service
entrypoint. PR previews install no schedule. The deploy identity needs Workers
and Workflows read and write access and a plan supporting scheduled Workflows.
The deploy script checks the existing owner before uploading the API and
verifies the Workflow, schedule and private origin after publishing it.

The legacy Cron remains authoritative. The Workflow repeats only the read-only
queue scan. Inspect `api.task` spans, Workflow outcomes and `api_tasks` receipts
by scheduled UTC time. When a committed occurrence outlives its worker, a
subsequent tick can claim it after 60 seconds. An on-demand instance drains
due work without admitting a new occurrence. Investigate a failed receipt
after three attempts. Replaying that tick preserves the original receipt.

API rollback alone does not roll back the private Worker or its schedule.
Before targeting a release without the RPC, suspend the monitor schedule,
verify that its instances have drained and detach its service binding.
Keep the table and all receipts. Restore the binding and schedule only after
a compatible API serves traffic. Verify the next scheduled receipt and compare
it with the existing Cron before relying on the monitor.

The same scheduled Workflow drains up to four batches of eight progress
invalidations per minute. Admission, terminal and Get Started source facts
have distinct receipts. Only the source ID is queued. The consumer derives
the destination from the committed fact. Watch the oldest pending age,
retries and failures by kind, especially `refresh-get-started-progress`.
Before rolling back to a consumer that skips a kind, drain its backlog or
retain a compatible consumer. Never replay a payment to resend a refresh.

## API task delivery

Migration `1827` adds nullable `encrypted_input` to `api_tasks`. Deploy the
migration before either consumer. The API persists a versioned, encrypted
input and erases it on final settlement. The private Workflow receives only
an opaque task key. The public API has no endpoint for invoking a task.
The API binds `API_TASKS` only to the verified Workflow in its environment.
Node and isolated previews without that binding have no scheduled recovery.
They attempt delivery and settlement separately inline so a delivery error
cannot skip settlement.

Ordinary Web sends commit the message and await the queue pick and Runner
dispatch in the request. A busy thread still wakes its running Runner.
With the private binding, the pending Run starts a `web-run-activation`
handoff alongside dispatch so clients can refresh before Runner acceptance.
`web-send-publication` updates sidebar order before publishing message, list
and browser card changes. Neither task can pick the thread. Title generation
and estimation stay in `launch-observations`. Eligible template analytics and
cold Memory archive cache fills use `template-usage` and `warm-memory-archive`.
The latter rechecks the current revision and signs the URL in the consumer.
The request joins task persistence and wake attempts before returning.

The completion statement admits delivery and settlement with the terminal
marker and slot release. With the private binding, the webhook wakes delivery
without claiming either task. After recording success or failure, the delivery
consumer wakes settlement. A missed wake leaves the corresponding row available
for the scheduled scan. Recovery can claim either task independently using the
same primary-key and lease checks.
The scheduled Workflow scans up to four additional due rows each minute.
Scheduling of the existing Cron jobs is unchanged. The scheduled handler awaits
all due jobs and reports failures without retrying successful siblings.

Check `api.task` outcomes, failed counts, retry counts and oldest pending age by
kind. A claim expires in 120 seconds. Replay-safe tasks allow three attempts.
For single-attempt kinds, including external delivery, settlement and generation,
reconcile uncertain outcomes with the provider before any manual action.
Never publish payloads or task keys in logs. On rollback, stop new admissions,
keep compatible consumers and their encryption key available until the queue
drains, and retain the schema and completion receipts. Verify the private
binding and the next scheduled scan before reopening admissions.

## FCM authentication on Workers

Workers use a Cloudflare `GCP_MTLS` certificate binding to exchange an X.509
identity at Google STS, then impersonate
the configured service account for a short-lived access token. Keep the private
key in Cloudflare's mTLS certificate store; runtime configuration contains only
the public certificate chain. The Worker needs no Google service-account
private key.

Before deploying a Worker with Google operations enabled, provision a separate
certificate, privately controlled CA, X.509 workload identity pool/provider and
exact-subject service-account authorization for each of preview, staging and
production. Do not share the Data Router's certificate identity or grant a pool
wildcard. Record expiry, back up private material in the target's 1Password
vault, and rotate with an overlap before expiry.

The Worker deployment script accepts these target-specific values:

| Process variable                      | Content                                                                                                              |
| ------------------------------------- | -------------------------------------------------------------------------------------------------------------------- |
| `GCP_MTLS_CERTIFICATE_ID`             | Cloudflare uploaded mTLS certificate ID                                                                              |
| `GCP_MTLS_CERTIFICATE_CHAIN`          | JSON array of base64 DER certificates, leaf first                                                                    |
| `GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER` | X.509 provider resource path: `projects/<number>/locations/global/workloadIdentityPools/<pool>/providers/<provider>` |

CI selects variables named `CF_API_GCP_MTLS_<field>_PREVIEW` for PRs,
`CF_API_GCP_MTLS_<field>_STAGING` for staging, and
`CF_API_GCP_MTLS_<field>_PRODUCTION` for production, where `<field>` is
`CERTIFICATE_ID`, `CERTIFICATE_CHAIN`, or `WORKLOAD_IDENTITY_PROVIDER`. Selection
has no fallback between targets. The existing `GCP_LLM_PROJECT_ID` and
`GCP_FCM_SERVICE_ACCOUNT_EMAIL` select the Google project and FCM service account.
Deployment adds the provider and public certificate chain to the Worker's
runtime configuration. Incomplete certificate configuration fails before
resource mutation.

## Worker storage

The deployer binds user storage, public and private artifacts, and hosted
sites when their R2 account matches the Worker account and no custom S3
endpoint is configured. The request runtime selects a binding only for the
matching bucket and client. Presigned URLs, conditional writes, multipart
uploads and restricted readers still use the corresponding S3 credentials.

## Preview API deployment

The Turbo workflow deploys a single API Worker for each same-repository PR,
merge group and staging build that needs a live backend. It reuses the prepared
Neon branch. The App, CLI, Runner, callbacks and E2E use the same HTTPS origin,
`okou-api-preview-<ref>.vm0.workers.dev`, with `pr-<number>` or `staging` as
the reference. The API middleware still checks the preview automation credential.
CI publishes the preview link after `/api/build-info` reports the checkout SHA.
Closing a PR releases that PR's Worker and Hyperdrive.

## Production Worker deployment

The release job runs `pnpm -F api build` once at `release_target`. It validates
the environment, checks and applies the migrations, then deploys the existing
`dist-worker/` bundle to `okou-api-production`. The production Hyperdrive ID
and placement are fixed in [wrangler.jsonc](wrangler.jsonc). Provision and
rotate the origin separately. Releases verify the Hyperdrive identity and
require query caching to be disabled. Only previews configure a database
origin against a Neon branch.

The Worker receives no database URL. Deployment validates the shared file,
then packs nonempty raw strings and only the decoded values that differ from
them. Check the key and active secret part counts in the release log. Surplus
encrypted parts are overwritten in the same upload because Wrangler retains
omitted secrets.

Before the first deployment, configure all three
`CF_API_GCP_MTLS_<field>_PRODUCTION` variables in the repository or GitHub
`production` environment, using a separate production certificate/provider and
an exact-subject grant on the production service account. The existing
`CF_API_WORKER_DEPLOY_API_TOKEN` must permit Worker deployment, Hyperdrive
reads, and use of that certificate in `CF_ACCOUNT_ID`. Certificate
provisioning, private-key backup, and rotation remain operator-owned.

Production releases rely on the Worker deployment script. It confirms that
Cloudflare disabled `workers.dev` and preview URLs and installed the expected
Cron triggers. Rollback also checks the serving SHA once at
`https://api.okou.ai/api/build-info`. If the revision differs, inspect the
serving deployment before retrying.

Before either API or Runner rollback, the workflow requires one deployable
Worker version tagged with the exact target SHA and matching Cron triggers.
The API job rechecks the version ID and triggers before moving traffic.

## Production API routing and schedules

The zone route `api.okou.ai/*` points directly to `okou-api-production`.
The zone route, DNS and independent OpenAI verification route are managed
outside the deployer.

[cron-schedules.json](cron-schedules.json) lists each job's UTC schedule. Only
production installs Cloudflare Cron Triggers, one per distinct expression.
The scheduled handler calls each due GET endpoint through
[`ctx.exports`](https://developers.cloudflare.com/workers/runtime-apis/context/#exports),
with the usual cron authentication and a separate request runtime per job.
Each request contributes its own result to the scheduled event. A failed job
does not cause the whole group to retry. Development runs the local subset.

After upload, the release verifies the installed triggers against the manifest.
[Trigger propagation](https://developers.cloudflare.com/workers/configuration/cron-triggers/)
can take up to 15 minutes. Compare due jobs with Worker request logs by path
and minute, investigate misses and check job state before any replay.

Rollback selects one deployable Worker version tagged with the exact release
SHA. Cron triggers are configured separately from Worker versions. The workflow
checks the target's schedules against the installed triggers before either
Runner or API rollback starts and again before deploying the pinned version.
If they differ, roll forward with a compatible schedule. After rollback the
workflow verifies 100% deployment and the serving commit.

## Worker observability

Logs and traces stay in Cloudflare
[Workers Observability](https://developers.cloudflare.com/workers/observability/),
which keeps them for seven days. They are not exported. Query them in the
Cloudflare dashboard or through the
[telemetry query API](https://developers.cloudflare.com/api/resources/workers/subresources/observability/subresources/telemetry/),
selecting the Worker by name. Look up field types first, because a filter with
the wrong type returns no rows instead of an error. Wide windows can be
sampled, so check the reported sampling level before treating counts as exact.

Runner, sandbox and browser telemetry goes to Axiom.

To restore a minified stack, build the commit in the record's
`api_commit_sha` and use the resulting `dist-worker/worker.js.map`.

Application logs have a 100% sampling rate in all environments. Workers use
[head sampling](https://developers.cloudflare.com/workers/observability/traces/#sampling)
to trace 10% of production requests and 100% of PR and staging requests.
Logs can carry a trace ID even when the trace was not sampled. To verify
delivery, match a sampled `api.request` span to its logs by trace ID and
release SHA.

The API Worker enables [invocation logs](https://developers.cloudflare.com/workers/observability/logs/workers-logs/#invocation-logs)
and redacts query strings. Automatic logs and spans can contain URL paths.
Keep credentials out of URLs. Database spans carry operation names and timings
without SQL text.

- For **request RED**, count HTTP fetch invocations for the target script.
  Separate scheduled events, exceptions and console output. Report missing
  statuses. Use sampled fetch spans for time to first byte and the matched
  `api.request` span for the route template. Wall time includes background
  work. The `request_lifecycle` application log tracks background tasks
  and handler timing separately. Never add it to the invocation count.
- For **SQL RED**, group sampled PostgreSQL spans by operation. Calculate
  error rates from known `okou.outcome` values. Report the sample size and
  missing outcomes. Multiply observed counts by ten only for production
  Worker traces collected at 10%.
  Calculate latency percentiles directly from the sampled durations.
- For **Run latency**, API operation records are in Cloudflare and Runner
  records are in Axiom. Report each operation from the source that times it.
  **Billing monitors** need one monitor on each side.

Private run snapshots may contain prompts. These continue to use the dedicated
run-context store with request-owned background delivery. The Runner upload
route retains its separate system, metrics and network data writes, including
the verified receipt required to acknowledge OOM evidence. Never send these
payloads to the general log destination or treat a console write as a receipt.
