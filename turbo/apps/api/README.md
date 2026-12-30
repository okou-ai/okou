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

## Clerk MCP migration

`MCP_CLERK_ENABLED` defaults to `false`. The API release reads it from GitHub
Actions, with the `production` environment taking precedence. It selects the
verifier before user identity is known. Set it to `true` and deploy the API
to switch public `/mcp` discovery, authentication and Clerk Analytics together
with the delegated Debug identity check. To roll back, set it to `false` and
redeploy. The Debug Worker uses the same identity endpoint in either mode.
Native API access, Admin and outbound connectors keep their own flows.

Before enabling, confirm clients request the exact resource URL. Legacy grants
without a matching audience will need reauthorization. The Clerk path never
retries a rejected token with the old verifier.

After enabling, check the registered endpoint, sign in from an MCP client,
call a permitted read tool and repeat after refresh. Verify the user and OAuth
client on the tool calls in Clerk, including Active users, Top users and Agent
clients. Confirm a removed user and an out-of-scope call are denied. Monitor
401, 403 and 503 rates before retiring the old path under #60652.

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

In production the API Worker and its private chat tail sign notifications and
call the private `APNS` service.
Only that service constructs Apple's device URL. Keep its public endpoints,
logs and traces disabled because automatic HTTP spans include the token path.
The service has no signing keys. The API never falls back to direct delivery
in production. Preview deployments omit the service and APNs credentials.

The API build emits the transport alongside the API. Production deploys the transport before
binding the API and its tail. Keep the v1 RPC contract compatible with earlier API releases.
Use a new service name for a breaking change so the prior API can roll back.

After release, check `apns_accepted` for alerts and badge updates and inspect
the bounded `phase` and `errorType` on failures. Apple acceptance alone does
not confirm device receipt. Verify receipt separately on a registered device.

## Request completion and scheduled work

The API awaits all request-owned work before returning a response. Required
operations propagate errors after their siblings finish. An error after commit
can leave an accepted message or terminal Run in the database. Preserve client
event IDs on retries. Only the winning Run transition dispatches its terminal
effects. Check request status, latency and provider outcomes before retrying an
external delivery with an unknown outcome.

The API Worker runs the chat queue monitor through its ordinary Cron Trigger.
The scheduled handler awaits all due jobs and reports failures without
retrying successful siblings. PR previews install no recurring work.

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

## Web chat launch tail

After a Web prompt reaches the Runner, the API publishes its Run ID on
`okou.chat.launch.v1` via `node:diagnostics_channel`. The private
`<api-worker-name>-chat-tail` Worker receives the trace after the invocation.
Only the Run ID is published. The active Run holds the bounded Auto classifier
input, including any unfinished requests, until the consumer claims it.
The title uses the original chat event. Manual renames retain priority.

Delivery is best effort. An atomic claim removes the input before either model
call. A missing trace, a Run that has already ended or a failed consumer can
leave the chat without an automatic title or estimate. There are no retries.
Runner dispatch, chat acceptance and terminal processing do not depend on it.

Deploy the private consumer first with the same bundle and Hyperdrive as the
producer. It has no public URLs, schedules or tail consumers. Keep the channel
and launch snapshot compatible with serving and rollback API versions.
Rolling back to a producer without the binding stops delivery.

## Completed chat notifications

For eligible successful Runs the API Worker awaits a pending `background_jobs`
insert and publishes only the terminal event ID on `okou.chat.completion-push.v1`.
The private chat tail takes that job and skips summary generation if no
configured transport has a subscription. After generating one shared summary,
it checks all configured transports again. A browser or phone can register
on a previously unused platform while the model runs and receive the alert.
Each sender rechecks the recipient before delivery. Give the tail the same
target-specific `GCP_MTLS` and production `APNS` bindings as the API.
Failed Runs and standalone Node delivery stay inline.

The minute background-job cron picks up at most four missed wake-ups per pass.
It takes the oldest unexpired notifications first and uses any remaining slots
to discard expired jobs.
Both consumers atomically remove a pending job and read the original events.
They discard jobs older than one hour and recheck ownership and notification
settings. Delivery is best effort. A crash after removal can lose an alert.
Never replay an uncertain send. A rollback to an older handler leaves pending
jobs untouched until a compatible consumer runs again.

## Video posters

The same private tail receives completed video file IDs on
`okou.video.poster.v1`. Its `MEDIA` binding takes an R2 stream for the verified
revision and requests a 640-pixel-wide JPEG at one second. The API stores it
as an owner-scoped system file. Ordinary attachments resolve the poster by
file ID. A current Library publication also receives the thumbnail and a
catalog change notification. The gallery switch only controls presentation.

The provider must support the codec and duration. Empty inputs and files of
100 MB or larger are skipped. Delivery and extraction are best effort. A
missing poster leaves upload, playback and download available. Neither
deployment nor rollback needs a migration or a historical backfill.

## Preview API deployment

The Turbo workflow deploys an API Worker and its private chat tail for each same-repository PR,
merge group and staging build that needs a live backend. It reuses the prepared
Neon branch. The App, CLI, Runner, callbacks and E2E use the same HTTPS origin,
`<ref>-api.omby.ai`, with `pr-<number>` or `staging` as the reference.
The preview gateway forwards to `okou-api-preview-<ref>.vm0.workers.dev`.
Older builds can still address that Worker directly. Both paths require the
same preview protection. The deploy script publishes the configured origin
without probing it. Verify the gateway marker and the serving SHA from
`/api/build-info` before using the preview.
Closing a PR releases the API Worker, its tail, then their Hyperdrive.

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
Zone routes, DNS and the independent OpenAI verification route are managed
outside the deployer.

To enable the short MCP URL after deploying the dual-origin API, keep
`MCP_RESOURCE_URL=https://api.okou.ai/mcp` for existing clients and device
login. Point `okou.ai/mcp*` and `okou.ai/.well-known/oauth-protected-resource/mcp*`
at the same Worker. The wildcards allow query strings. Exempt only the exact
paths `/mcp` and `/.well-known/oauth-protected-resource/mcp` from the apex
redirect to `www`. Keep the existing mobile association exceptions.

Check that unauthenticated MCP requests on each host return a 401 challenge
whose metadata identifies that host's resource. Verify OAuth and a read-only
tool call before advertising the short URL. Browser visits should reach the
localized setup page. Restore the apex redirect before rolling back to an API
version that only serves the original resource.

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
  `api.request` span for the route template. The `request_lifecycle` log
  includes required effects in `request_time_ms` and reports the final I/O
  wait separately in `request_io_join_ms`. Never add this log to the
  invocation count.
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
