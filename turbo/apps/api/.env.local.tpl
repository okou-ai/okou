# Required: Database
DATABASE_URL=postgresql://postgres:postgres@localhost:5432/postgres

# Put the Clerk endpoint secret and private R2 credentials in .env.dev.local.
# scripts/sync-env.sh injects that optional file after the shared template.
# Required: Authentication (Clerk)
CLERK_SECRET_KEY=op://Development/clerk/CLERK_SECRET_KEY
CLERK_PUBLISHABLE_KEY=op://Development/clerk/CLERK_PUBLISHABLE_KEY
CLERK_WEBHOOK_SIGNING_SECRET=op://Development/clerk/CLERK_WEBHOOK_SIGNING_SECRET

# For local subscription login, export these client IDs from Doppler vm0/dev.
# CODEX_OAUTH_CLIENT_ID=
# CLAUDE_CODE_OAUTH_CLIENT_ID=

# Optional: external MCP resource server.
# Use the exact MCP resource and issuer configured in Clerk.
# MCP_RESOURCE_URL=https://api.example.test/mcp
# MCP_OAUTH_ISSUER=https://your-instance.clerk.accounts.dev

# Required: API and app URLs
OKOU_API_BACKEND_URL=https://api.vm7.ai:8443
FEISHU_CALLBACK_BASE_URL=https://api.vm7.ai:8443
# Optional, separate Lark store application. Never reuse a custom bot identity.
# LARK_OFFICIAL_APP_ID=
# LARK_OFFICIAL_APP_SECRET=
# LARK_OFFICIAL_VERIFICATION_TOKEN=
# LARK_OFFICIAL_ENCRYPT_KEY=
APP_URL=https://app.vm7.ai:8443

# Clerk machine authentication for API integrations
OKOU_MACHINE_SECRET_KEY=op://Development/clerk/OKOU_MACHINE_SECRET_KEY

# Required: API deploy stage tag
ENV=development

# Required: git commit SHA used as OTel service.version and Sentry release
GIT_COMMIT_SHA=local-dev

# Optional: Sandbox Runtime (Vercel Sandbox access-token auth)
VERCEL_TEAM_ID=op://Development/vercel/VERCEL_TEAM_ID
VERCEL_PROJECT_ID_API=op://Development/vercel/VERCEL_PROJECT_ID_API
VERCEL_TOKEN=op://Development/vercel/VERCEL_TOKEN

# Required: Object Storage (Cloudflare R2)
CF_ACCOUNT_ID=op://Development/cloudflare/CF_ACCOUNT_ID
R2_ACCOUNT_ID=op://Development/cloudflare/R2_ACCOUNT_ID
R2_ACCESS_KEY_ID=op://Development/cloudflare/R2_ACCESS_KEY_ID
R2_SECRET_ACCESS_KEY=op://Development/cloudflare/R2_SECRET_ACCESS_KEY
R2_USER_STORAGES_BUCKET_NAME=op://Development/cloudflare/R2_USER_STORAGES_BUCKET_NAME
# Android update discovery reads the release publisher's static bucket directly.
# Supply a token scoped to that bucket; no user-storage credential fallback.
R2_STATIC_BUCKET_NAME=
R2_STATIC_ACCESS_KEY_ID=
R2_STATIC_SECRET_ACCESS_KEY=
# Private uploads and generation require scoped private-bucket credentials.
R2_PRIVATE_ARTIFACTS_BUCKET_NAME=user-artifact-private-dev
R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID=
R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY=
R2_USER_ARTIFACTS_BUCKET_NAME=user-artifact-dev
R2_USER_ARTIFACTS_ACCESS_KEY_ID=op://Development/cloudflare/R2_USER_ARTIFACTS_ACCESS_KEY_ID
R2_USER_ARTIFACTS_SECRET_ACCESS_KEY=op://Development/cloudflare/R2_USER_ARTIFACTS_SECRET_ACCESS_KEY
PUBLIC_ARTIFACTS_BASE_URL=https://cdn.vm7.io
OKOU_PUBLIC_ARTIFACTS_BASE_URL=https://cdn.vm7.io
PUBLIC_ARTIFACT_SHARES_BASE_URL=https://files.sites.vm7.io

# Optional: Hosted static sites (use a separate R2 token scoped to this bucket)
R2_HOSTED_SITES_BUCKET_NAME=op://Development/cloudflare/R2_HOSTED_SITES_BUCKET_NAME
R2_HOSTED_SITES_ACCESS_KEY_ID=op://Development/cloudflare/R2_HOSTED_SITES_ACCESS_KEY_ID
R2_HOSTED_SITES_SECRET_ACCESS_KEY=op://Development/cloudflare/R2_HOSTED_SITES_SECRET_ACCESS_KEY
OKOU_PUBLIC_HOST_DOMAIN=sites.vm7.io
OKOU_HOST_SCHEME=https

# Optional: Realtime (Ably)
ABLY_API_KEY=op://Development/ably/ABLY_API_KEY

# Required: Observability (Axiom)
AXIOM_TOKEN_SESSIONS=op://Development/axiom/AXIOM_TOKEN_SESSIONS
AXIOM_TOKEN_TELEMETRY=op://Development/axiom/AXIOM_TOKEN_TELEMETRY
AXIOM_DATASET_SUFFIX=dev

# Optional: Subscription token usage query (Axiom read-only query token)
AXIOM_USAGE_QUERY_TOKEN=

# Optional: PostHog project ingestion key (not a personal API token).
# Leave unset locally; capture is production-only and uses the App's ingest origin.
POSTHOG_KEY=
# POSTHOG_HOST=https://j.okou.io

# Required: Secrets encryption
SECRETS_ENCRYPTION_KEY=op://Development/vm0/SECRETS_ENCRYPTION_KEY

# Optional: AWS KMS stored-secret encryption for local/test dual-write
SECRETS_KMS_KEY_ID=op://Development/aws-kms/SECRETS_KMS_KEY_ID
AWS_REGION=op://Development/aws-kms/AWS_REGION
AWS_ACCESS_KEY_ID=op://Development/aws-kms/AWS_ACCESS_KEY_ID
AWS_SECRET_ACCESS_KEY=op://Development/aws-kms/AWS_SECRET_ACCESS_KEY

# Optional: Slack Integration
SLACK_OAUTH_CLIENT_ID=op://Development/slack/SLACK_OAUTH_CLIENT_ID
SLACK_OAUTH_CLIENT_SECRET=op://Development/slack/SLACK_OAUTH_CLIENT_SECRET
SLACK_SIGNING_SECRET=op://Development/slack/SLACK_SIGNING_SECRET

# Optional: Discord integration. Leave unset until a test application is approved.
# App-level credentials are never stored in per-guild installation rows.
DISCORD_BOT_TOKEN=
DISCORD_APPLICATION_ID=
DISCORD_PUBLIC_KEY=
DISCORD_GATEWAY_SECRET=
# Set true only when the bot has the MESSAGE_CONTENT intent enabled.

# Optional: Official Telegram Bot
TELEGRAM_OFFICIAL_BOT_TOKEN=op://Development/telegram/TELEGRAM_OFFICIAL_BOT_TOKEN
TELEGRAM_OFFICIAL_BOT_USERNAME=op://Development/telegram/TELEGRAM_OFFICIAL_BOT_USERNAME
TELEGRAM_OFFICIAL_WEBHOOK_SECRET=op://Development/telegram/TELEGRAM_OFFICIAL_WEBHOOK_SECRET

# Required: OpenAI (voice-chat ephemeral token minting, STT, TTS)
OPENAI_API_KEY=op://Development/openai/OPENAI_API_KEY

# Optional: managed OpenRouter key seeded for Auto, auxiliary generation and voice by `dev-seed`
DEV_MODEL_OPENROUTER_KEY=op://Development/openrouter/Section_ak7dvythmldarvk4dodjs4ecyq/OPENROUTER_API_KEY

# Optional FCM workload identity. The deployed project and provider retain their existing names.
# Configure all three together; runtime OIDC is supplied by Vercel.
GCP_LLM_PROJECT_ID=
GCP_LLM_WORKLOAD_IDENTITY_PROVIDER=
GCP_FCM_SERVICE_ACCOUNT_EMAIL=

# Optional: fal media generation
FAL_KEY=op://Development/fal/FAL_KEY


# Optional: Airtable OAuth Connector
AIRTABLE_OAUTH_CLIENT_ID=op://Development/airtable/AIRTABLE_OAUTH_CLIENT_ID
AIRTABLE_OAUTH_CLIENT_SECRET=op://Development/airtable/AIRTABLE_OAUTH_CLIENT_SECRET

# Optional: GitHub OAuth Connector
GH_OAUTH_CLIENT_ID=op://Development/github/GH_OAUTH_CLIENT_ID
GH_OAUTH_CLIENT_SECRET=op://Development/github/GH_OAUTH_CLIENT_SECRET

# Optional: Cloudflare OAuth Connector
CLOUDFLARE_OAUTH_CLIENT_ID=op://Development/cloudflare/CLOUDFLARE_OAUTH_CLIENT_ID
CLOUDFLARE_OAUTH_CLIENT_SECRET=op://Development/cloudflare/CLOUDFLARE_OAUTH_CLIENT_SECRET

# Optional: Notion OAuth Connector
NOTION_OAUTH_CLIENT_ID=op://Development/notion/NOTION_OAUTH_CLIENT_ID
NOTION_OAUTH_CLIENT_SECRET=op://Development/notion/NOTION_OAUTH_CLIENT_SECRET

# Optional: Google OAuth Connector (Gmail, Calendar, Drive, etc.)
GOOGLE_OAUTH_CLIENT_ID=op://Development/google/GOOGLE_OAUTH_CLIENT_ID
GOOGLE_OAUTH_CLIENT_SECRET=op://Development/google/GOOGLE_OAUTH_CLIENT_SECRET

# Optional: Gmail Pub/Sub mailbox event automation
GMAIL_PUBSUB_TOPIC_NAME=op://Development/gmail/GMAIL_PUBSUB_TOPIC_NAME
GMAIL_PUBSUB_PUSH_AUDIENCE=op://Development/gmail/GMAIL_PUBSUB_PUSH_AUDIENCE
GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL=op://Development/gmail/GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL

# Optional: Google Ads API developer token
GOOGLE_ADS_DEVELOPER_TOKEN=op://Development/google/GOOGLE_ADS_DEVELOPER_TOKEN

# Managed browser provider (Browser Use)
OKOU_BROWSER_USE_API_KEY=op://Development/browser-use/OKOU_BROWSER_USE_API_KEY
# sync-env resolves the latest Okou Browser upload unless pinned in .env.dev.local.
OKOU_BROWSER_USE_EXTENSION_ID=

# Optional: Steam Web API
STEAM_WEB_API_KEY=op://Development/steam/STEAM_WEB_API_KEY

# Optional: Finicity Open Banking
FINICITY_APP_KEY=op://Development/finicity/FINICITY_APP_KEY
FINICITY_APP_SECRET=op://Development/finicity/FINICITY_APP_SECRET
FINICITY_PARTNER_ID=op://Development/finicity/FINICITY_PARTNER_ID

# Optional: Microsoft OAuth Connector (Outlook Calendar, etc.)
MICROSOFT_OAUTH_CLIENT_ID=op://Development/microsoft/MICROSOFT_OAUTH_CLIENT_ID
MICROSOFT_OAUTH_CLIENT_SECRET=op://Development/microsoft/MICROSOFT_OAUTH_CLIENT_SECRET

# Optional: Microsoft Teams Bot
MICROSOFT_TEAMS_BOT_APP_ID=op://Development/microsoft/MICROSOFT_TEAMS_BOT_APP_ID
MICROSOFT_TEAMS_BOT_APP_PASSWORD=op://Development/microsoft/MICROSOFT_TEAMS_BOT_APP_PASSWORD
MICROSOFT_TEAMS_APP_TENANT_ID=op://Development/microsoft/MICROSOFT_TEAMS_APP_TENANT_ID

# Optional: HubSpot OAuth Connector
HUBSPOT_OAUTH_CLIENT_ID=op://Development/hubspot/HUBSPOT_OAUTH_CLIENT_ID
HUBSPOT_OAUTH_CLIENT_SECRET=op://Development/hubspot/HUBSPOT_OAUTH_CLIENT_SECRET

# Optional: Close OAuth Connector
CLOSE_OAUTH_CLIENT_ID=op://Development/close/CLOSE_OAUTH_CLIENT_ID
CLOSE_OAUTH_CLIENT_SECRET=op://Development/close/CLOSE_OAUTH_CLIENT_SECRET

# Optional: Deel OAuth Connector
DEEL_OAUTH_CLIENT_ID=op://Development/deel/DEEL_OAUTH_CLIENT_ID
DEEL_OAUTH_CLIENT_SECRET=op://Development/deel/DEEL_OAUTH_CLIENT_SECRET

# Optional: DocuSign OAuth Connector
DOCUSIGN_OAUTH_CLIENT_ID=op://Development/docusign/DOCUSIGN_OAUTH_CLIENT_ID
DOCUSIGN_OAUTH_CLIENT_SECRET=op://Development/docusign/DOCUSIGN_OAUTH_CLIENT_SECRET

# Optional: Dropbox OAuth Connector
DROPBOX_OAUTH_CLIENT_ID=op://Development/dropbox/DROPBOX_OAUTH_CLIENT_ID
DROPBOX_OAUTH_CLIENT_SECRET=op://Development/dropbox/DROPBOX_OAUTH_CLIENT_SECRET

# Optional: Linear OAuth Connector
LINEAR_OAUTH_CLIENT_ID=op://Development/linear/LINEAR_OAUTH_CLIENT_ID
LINEAR_OAUTH_CLIENT_SECRET=op://Development/linear/LINEAR_OAUTH_CLIENT_SECRET

# Optional: Figma OAuth Connector
FIGMA_OAUTH_CLIENT_ID=op://Development/figma/FIGMA_OAUTH_CLIENT_ID
FIGMA_OAUTH_CLIENT_SECRET=op://Development/figma/FIGMA_OAUTH_CLIENT_SECRET

# Optional: X OAuth Connector
X_OAUTH_CLIENT_ID=op://Development/x/X_OAUTH_CLIENT_ID
X_OAUTH_CLIENT_SECRET=op://Development/x/X_OAUTH_CLIENT_SECRET

# Optional: Vercel OAuth Connector
VERCEL_OAUTH_CLIENT_ID=op://Development/vercel/VERCEL_OAUTH_CLIENT_ID
VERCEL_OAUTH_CLIENT_SECRET=op://Development/vercel/VERCEL_OAUTH_CLIENT_SECRET
VERCEL_INTEGRATION_SLUG=op://Development/vercel/VERCEL_INTEGRATION_SLUG

# Optional: Sentry OAuth Connector
SENTRY_OAUTH_CLIENT_ID=op://Development/sentry/SENTRY_OAUTH_CLIENT_ID
SENTRY_OAUTH_CLIENT_SECRET=op://Development/sentry/SENTRY_OAUTH_CLIENT_SECRET

# Optional: Xero OAuth Connector
XERO_OAUTH_CLIENT_ID=op://Development/xero/XERO_OAUTH_CLIENT_ID
XERO_OAUTH_CLIENT_SECRET=op://Development/xero/XERO_OAUTH_CLIENT_SECRET

# Optional: Todoist OAuth Connector
TODOIST_OAUTH_CLIENT_ID=op://Development/todoist/TODOIST_OAUTH_CLIENT_ID
TODOIST_OAUTH_CLIENT_SECRET=op://Development/todoist/TODOIST_OAUTH_CLIENT_SECRET

# Optional: Monday.com OAuth Connector
MONDAY_OAUTH_CLIENT_ID=op://Development/monday/MONDAY_OAUTH_CLIENT_ID
MONDAY_OAUTH_CLIENT_SECRET=op://Development/monday/MONDAY_OAUTH_CLIENT_SECRET

# Optional: Meta Ads OAuth Connector
META_ADS_OAUTH_CLIENT_ID=op://Development/meta-ads/META_ADS_OAUTH_CLIENT_ID
META_ADS_OAUTH_CLIENT_SECRET=op://Development/meta-ads/META_ADS_OAUTH_CLIENT_SECRET

# Optional: Canva OAuth Connector
CANVA_OAUTH_CLIENT_ID=op://Development/canva/CANVA_OAUTH_CLIENT_ID
CANVA_OAUTH_CLIENT_SECRET=op://Development/canva/CANVA_OAUTH_CLIENT_SECRET

# Optional: Webflow OAuth Connector
WEBFLOW_OAUTH_CLIENT_ID=op://Development/webflow/WEBFLOW_OAUTH_CLIENT_ID
WEBFLOW_OAUTH_CLIENT_SECRET=op://Development/webflow/WEBFLOW_OAUTH_CLIENT_SECRET

# Optional: Stripe OAuth Connector
STRIPE_OAUTH_CLIENT_ID=op://Development/stripe/STRIPE_OAUTH_CLIENT_ID
STRIPE_OAUTH_CLIENT_SECRET=op://Development/stripe/STRIPE_OAUTH_CLIENT_SECRET

# Optional: Stripe Billing (subscription + credits)
STRIPE_SECRET_KEY=op://Development/stripe/STRIPE_SECRET_KEY
STRIPE_CONCURRENCY_PORTAL_CONFIGURATION_ID=op://Development/stripe/STRIPE_CONCURRENCY_PORTAL_CONFIGURATION_ID
STRIPE_WEBHOOK_SECRET=op://Development/stripe/STRIPE_WEBHOOK_SECRET
OKOU_PRICE_PRO=op://Development/stripe/OKOU_PRICE_PRO
OKOU_PRICE_TEAM=op://Development/stripe/OKOU_PRICE_TEAM
OKOU_PRICE_USAGE_PACK_PLAN_PRO=op://Development/stripe/OKOU_PRICE_USAGE_PACK_PLAN_PRO
OKOU_PRICE_USAGE_PACK_PLAN_TEAM=op://Development/stripe/OKOU_PRICE_USAGE_PACK_PLAN_TEAM
OKOU_PRICE_USAGE_PACK_20=op://Development/stripe/OKOU_PRICE_USAGE_PACK_20
OKOU_PRICE_USAGE_PACK_50=op://Development/stripe/OKOU_PRICE_USAGE_PACK_50
OKOU_PRICE_USAGE_PACK_100=op://Development/stripe/OKOU_PRICE_USAGE_PACK_100
OKOU_PRICE_USAGE_PACK_200=op://Development/stripe/OKOU_PRICE_USAGE_PACK_200
ATOM_GRANT_PRICE=op://Development/stripe/ATOM_GRANT_PRICE
OKOU_PRICE_CUSTOM_CREDITS=op://Development/stripe/OKOU_PRICE_CUSTOM_CREDITS
OKOU_PRICE_CUSTOM_CREDIT_UNIT=op://Development/stripe/OKOU_PRICE_CUSTOM_CREDIT_UNIT
# Optional Stripe grant contract. Register the same Price IDs with issuers.
OKOU_PRICE_PLAN_GRANT_PRO=
OKOU_PRICE_PLAN_GRANT_TEAM=
OKOU_PRICE_CREDIT_SINGLE=
OKOU_PRICE_CONCURRENCY=op://Development/stripe/OKOU_PRICE_CONCURRENCY

# Optional: AgentPhone (Phone/iMessage Channel)
AGENTPHONE_API_KEY=op://Development/agentphone/AGENTPHONE_API_KEY
AGENTPHONE_API_BASE_URL=https://api.agentphone.to
AGENTPHONE_AGENT_ID=op://Development/agentphone/AGENTPHONE_AGENT_ID
AGENTPHONE_PHONE_NUMBER=op://Development/agentphone/AGENTPHONE_PHONE_NUMBER
AGENTPHONE_WEBHOOK_SECRET=op://Development/agentphone/AGENTPHONE_WEBHOOK_SECRET
# Optional WhatsApp country calling prefixes, e.g. +49,+55,+90.
# Empty or unset disables country filtering.
WHATSAPP_ALLOWED_COUNTRY_PREFIXES=

# Optional: Blog Configuration
BLOG_DATA_SOURCE=strapi
STRAPI_URL=

# Optional: Error Tracking (Sentry)
SENTRY_DSN=

# Optional: Github App for Integration
GITHUB_APP_CLIENT_ID=op://Development/github/GITHUB_APP_CLIENT_ID
GITHUB_APP_CLIENT_SECRET=op://Development/github/GITHUB_APP_CLIENT_SECRET
GITHUB_APP_ID=op://Development/github/GITHUB_APP_ID
GITHUB_APP_PRIVATE_KEY=op://Development/github/GITHUB_APP_PRIVATE_KEY
GITHUB_APP_SLUG=op://Development/github/GITHUB_APP_SLUG
GITHUB_APP_WEBHOOK_SECRET=op://Development/github/GITHUB_APP_WEBHOOK_SECRET

# Optional: Web Push (VAPID)
VAPID_PUBLIC_KEY=op://Development/vapid/VAPID_PUBLIC_KEY
VAPID_PRIVATE_KEY=op://Development/vapid/VAPID_PRIVATE_KEY

# Optional: Self-hosted Runner (for local development with runner on dev-1)
# RUNNER_DEFAULT_GROUP is auto-configured by sync-env.sh; do not add here.
OFFICIAL_RUNNER_SECRET=0000000000000000000000000000000000000000000000000000000000000000

# Private development uses loopback. Public development supplies a fresh
# cron secret and the tunnel's WSS origin at startup.
OKOU_PIPE_RELAY_URL=ws://127.0.0.1:8788
CRON_SECRET=local-dev-cron-secret

# Optional native push. Production credentials must never be used for sandbox.
APNS_PRIVATE_KEY_BASE64=
APNS_KEY_ID=
APNS_TEAM_ID=
APNS_SANDBOX_PRIVATE_KEY_BASE64=
APNS_SANDBOX_KEY_ID=
APNS_SANDBOX_TEAM_ID=

# PostHog survey destination credential; keep reward offers disabled until configured.
BILLING_FEEDBACK_WEBHOOK_SECRET=
