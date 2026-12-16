# Contributing to Okou

[![Open in GitHub Codespaces](https://github.com/codespaces/badge.svg)](https://codespaces.new/okou-ai/okou?quickstart=1)

## Development Setup

Use the repository's [Dev Container](https://containers.dev/) for Node.js, pnpm,
PostgreSQL, and the other development tools. Install Docker (or OrbStack on
macOS) and Node.js on the host. From the cloned repository root, run:

```bash
npx @devcontainers/cli up --workspace-folder .
npx @devcontainers/cli exec --workspace-folder . zsh
```

The CLI enters the container directly. Use the [host browser](#browser-on-the-host)
for the local App. The development image includes pgvector because the
[baseline migration](turbo/packages/db/src/migrations/1078_baseline.sql) creates
the extension when initializing an empty database.

The supported Node and pnpm versions are declared in
[turbo/package.json](turbo/package.json). Install Git hooks with
`lefthook install` when configuring a new development checkout.

For development outside the container, [.node-version](.node-version) selects
the default Node.js version. Supported releases are Node.js 22.23.4+, 24.22.1+,
and 26.12.1+ within those major versions; older, end-of-life, and prerelease
versions are rejected. `scripts/prepare.sh` checks this before syncing
credentials or changing the local environment. Restart existing development
services after upgrading Node.js so they use the patched runtime.

## Environment

Native Android development has an independent Gradle project and command-line
SDK setup. See [Android setup and verification](android/README.md); its local
state-holder and Compose tests run without an emulator, pnpm, or local services.

Team members with the required 1Password access can use `scripts/sync-env.sh`.
For manual setup, copy the current templates from the repository root:

```bash
cp turbo/apps/api/.env.local.tpl turbo/apps/api/.env.local
cp turbo/apps/platform/.env.local.tpl turbo/apps/platform/.env.local
```

Replace the required `op://...` placeholders with your development credentials.
The templates describe the service-specific variables; Clerk supplies identity
and R2 supplies object storage. Generate a local `SECRETS_ENCRYPTION_KEY` with
`openssl rand -hex 32`. Do not commit local environment files or credentials.

Use `APP_URL=https://app.vm7.ai:8443` for the local Platform origin. Refer to
[the proxy guide](turbo/packages/proxy/README.md) for HTTPS, certificate tokens,
and public callback tunnel setup. Optional hosted sites use separate R2 hosted
site credentials and the `ZERO_HOST_DOMAIN` / `ZERO_HOST_SCHEME` settings from
the API template.

## Local Development

`scripts/prepare.sh` checks the local environment, syncs credentials, installs
dependencies, applies database migrations, and seeds development data. Use it
when setting up local development or repairing that environment; it is not a
prerequisite for documentation work.

To initialize a local database manually, set the API environment first.
The seed step uses development R2 credentials to load the connector catalog
and `DEV_MODEL_OPENROUTER_KEY` to configure chat. Without that key the seed
installs a placeholder. Rerun the seed after correcting the credentials.

```bash
cd turbo
pnpm install --frozen-lockfile
pnpm -F @okouai/db db:migrate
pnpm -F api db:dev-seed
```

Start the workspace development services from `turbo` with `pnpm dev`. For API
work requiring public callbacks, use `pnpm -F api dev`, which starts the API and
its development tunnel. The proxy routes the local surfaces as follows:

| Surface                       | Local HTTPS URL         | Direct HTTP port |
| ----------------------------- | ----------------------- | ---------------- |
| Platform                      | https://app.vm7.ai:8443 | 3002             |
| API                           | https://api.vm7.ai:8443 | 3001             |
| Marketing (separate checkout) | https://www.vm7.ai:8443 | 3042             |

The bare `vm7.ai:8443` host redirects to Marketing. See the
[Caddy configuration](turbo/packages/proxy/Caddyfile) for routing and the
[Desktop guide](desktop/README.md) for packaged macOS development.

The standalone API (`pnpm -F api dev` / `pnpm -F api start`) stops accepting
connections and cancels application work on `SIGTERM` or `SIGINT`. Requests
arriving on existing connections during shutdown receive 503, including health
checks. It lets cancellation cleanup drain naturally, with a four-second limit
before a nonzero forced exit closes remaining handles. This deadline stays in
effect even after HTTP connections close, and does not keep a drained process
alive. Vercel owns its separate function lifecycle; this policy does not change it.

### Browser on the host

Use the host browser for both local modes.
The container publishes only Caddy on `127.0.0.1:8443`. Make sure the two
development names below resolve to loopback on the host. With a trusted
[mkcert](https://github.com/FiloSottile/mkcert) CA on the host, generate the
leaf certificate from the repository root. Keep the CA private key on the host.

```bash
mkdir -p .certs
mkcert -cert-file .certs/dcu.pem -key-file .certs/dcu-key.pem \
  app.vm7.ai api.vm7.ai
```

With the workspace scripts configured, `dcu vm0` recreates the development
container. The local stack runs App and API without a Marketing checkout.
Recreating the container replaces its local PostgreSQL data. Use `dcz vm0`
to enter an existing container.

Set both Clerk publishable keys in the Platform environment file.
`scripts/sync-env.sh` resolves the latest uploaded Okou Browser extension.
For manual setup, set `OKOU_BROWSER_USE_EXTENSION_ID` as described in the
[extension guide](turbo/apps/browser-extension/README.md). After database
setup, start the App and API without a public tunnel or webhook listeners:

```bash
cd /workspaces/vm0/turbo
pnpm dev:local
```

Open https://app.vm7.ai:8443 in the host browser. Use `pnpm dev:status` to
check the routes. Stop the stack with Ctrl+C. If another workspace owns 8443,
set `OKOU_DEV_PORT` to a free port when creating a secondary container.
Use `dcpf <workspace>` once 8443 is free to forward the canonical port.

### Personal development settings

`scripts/sync-env.sh` regenerates `.env.local` files. It also injects
`turbo/apps/api/.env.dev.local` if present. This ignored file accepts the
following settings as local values or 1Password references. Replace the example
item names and omit any unused lines. Use a credential scoped to the
`user-artifact-private-dev` bucket and provide both R2 fields together.

```dotenv
CLERK_WEBHOOK_SIGNING_SECRET=op://Development/my-clerk-endpoint/signing-secret
R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID=op://Development/private-dev-r2/access-key-id
R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY=op://Development/private-dev-r2/secret-access-key
```

To pin a specific extension, add `OKOU_BROWSER_USE_EXTENSION_ID` to the same file.

### End-to-end chat with a development Runner

Use development credentials and a Stripe sandbox. For a new checkout, run
`scripts/sync-env.sh` from the repository root before database setup. It
overwrites local environment files, provisions the SSH key, and sets a shared
Runner secret and group for the API and deployment script. For manual setup,
set the same `RUNNER_DEFAULT_GROUP` (`vm0/local-<user>-<machine>`) and random
`OFFICIAL_RUNNER_SECRET` (`openssl rand -hex 32`) in `scripts/.env.local` and
`turbo/apps/api/.env.local`. Check the development host, Cloudflare and R2
settings in [the scripts template](scripts/.env.local.tpl).

1. Stop any existing local stack. From `turbo/`, run `pnpm dev:local --full`.
   This exposes the development API through a named Cloudflare tunnel to
   Caddy on loopback port 3043. Startup requires the Stripe CLI with a
   sandbox key, the workspace Clerk CLI and the local Pipe Worker. The API
   uses the Stripe listener's signing secret for this session.
2. Once per checkout, register the URL from `turbo/.dev-clerk-webhook-url`
   in the shared Clerk development instance. Keep the generated relay token
   private. Every endpoint should receive the same events, including
   `organization.created`, `organization.updated`, `organization.deleted`,
   `organizationInvitation.accepted`, `organizationMembership.created`,
   `organizationMembership.deleted`, `user.deleted` and `user.banned`.
   Save this endpoint's signing secret in the personal settings above, run
   `scripts/sync-env.sh` from the repository root and restart the stack.
   From `turbo/`, check that `curl -fsS "$(cat .dev-tunnel-url)/health"`
   returns `{"status":"ok"}`.
3. In a second terminal in `turbo/`, run `pnpm runner`. It builds the CLI and
   Runner, deploys to `RUNNER_LOCAL_HOST`, and checks service health. Allow
   space for the image build plus at least 74 GiB and 8 KiB free afterwards
   for the first sandbox. The Runner service is transient. Redeploy after
   a host reboot or a change to the group or secret.
4. Open the App, sign up with a Clerk test address, complete onboarding and
   send `hi`. Verify that a reply appears and the Run completes. If the workspace
   has no credits, check Clerk event delivery. For test top-ups, verify the
   Stripe sandbox webhook reached `/api/webhooks/stripe` and the balance changed.

Run `pnpm dev:status` in `turbo/` to check listener readiness and the last
delivery's HTTP status. A listening relay alone does not confirm delivery.
For a Clerk 401, check the endpoint's signing secret. Shared organizations
can receive member limit updates from multiple checkouts with different plans.

The tunnel routes `/v1/nodes/*` and `/v1/pipes/*` to the local Pipe Worker
on loopback port 8788. Restart the stack to rebuild the Worker. fal callbacks
use this tunnel while browser OAuth keeps its local origin. The public tunnel
blocks `/api/cron/*`. Only usage processing, chat search projection and image
reconciliation run locally on their `apps/api/vercel.json` schedules.
Stopping the stack stops these jobs and the listeners.

## Verification and Pull Requests

1. Branch from current `main`, implement a focused change, and inspect its diff.
2. Select checks for the changed files and consumers using
   [project verification](docs/testing.md#project-verification).
3. For tests, use the matching [testing guide](docs/testing.md). Prefer package
   scope, such as `pnpm -F @okouai/app exec vitest run <test-file>` from `turbo`.
   Run only one Vitest process at a time. Do not make full-repository build or
   test runs the default for an isolated change.
4. Documentation changes need formatting, valid references, and any specialized
   consumers. Run broader checks only when the changed scope requires them.
5. Commit using [commitlint.config.mjs](commitlint.config.mjs), push the branch,
   and open a PR. Report local checks separately from CI and deployment state.
   Required protected checks must pass before merge.

For release impact, check the affected package paths and changelog sections in
[release configuration](release-please-config.json). Workspace dependencies
can propagate version changes. Confirm the outcome in the generated release
PR and [workflow](.github/workflows/release-please.yml).

For schema changes, use [database migrations](turbo/packages/db/MIGRATIONS.md)
and [database development](docs/api/database.md). Do not
run production migrations as part of local setup.
