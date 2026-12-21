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

## Preview API deployment

The Turbo workflow deploys a single API Worker for each same-repository PR,
merge group and staging build that needs a live backend. It reuses the prepared
Neon branch. The App, CLI, Runner, callbacks and E2E use the same HTTPS origin,
`okou-api-preview-<ref>.vm0.workers.dev`, with `pr-<number>` or `staging` as
the reference. The API middleware still checks the preview automation credential.
CI publishes the preview link after `/health` succeeds and `/api/build-info`
reports the checkout SHA. Closing a PR releases that PR's Worker and Hyperdrive.

## Production Worker deployment

`pnpm -F api build` bundles the Worker into `dist-worker/`. The production
release builds `release_target` once, validates the environment, runs migration
checks and applies the migrations before deploying to `okou-api-production`.
The deployer uses the existing Neon `production` branch's direct connection for
Hyperdrive with query caching disabled. It never creates or seeds a Neon branch.

Hyperdrive discovery reads every inventory page before reconciling the exact
Worker name. Deployments reuse the existing configuration ID even when preview
configurations fill earlier pages. An unreadable or malformed page stops the
operation before any deployment or cleanup mutation.

Before the first deployment, configure all three
`CF_API_GCP_MTLS_<field>_PRODUCTION` variables in the repository or GitHub
`production` environment, using a separate production certificate/provider and
an exact-subject grant on the production service account. The existing
`CF_API_WORKER_DEPLOY_API_TOKEN` must permit Worker deployment, Hyperdrive
reconciliation, and use of that certificate in `CF_ACCOUNT_ID`. Certificate
provisioning, private-key backup, and rotation remain operator-owned.

Production needs two dedicated native OTLP destinations. See
[Worker observability](#worker-observability) for their configuration.

Release verification checks `/health` and the exact release SHA at
`/api/build-info` on `https://api.okou.ai`. The `workers.dev` origin also uses
production authentication and data.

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
workflow verifies 100% deployment, public health and the serving commit.

## Worker observability

Cloudflare exports logs and traces [directly to Axiom](https://developers.cloudflare.com/observability/export/opentelemetry/axiom/).
Provision the managed destinations outside CI.
Use Axiom's OTLP `/v1/logs` and `/v1/traces` endpoints with a separate ingest-only
credential and `X-Axiom-Dataset` for each destination.

| Worker         | GitHub Actions variable                | Cloudflare destination slug | Axiom dataset         |
| -------------- | -------------------------------------- | --------------------------- | --------------------- |
| PR and staging | `CF_API_LOGS_DESTINATION`              | `okou-api-dev-logs`         | `okou-cf-logs-dev`    |
| PR and staging | `CF_API_TRACES_DESTINATION`            | `okou-api-dev-traces`       | `okou-cf-traces-dev`  |
| Production     | `CF_API_LOGS_DESTINATION_PRODUCTION`   | `okou-api-prod-logs`        | `okou-cf-logs-prod`   |
| Production     | `CF_API_TRACES_DESTINATION_PRODUCTION` | `okou-api-prod-traces`      | `okou-cf-traces-prod` |

CI checks the slugs and environment suffix before build or Hyperdrive changes.
Verify the destination URLs, signal types and datasets separately. Keep each
destination stable while any deployed or rollback version references it.

Application logs have a 100% sampling rate in all environments. Workers use
[head sampling](https://developers.cloudflare.com/workers/observability/traces/#sampling)
to trace 10% of production requests and 100% of PR and staging requests.
Logs can carry a trace ID even when the trace was not sampled. To verify
delivery, match a sampled `api.request` span to its logs by trace ID and
release SHA.

Workers redact query strings and disable automatic invocation logs. Request
records use route templates or `unmatched`. Database spans carry operation
names and timings without SQL text. Automatic handler and outbound fetch
spans can still contain URL paths. Keep credentials out of URLs.

- For **request RED**, parse `body` with `parse_json(tostring(body))`. Filter
  by `resource.cloudflare.script_name`, `okou_runtime` and the logical
  `request-log` dataset in `axiom_dataset`. Exclude lifecycle events. Group
  by method and route template to measure request rate, HTTP 5xx rate and
  `request_time_ms` percentiles.
- For **SQL RED**, group sampled PostgreSQL spans by operation. Calculate
  error rates from known `okou.outcome` values. Report the sample size and
  missing outcomes. Multiply observed counts by ten only for production
  Worker traces collected at 10%.
  Calculate latency percentiles directly from the sampled durations.
- For **Run latency**, combine operation records across the native and
  existing datasets before computing percentiles. Include both log sources
  in **billing monitors**.

Private run snapshots may contain prompts. These continue to use the dedicated
run-context store with request-owned background delivery. The Runner upload
route retains its separate system, metrics and network data writes, including
the verified receipt required to acknowledge OOM evidence. Never send these
payloads to the general log destination or treat a console write as a receipt.
