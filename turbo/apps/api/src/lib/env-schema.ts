import { createEnv } from "@t3-oss/env-core";
import { array, coerce, email, string, url, uuid, enum as zEnum } from "zod";

import { singleton } from "./singleton";

/**
 * Deployment tooling validates its environment with this schema and publishes
 * the decoded result under this name. Runtimes that receive it only parse it.
 */
export const VALIDATED_API_ENV = "API_VALIDATED_ENV";

const httpsOrigin = url().refine((value) => {
  const origin = new URL(value);
  return origin.protocol === "https:" && value === origin.origin;
}, "Expected an HTTPS origin without a path or credentials");

// Split by concern only to keep each schema builder readable.
function coreEnvSchema() {
  return {
    APNS_PRIVATE_KEY_BASE64: string().min(1).optional(),
    APNS_KEY_ID: string()
      .regex(/^[A-Z0-9]{10}$/u)
      .optional(),
    APNS_TEAM_ID: string()
      .regex(/^[A-Z0-9]{10}$/u)
      .optional(),
    APNS_SANDBOX_PRIVATE_KEY_BASE64: string().min(1).optional(),
    APNS_SANDBOX_KEY_ID: string()
      .regex(/^[A-Z0-9]{10}$/u)
      .optional(),
    APNS_SANDBOX_TEAM_ID: string()
      .regex(/^[A-Z0-9]{10}$/u)
      .optional(),
    DATABASE_URL: string().min(1),
    CLERK_SECRET_KEY: string().min(1),
    CLERK_PUBLISHABLE_KEY: string().min(1),
    MCP_RESOURCE_URL: url().optional(),
    MCP_OAUTH_ISSUER: url().optional(),
    MCP_CLERK_ENABLED: zEnum(["true", "false"]).default("false"),
    SECRETS_ENCRYPTION_KEY: string().length(64),
    SECRETS_KMS_KEY_ID: string().min(1).optional(),
    OFFICIAL_RUNNER_SECRET: string().length(64),
    OPENAI_API_KEY: string().min(1),
    FAL_WEBHOOK_BASE_URL: httpsOrigin.optional(),
    DASHSCOPE_API_KEY: string().min(1).optional(),
    DASHSCOPE_WORKSPACE_ID: string()
      .regex(/^[a-z0-9-]{1,63}$/u)
      .optional(),
    FAL_KEY: string().min(1).optional(),
    // Validated together at Google workload identity operation boundaries.
    GCP_LLM_PROJECT_ID: string().optional(),
    GCP_MTLS_WORKLOAD_IDENTITY_PROVIDER: string().optional(),
    GCP_FCM_SERVICE_ACCOUNT_EMAIL: string().optional(),
    GCP_MTLS_CERTIFICATE_CHAIN: string().optional(),
    OKOU_DATA_ROUTER_URL: url().optional(),
    OKOU_DATA_TOKEN: string().min(1).optional(),
    OPENROUTER_PROXY_URL: httpsOrigin.optional(),
    OPENROUTER_PROXY_TOKEN: string().min(1).optional(),
    OKOU_BROWSER_USE_API_KEY: string().min(1).optional(),
    OKOU_BROWSER_USE_EXTENSION_ID: string().trim().pipe(uuid()),
    STEAM_WEB_API_KEY: string().min(1).optional(),
    LINK_OAUTH_CLIENT_ID: string().min(1).optional(),
    LINK_OAUTH_CLIENT_SECRET: string().min(1).optional(),
    LINK_STRIPE_PUBLISHABLE_KEY: string()
      .regex(/^pk_(live|test)_/)
      .optional(),
    FINICITY_APP_KEY: string().min(1).optional(),
    FINICITY_APP_SECRET: string().min(1).optional(),
    FINICITY_PARTNER_ID: string().min(1).optional(),
    FINICITY_WEBHOOK_BASE_URL: url().optional(),
    SENTRY_DSN: url().optional(),
    POSTHOG_KEY: string().min(1).optional(),
    POSTHOG_HOST: httpsOrigin.default("https://j.okou.io"),
    DESKTOP_UPDATE_MANIFEST_URL: url().default(
      "https://static.okou.io/desktop-updates/okou/manifest.json",
    ),
    OKOU_RELAY_ENV: zEnum(["preview", "staging", "production"]).optional(),
    OKOU_RELAY_TOKEN_PRIVATE_KEY: string().min(1).optional(),
    GIT_COMMIT_SHA: string(),
    ENV: zEnum(["production", "preview", "development"]),
    VITEST: zEnum(["true", "false"]).default("false"),
    OKOU_DEBUG: string().default(""),
    VERCEL_AUTOMATION_BYPASS_SECRET: string().min(1).optional(),
  } as const;
}

function serviceEnvSchema() {
  return {
    // Public origin of this API deployment. Every URL the API hands to users,
    // providers or its own internal callbacks is built from it.
    OKOU_API_BACKEND_URL: url(),
    FEISHU_CALLBACK_BASE_URL: url(),
    APP_URL: url(),
    RESEND_API_KEY: string().min(1).optional(),
    RESEND_WEBHOOK_SECRET: string().min(1).optional(),
    RESEND_FROM_DOMAIN: string().min(1).optional(),
    NOTION_WEBHOOK_STAGING_ID: uuid().toLowerCase().optional(),
    NOTION_WEBHOOK_TRUSTED_IDS: string()
      .transform((value) => {
        return value.split(",");
      })
      .pipe(array(string().trim().toLowerCase().pipe(uuid())).min(1).max(2))
      .optional(),
    GMAIL_PUBSUB_TOPIC_NAME: string().min(1).optional(),
    GMAIL_PUBSUB_PUSH_AUDIENCE: url().optional(),
    GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL: email().optional(),
    GOOGLE_FORMS_PUBSUB_TOPIC_NAME: string().min(1).optional(),
    GOOGLE_FORMS_PUBSUB_PUSH_AUDIENCE: url().optional(),
    GOOGLE_FORMS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL: email().optional(),
    GOOGLE_WORKSPACE_EVENTS_PUBSUB_TOPIC_NAME: string().min(1).optional(),
    GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_AUDIENCE: url().optional(),
    GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL:
      email().optional(),
    CRON_SECRET: string().min(1),
    INSTATUS_WEBHOOK_SECRET: string().min(1).optional(),
    BILLING_FEEDBACK_WEBHOOK_SECRET: string().min(32).optional(),
    // Emergency kill switch for retired Workflow attachment package deletion.
    WORKFLOW_ATTACHMENT_CLEANUP_ENABLED: zEnum(["true", "false"]).default(
      "true",
    ),
    // Emergency kill switch for deleting old non-HEAD Memory versions.
    MEMORY_VERSION_RETENTION_ENABLED: zEnum(["true", "false"]).default("true"),
    R2_ACCESS_KEY_ID: string().min(1),
    R2_ACCOUNT_ID: string().min(1),
    R2_SECRET_ACCESS_KEY: string().min(1),
    R2_USER_STORAGES_BUCKET_NAME: string().min(1),
    R2_STATIC_BUCKET_NAME: string().min(1).optional(),
    R2_STATIC_ACCESS_KEY_ID: string().min(1).optional(),
    R2_STATIC_SECRET_ACCESS_KEY: string().min(1).optional(),
    R2_PREFILL_BUCKET_NAME: string().min(1).optional(),
    R2_PREFILL_ACCESS_KEY_ID: string().min(1).optional(),
    R2_PREFILL_SECRET_ACCESS_KEY: string().min(1).optional(),
    R2_PRIVATE_ARTIFACTS_BUCKET_NAME: string().min(1).optional(),
    R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID: string().min(1).optional(),
    R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY: string().min(1).optional(),
    R2_USER_ARTIFACTS_BUCKET_NAME: string().min(1),
    R2_USER_ARTIFACTS_ACCESS_KEY_ID: string().min(1),
    R2_USER_ARTIFACTS_SECRET_ACCESS_KEY: string().min(1),
    // Link layouts (lib/link-layout.ts): OKOU_* origins serve the current
    // layout; PUBLIC_ARTIFACTS_BASE_URL and ZERO_HOST_* only rebuild links for
    // content stored in the read-only legacy layout.
    PUBLIC_ARTIFACTS_BASE_URL: url(),
    OKOU_PUBLIC_ARTIFACTS_BASE_URL: url(),
    PUBLIC_ARTIFACT_SHARES_BASE_URL: url().optional(),
    HOSTED_SITE_DOMAIN_CONNECT_CLOUDFLARE_HOSTNAMES: string().min(1).optional(),
    HOSTED_SITE_DOMAIN_CONNECT_PRIVATE_KEY_BASE64: string().min(1).optional(),
    HOSTED_SITE_DOMAIN_CONNECT_KEY_HOST: string()
      .regex(/^[a-z0-9_-]+$/u)
      .optional(),
    HOSTED_SITE_CUSTOM_DOMAIN_API_TOKEN: string().min(1).optional(),
    HOSTED_SITE_CUSTOM_DOMAIN_ZONE_ID: string()
      .regex(/^[a-f0-9]{32}$/u)
      .optional(),
    HOSTED_SITE_CUSTOM_DOMAIN_WORKER: string()
      .min(1)
      .default("zero-host-worker"),
    HOSTED_SITE_CUSTOM_DOMAIN_TARGET: string()
      .regex(/^[a-z0-9.-]+$/u)
      .optional(),
    HOSTED_SITE_CUSTOM_DOMAIN_APEX_ADDRESSES: string().optional(),
    R2_HOSTED_SITES_BUCKET_NAME: string().min(1).optional(),
    R2_HOSTED_SITES_ACCESS_KEY_ID: string().min(1).optional(),
    R2_HOSTED_SITES_SECRET_ACCESS_KEY: string().min(1).optional(),
    OKOU_PUBLIC_HOST_DOMAIN: string().min(1),
    OKOU_HOST_SCHEME: zEnum(["http", "https"]),
    // Legacy-layout sites.vm0.io URLs retain their own domain and scheme.
    ZERO_HOST_DOMAIN: string().min(1).default("sites.vm0.io"),
    ZERO_HOST_SCHEME: zEnum(["http", "https"]).default("https"),
    S3_ENDPOINT: url().optional(),
    S3_REGION: string().min(1).optional(),
    S3_FORCE_PATH_STYLE: zEnum(["true", "false"]).optional(),
    S3_PUBLIC_ENDPOINT: url().optional(),
  } as const;
}

function billingAndMessagingEnvSchema() {
  const priceIdsSchema = string()
    .optional()
    .transform((value) => {
      return value
        ?.split(",")
        .map((priceId) => {
          return priceId.trim();
        })
        .filter((priceId) => {
          return priceId.length > 0;
        });
    });

  return {
    AXIOM_TOKEN_SESSIONS: string().min(1),
    AXIOM_TOKEN_TELEMETRY: string().min(1),
    AXIOM_USAGE_QUERY_TOKEN: string().min(1).optional(),
    AXIOM_DATASET_SUFFIX: zEnum(["dev", "prod"]),
    STRIPE_SECRET_KEY: string().min(1),
    OKOU_ARTIFACT_REWARDS: zEnum(["true", "false"]).default("false"),
    OKOU_REWARD_CATALOG_PRODUCT_ID: string()
      .regex(/^prod_[A-Za-z0-9_]+$/)
      .optional(),
    OKOU_PRICE_CREDIT_SINGLE: string().min(1).optional(),
    OKOU_PRICE_PLAN_GRANT_PRO: string().min(1).optional(),
    OKOU_PRICE_PLAN_GRANT_TEAM: string().min(1).optional(),
    OKOU_PRICE_PRO: priceIdsSchema,
    OKOU_PRICE_TEAM: priceIdsSchema,
    OKOU_PRICE_USAGE_PACK_PLAN_PRO: priceIdsSchema,
    OKOU_PRICE_USAGE_PACK_PLAN_PRO_V2: priceIdsSchema,
    OKOU_PRICE_USAGE_PACK_PLAN_TEAM: priceIdsSchema,
    OKOU_PRICE_USAGE_PACK_20: priceIdsSchema,
    OKOU_PRICE_USAGE_PACK_50: priceIdsSchema,
    OKOU_PRICE_USAGE_PACK_100: priceIdsSchema,
    OKOU_PRICE_USAGE_PACK_200: priceIdsSchema,
    OKOU_PRICE_CUSTOM_CREDIT_UNIT: string().min(1).optional(),
    OKOU_PRICE_CONCURRENCY: priceIdsSchema,
    ABLY_API_KEY: string().min(1),
    GOOGLE_OAUTH_CLIENT_ID: string().min(1).optional(),
    GOOGLE_OAUTH_CLIENT_SECRET: string().min(1).optional(),
    GOOGLE_USER_OAUTH_CLIENT_ID: string().min(1).optional(),
    GOOGLE_USER_OAUTH_CLIENT_SECRET: string().min(1).optional(),
    GOOGLE_PICKER_APP_ID: string().min(1).optional(),
    GOOGLE_PICKER_API_KEY: string().min(1).optional(),
    DB_POOL_MAX: coerce.number().int().min(1).default(10),
    DB_POOL_IDLE_TIMEOUT_MS: coerce.number().int().min(0).default(5000),
    DB_POOL_CONNECT_TIMEOUT_MS: coerce.number().int().min(0).optional(),
    TELEGRAM_OFFICIAL_BOT_TOKEN: string().optional(),
    TELEGRAM_OFFICIAL_BOT_USERNAME: string().optional(),
    TELEGRAM_OFFICIAL_WEBHOOK_SECRET: string().optional(),
    WHATSAPP_ALLOWED_COUNTRY_PREFIXES: string()
      .default("")
      .transform((value) => {
        return value.trim()
          ? value.split(",").map((prefix) => {
              return prefix.trim();
            })
          : [];
      })
      .pipe(array(string().regex(/^\+[1-9]\d{0,2}$/u))),
    SLACK_OAUTH_CLIENT_ID: string().optional(),
    DISCORD_OAUTH_CLIENT_SECRET: string().min(1).optional(),
    DISCORD_BOT_TOKEN: string().min(1).optional(),
    DISCORD_APPLICATION_ID: string()
      .regex(/^\d{17,20}$/)
      .optional(),
    DISCORD_PUBLIC_KEY: string()
      .regex(/^[a-fA-F0-9]{64}$/)
      .optional(),
    LINK_APPROVAL_WORKER_URL: url().optional(),
    LINK_APPROVAL_WORKER_SECRET: string().optional(),
    LINK_APPROVAL_CONTROL_SECRET: string().optional(),
    WECHAT_GATEWAY_URL: url().optional(),
    WECHAT_GATEWAY_SECRET: string().optional(),
    WECHAT_GATEWAY_CONTROL_SECRET: string().optional(),
    DISCORD_GATEWAY_SECRET: string().min(32).optional(),
    MICROSOFT_OAUTH_CLIENT_ID: string().min(1).optional(),
    MICROSOFT_OAUTH_CLIENT_SECRET: string().min(1).optional(),
    MICROSOFT_TEAMS_BOT_APP_ID: string().min(1).optional(),
    MICROSOFT_TEAMS_BOT_APP_PASSWORD: string().min(1).optional(),
    MICROSOFT_TEAMS_APP_TENANT_ID: string().min(1).optional(),
    CONCURRENT_RUN_LIMIT_CAP: coerce.number().int().min(0).optional(),
    // Independent DB-coordinated API inference protection. These limits are
    // technical safeguards, not customer quota or Sandbox capacity.
    PI_INFERENCE_ORG_MAX_IN_FLIGHT: coerce.number().int().positive().default(8),
    PI_INFERENCE_PROVIDER_MAX_IN_FLIGHT: coerce
      .number()
      .int()
      .positive()
      .default(128),
  } as const;
}

function createApiEnvSchema() {
  return {
    ...coreEnvSchema(),
    ...serviceEnvSchema(),
    ...billingAndMessagingEnvSchema(),
  };
}

// Constructing every Zod schema costs measurable Worker startup CPU, so build
// it only for validation: deployment tooling, mocks, and local processes.
export const apiEnvSchema = singleton(createApiEnvSchema);

export type ApiEnvSchema = ReturnType<typeof createApiEnvSchema>;

export function decodeApiEnv(
  runtimeEnv: Readonly<Record<string, string | undefined>>,
) {
  const decoded = createEnv<undefined, ApiEnvSchema>({
    server: apiEnvSchema(),
    runtimeEnv: {
      ...runtimeEnv,
      S3_PUBLIC_ENDPOINT:
        runtimeEnv.S3_PUBLIC_ENDPOINT || runtimeEnv.S3_ENDPOINT,
    },
    emptyStringAsUndefined: true,
  });
  if (
    Boolean(decoded.OPENROUTER_PROXY_URL) !==
    Boolean(decoded.OPENROUTER_PROXY_TOKEN)
  ) {
    throw new Error(
      "OPENROUTER_PROXY_URL and OPENROUTER_PROXY_TOKEN must both be set",
    );
  }
  return decoded;
}

export type ApiEnv = ReturnType<typeof decodeApiEnv>;
