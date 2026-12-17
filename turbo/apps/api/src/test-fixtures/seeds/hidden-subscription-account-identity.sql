-- Fixed API test baseline for subscription accounts marked with
-- hide_account_identity = true. Seeded under a dedicated owner/org so route
-- tests can verify API serialization and usage-cache responses without direct
-- test database access.
INSERT INTO model_providers (
  id,
  type,
  user_id,
  org_id,
  created_at,
  updated_at
)
VALUES
  (
    '00000000-0000-4000-8000-000000009101',
    'codex-oauth-token',
    'user_hidden_subscription_identity_seed',
    'org_hidden_subscription_identity_seed',
    '2026-10-09T13:00:00.000Z',
    '2026-10-09T13:00:00.000Z'
  ),
  (
    '00000000-0000-4000-8000-000000009102',
    'claude-code-oauth-token',
    'user_hidden_subscription_identity_seed',
    'org_hidden_subscription_identity_seed',
    '2026-10-09T13:00:00.000Z',
    '2026-10-09T13:00:00.000Z'
  ),
  (
    '00000000-0000-4000-8000-000000009103',
    'antigravity',
    'user_hidden_subscription_identity_seed',
    'org_hidden_subscription_identity_seed',
    '2026-10-09T13:00:00.000Z',
    '2026-10-09T13:00:00.000Z'
  )
ON CONFLICT (id) DO NOTHING;

INSERT INTO model_provider_accounts (
  id,
  model_provider_id,
  org_id,
  user_id,
  type,
  auth_method,
  is_active,
  external_account_id,
  account_email,
  workspace_name,
  hide_account_identity,
  plan_type,
  token_expires_at,
  subscription_usage_cache,
  subscription_usage_cached_at,
  created_at,
  updated_at
)
VALUES
  (
    '00000000-0000-4000-8000-000000009111',
    '00000000-0000-4000-8000-000000009101',
    'org_hidden_subscription_identity_seed',
    'user_hidden_subscription_identity_seed',
    'codex-oauth-token',
    'oauth',
    false,
    'ext-hidden-codex',
    'hidden-codex@example.test',
    'Hidden Codex Team',
    true,
    'pro',
    '2099-01-01T00:00:00.000Z',
    '{"metadataObservedAtMs":1791554340000,"accountEmail":"cached-codex@example.test","workspaceName":"Cached Codex Team","planType":"pro","subscriptionUsage":{"fiveHour":{"usedPercent":25,"remainingPercent":75,"resetAt":"2026-10-09T18:00:00.000Z","windowSeconds":18000},"weekly":{"usedPercent":40,"remainingPercent":60,"resetAt":"2026-10-16T14:00:00.000Z","windowSeconds":604800}}}'::jsonb,
    '2026-10-09T13:59:00.000Z',
    '2026-10-09T13:00:00.000Z',
    '2026-10-09T13:59:00.000Z'
  ),
  (
    '00000000-0000-4000-8000-000000009112',
    '00000000-0000-4000-8000-000000009101',
    'org_hidden_subscription_identity_seed',
    'user_hidden_subscription_identity_seed',
    'codex-oauth-token',
    'oauth',
    true,
    'ext-visible-codex',
    'visible-codex@example.test',
    'Visible Codex Team',
    false,
    'team',
    '2099-01-01T00:00:00.000Z',
    '{"metadataObservedAtMs":1791554340000,"accountEmail":"visible-codex@example.test","workspaceName":"Visible Codex Team","planType":"team","subscriptionUsage":{"fiveHour":{"usedPercent":10,"remainingPercent":90,"resetAt":"2026-10-09T18:00:00.000Z","windowSeconds":18000},"weekly":{"usedPercent":20,"remainingPercent":80,"resetAt":"2026-10-16T14:00:00.000Z","windowSeconds":604800}}}'::jsonb,
    '2026-10-09T13:59:00.000Z',
    '2026-10-09T13:01:00.000Z',
    '2026-10-09T13:59:00.000Z'
  ),
  (
    '00000000-0000-4000-8000-000000009113',
    '00000000-0000-4000-8000-000000009102',
    'org_hidden_subscription_identity_seed',
    'user_hidden_subscription_identity_seed',
    'claude-code-oauth-token',
    'oauth',
    true,
    'ext-hidden-claude',
    'hidden-claude@example.test',
    'Hidden Claude Org',
    true,
    'max',
    '2099-01-01T00:00:00.000Z',
    '{"metadataObservedAtMs":1791554340000,"accountEmail":"cached-claude@example.test","workspaceName":"Cached Claude Org","planType":"max","subscriptionUsage":{"fiveHour":{"usedPercent":15,"remainingPercent":85,"resetAt":"2026-10-09T18:00:00.000Z","windowSeconds":18000},"weekly":{"usedPercent":30,"remainingPercent":70,"resetAt":"2026-10-16T14:00:00.000Z","windowSeconds":604800}}}'::jsonb,
    '2026-10-09T13:59:00.000Z',
    '2026-10-09T13:02:00.000Z',
    '2026-10-09T13:59:00.000Z'
  ),
  (
    '00000000-0000-4000-8000-000000009114',
    '00000000-0000-4000-8000-000000009103',
    'org_hidden_subscription_identity_seed',
    'user_hidden_subscription_identity_seed',
    'antigravity',
    'oauth',
    true,
    'ext-hidden-antigravity',
    'hidden-google@example.test',
    'Hidden Google Workspace',
    true,
    'pro',
    '2099-01-01T00:00:00.000Z',
    '{"metadataObservedAtMs":1791554340000,"accountEmail":"cached-google@example.test","workspaceName":"Cached Google Workspace","planType":"pro","subscriptionUsage":{"fiveHour":{"usedPercent":5,"remainingPercent":95,"resetAt":"2026-10-09T18:00:00.000Z","windowSeconds":18000}}}'::jsonb,
    '2026-10-09T13:59:00.000Z',
    '2026-10-09T13:03:00.000Z',
    '2026-10-09T13:59:00.000Z'
  )
ON CONFLICT (id) DO NOTHING;
