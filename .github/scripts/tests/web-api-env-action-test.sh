#!/usr/bin/env bash
set -euo pipefail
set +x

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
ACTION="${REPO_ROOT}/.github/actions/web-api-env/action.yml"
BROWSER_EXTENSION_ID="11111111-1111-4111-8111-111111111111"
EXPECTED_BUILD_COMMIT_SHA="$(git -C "$REPO_ROOT" rev-parse --verify HEAD)"
TEMP_DIRS=()
BG_PIDS=()
REGISTRY_PID=""
GITHUB_APP_VAR_SUFFIXES=(
  SLUG
  ID
  CLIENT_ID
)
GITHUB_APP_SECRET_SUFFIXES=(
  CLIENT_SECRET
  WEBHOOK_SECRET
  PRIVATE_KEY
)

cleanup() {
  if [[ -n "$REGISTRY_PID" ]]; then
    kill "$REGISTRY_PID" 2>/dev/null || true
    wait "$REGISTRY_PID" 2>/dev/null || true
  fi
  if [[ "${#BG_PIDS[@]}" -gt 0 ]]; then
    kill "${BG_PIDS[@]}" 2>/dev/null || true
    wait "${BG_PIDS[@]}" 2>/dev/null || true
  fi
  if [[ "${#TEMP_DIRS[@]}" -gt 0 ]]; then
    rm -rf "${TEMP_DIRS[@]}"
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

fail() {
  echo "FAIL: $1" >&2
  exit 1
}

assert_contains() {
  local output="$1"
  local expected="$2"
  if [[ "$output" != *"$expected"* ]]; then
    fail "expected output to contain: ${expected}"
  fi
}

assert_not_contains() {
  local output="$1"
  local unexpected="$2"
  if [[ "$output" == *"$unexpected"* ]]; then
    fail "did not expect output to contain: ${unexpected}"
  fi
}

assert_env_value() {
  local env_file="$1"
  local key="$2"
  local expected="$3"
  local value
  value="$(awk -F= -v key="$key" '$1 == key { sub(/^[^=]*=/, ""); print; count++ } END { if (count != 1) exit 1 }' "$env_file")" ||
    fail "expected exactly one ${key} in ${env_file}"
  if [[ "$value" != "$expected" ]]; then
    fail "unexpected value for ${key}"
  fi
}

assert_env_absent_value() {
  local env_file="$1"
  local unexpected="$2"
  if grep -Fq "$unexpected" "$env_file"; then
    fail "rendered env contained a forbidden fixture value"
  fi
}

assert_env_key_absent() {
  local env_file="$1"
  local key="$2"
  if awk -F= -v key="$key" '$1 == key { found = 1 } END { exit !found }' "$env_file"; then
    fail "did not expect ${key} in ${env_file}"
  fi
}

assert_preview_job_ref_absent() {
  local env_file="$1"
  assert_env_key_absent "$env_file" OKOU_PREVIEW_JOB_REF
}

assert_debug_canonical() {
  local env_file="$1"
  assert_env_value "$env_file" OKOU_DEBUG "*"
}

assert_debug_absent() {
  local env_file="$1"
  assert_env_key_absent "$env_file" OKOU_DEBUG
}

assert_google_fcm_config() {
  local env_file="$1"
  local fcm_account="$2"
  assert_env_value "$env_file" GCP_LLM_PROJECT_ID "vm0-ai-488909"
  assert_env_value "$env_file" GCP_LLM_WORKLOAD_IDENTITY_PROVIDER "projects/662642595011/locations/global/workloadIdentityPools/vercel-vm0-api/providers/vercel"
  assert_env_value "$env_file" GCP_FCM_SERVICE_ACCOUNT_EMAIL "$fcm_account"
}

assert_api_backend_url_canonical() {
  local env_file="$1"
  local expected="$2"
  assert_env_value "$env_file" OKOU_API_BACKEND_URL "$expected"
}

assert_api_backend_url_absent() {
  local env_file="$1"
  assert_env_key_absent "$env_file" OKOU_API_BACKEND_URL
}

assert_machine_secret_canonical() {
  local env_file="$1"
  local expected="$2"
  assert_env_value "$env_file" OKOU_MACHINE_SECRET_KEY "$expected"
}

assert_machine_secret_absent() {
  local env_file="$1"
  assert_env_key_absent "$env_file" OKOU_MACHINE_SECRET_KEY
}

assert_no_fixture_secret_values() {
  local output="$1"
  local unexpected
  for unexpected in \
    "github-" \
    "doppler-"; do
    if [[ "$output" == *"$unexpected"* ]]; then
      fail "render output exposed a fixture secret value"
    fi
  done
}

assert_github_app_empty_outputs() {
  local env_file="$1"
  local suffix
  for suffix in "${GITHUB_APP_VAR_SUFFIXES[@]}" "${GITHUB_APP_SECRET_SUFFIXES[@]}"; do
    assert_env_value "$env_file" "GITHUB_APP_${suffix}" ""
  done
}

assert_github_app_source_keys_absent() {
  local env_file="$1"
  local suffix
  for suffix in "${GITHUB_APP_VAR_SUFFIXES[@]}" "${GITHUB_APP_SECRET_SUFFIXES[@]}"; do
    assert_env_key_absent "$env_file" "OKOU_GITHUB_APP_${suffix}"
  done
}

extract_action_script() {
  awk '
    /^      run: \|$/ {
      in_run = 1
      next
    }
    in_run && /^        / {
      sub(/^        /, "")
      print
      next
    }
    in_run && /^$/ {
      print
      next
    }
    in_run {
      exit
    }
  ' "$ACTION"
}

oauth_client_config_prefixes() {
  awk '
    /^        oauth_client_config_prefixes=\($/ {
      in_list = 1
      next
    }
    in_list && /^        \)$/ {
      exit
    }
    in_list {
      sub(/^        /, "")
      gsub(/[[:space:]]/, "")
      if ($0 != "") {
        print
      }
    }
  ' "$ACTION"
}

build_doppler_secrets_json() {
  local omit_key="${1:-}"
  oauth_client_config_prefixes |
    jq -Rnc --arg omit_key "$omit_key" '
      reduce (inputs | . + "_OAUTH_CLIENT_ID", . + "_OAUTH_CLIENT_SECRET") as $key
        ({}; if $key == $omit_key then . else .[$key] = "doppler-\($key)" end)
      | . + {
        EXPENSIFY_OAUTH_CLIENT_ID: "doppler-expensify-client-id",
        EXPENSIFY_OAUTH_CLIENT_SECRET: "doppler-expensify-client-secret",
        CODEX_OAUTH_CLIENT_ID: "doppler-CODEX_OAUTH_CLIENT_ID",
        CLAUDE_CODE_OAUTH_CLIENT_ID: "doppler-CLAUDE_CODE_OAUTH_CLIENT_ID",
        ANTIGRAVITY_OAUTH_CLIENT_ID: "doppler-antigravity-client-id",
        ANTIGRAVITY_OAUTH_CLIENT_SECRET: "doppler-antigravity-client-secret",
        LINK_OAUTH_CLIENT_ID: "doppler-link-client-id",
        LINK_OAUTH_CLIENT_SECRET: "doppler-link-client-secret",
        LINK_STRIPE_PUBLISHABLE_KEY: "pk_live_link_fixture",
        STRIPE_WEBHOOK_SECRET: "doppler-stripe-billing-webhook-secret",
        STRIPE_AUTOMATION_WEBHOOK_SECRET: "doppler-stripe-automation-webhook-secret",
        SLACK_SIGNING_SECRET: "doppler-slack-signing-secret",
        TELEGRAM_OFFICIAL_BOT_TOKEN: "doppler-telegram-bot-token",
        TELEGRAM_OFFICIAL_WEBHOOK_SECRET: "doppler-telegram-webhook-secret",
        AGENTPHONE_API_KEY: "doppler-agentphone-api-key",
        AGENTPHONE_WEBHOOK_SECRET: "doppler-agentphone-webhook-secret",
        RESEND_API_KEY: "doppler-resend-api-key",
        RESEND_WEBHOOK_SECRET: "doppler-resend-webhook-secret",
        GOOGLE_ADS_DEVELOPER_TOKEN: "doppler-google-ads-secret",
        STEAM_WEB_API_KEY: "doppler-steam-web-api-key",
        FINICITY_APP_KEY: "doppler-finicity-app-key",
        FINICITY_APP_SECRET: "doppler-finicity-app-secret",
        MICROSOFT_TEAMS_BOT_APP_PASSWORD: "doppler-teams-bot-app-password"
      }
    '
}

CACHED_WORK_DIR="$(mktemp -d)"
TEMP_DIRS+=("$CACHED_WORK_DIR")
CACHED_ACTION_SCRIPT="${CACHED_WORK_DIR}/web-api-env-action.sh"
extract_action_script > "$CACHED_ACTION_SCRIPT"

BASE_DOPPLER_SECRETS_JSON="$(build_doppler_secrets_json)"
BASE_REPO_VARS_JSON="$(jq -cn '{
  GH_OAUTH_CLIENT_ID: "github-gh-client-id",
  SLACK_OAUTH_CLIENT_ID: "github-slack-client-id",
  GOOGLE_ADS_DEVELOPER_TOKEN: "github-google-ads-var",
  FINICITY_PARTNER_ID: "github-finicity-partner-id",
  LINK_STRIPE_PUBLISHABLE_KEY: "pk_live_github_link_fixture",
  POSTHOG_KEY: "github-posthog-key",
  POSTHOG_HOST: "https://posthog.github.test",
  STRIPE_OAUTH_CLIENT_ID: "ca_test_connect_client",
  STRIPE_CONCURRENCY_PORTAL_CONFIGURATION_ID: "bpc_test_concurrency",
  MICROSOFT_TEAMS_BOT_APP_ID: "github-teams-bot-app-id",
  MICROSOFT_TEAMS_APP_TENANT_ID: "github-teams-app-tenant-id",
  OKOU_PRICE_PRO: "price_test_pro",
  GMAIL_PUBSUB_TOPIC_NAME: "projects/github/topics/gmail",
  GMAIL_PUBSUB_PUSH_AUDIENCE: "https://api.github.test/api/webhooks/gmail",
  GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL: "gmail-push@github.test",
  GOOGLE_WORKSPACE_EVENTS_PUBSUB_TOPIC_NAME: "projects/github/topics/google-workspace-events",
  GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_AUDIENCE: "https://api.github.test/api/webhooks/google-workspace-events",
  GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL: "workspace-events-push@github.test",
  R2_MARKETING_HANDOFF_BUCKET_NAME: "marketing-handoff-prod",
  R2_MARKETING_HANDOFF_BUCKET_NAME_DEV: "marketing-handoff-dev",
  OKOU_PUBLIC_ARTIFACTS_BASE_URL: "https://cdn.okou.test",
  OKOU_PUBLIC_HOST_DOMAIN: "okou.app",
  OKOU_HOST_SCHEME: "https",
  APNS_KEY_ID: "TESTKEY001",
  APNS_TEAM_ID: "TESTTEAM01",
  R2_STATIC_BUCKET_NAME: "static-releases",
  R2_PREFILL_BUCKET_NAME: "prefill-prod-fixture",
  MARKETING_PREFILL_READER_REF: "pr-123",
  GCP_LLM_PROJECT_ID: "vm0-ai-488909",
  GCP_LLM_WORKLOAD_IDENTITY_PROVIDER: "projects/662642595011/locations/global/workloadIdentityPools/vercel-vm0-api/providers/vercel",
  GCP_FCM_SERVICE_ACCOUNT_EMAIL: "fcm-dev@vm0-ai-488909.iam.gserviceaccount.com"
}')"
BASE_REPO_SECRETS_JSON="$(jq -cn '{
  R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID: "private-prod-key",
  R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY: "private-prod-secret",
  R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID_DEV: "private-dev-key",
  R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY_DEV: "private-dev-secret",
  GH_OAUTH_CLIENT_SECRET: "github-gh-client-secret",
  SLACK_OAUTH_CLIENT_SECRET: "github-slack-client-secret",
  GOOGLE_ADS_DEVELOPER_TOKEN: "github-google-ads-secret",
  OKOU_DATA_ROUTER_URL: "https://data.okou.ai/mcp",
  OKOU_DATA_TOKEN: "github-data-router-token",
  OKOU_BROWSER_USE_API_KEY: "github-browser-use-api-key",
  STEAM_WEB_API_KEY: "github-steam-web-api-key",
  LINK_OAUTH_CLIENT_ID: "github-link-client-id",
  LINK_OAUTH_CLIENT_SECRET: "github-link-client-secret",
  FINICITY_APP_KEY: "github-finicity-app-key",
  FINICITY_APP_SECRET: "github-finicity-app-secret",
  OKOU_MACHINE_SECRET_KEY: "github-atom-machine-secret",
  OKOU_RELAY_TOKEN_PRIVATE_KEY_PREVIEW: "relay-token-preview-fixture",
  OKOU_RELAY_TOKEN_PRIVATE_KEY_STAGING: "relay-token-staging-fixture",
  OKOU_RELAY_TOKEN_PRIVATE_KEY_PRODUCTION: "relay-token-production-fixture",
  MICROSOFT_TEAMS_BOT_APP_PASSWORD: "github-teams-bot-app-password",
  VERCEL_AUTOMATION_BYPASS_SECRET: "github-vercel-bypass-secret",
  STRIPE_WEBHOOK_SECRET: "github-stripe-billing-webhook-secret",
  STRIPE_AUTOMATION_WEBHOOK_SECRET: "github-stripe-automation-webhook-secret",
  R2_MARKETING_HANDOFF_ACCESS_KEY_ID: "handoff-prod-key",
  R2_MARKETING_HANDOFF_SECRET_ACCESS_KEY: "handoff-prod-secret",
  R2_MARKETING_HANDOFF_ACCESS_KEY_ID_DEV: "handoff-dev-key",
  R2_MARKETING_HANDOFF_SECRET_ACCESS_KEY_DEV: "handoff-dev-secret",
  DISCORD_OAUTH_CLIENT_SECRET: "github-discord-oauth-secret",
  R2_STATIC_ACCESS_KEY_ID: "static-release-key",
  R2_STATIC_SECRET_ACCESS_KEY: "static-release-secret",
  R2_PREFILL_ACCESS_KEY_ID: "prefill-prod-key",
  R2_PREFILL_SECRET_ACCESS_KEY: "prefill-prod-secret",
  R2_PREFILL_PREVIEW_BUCKET_NAME: "prefill-preview-fixture",
  R2_PREFILL_ACCESS_KEY_ID_DEV: "prefill-preview-key",
  R2_PREFILL_SECRET_ACCESS_KEY_DEV: "prefill-preview-secret",
  APNS_PRIVATE_KEY_BASE64: "github-apns-test-key",
  PREVIEW_KMS_KEY_ID: "github-preview-kms-key",
  PREVIEW_KMS_ACCESS_KEY_ID: "github-preview-kms-access-key",
  PREVIEW_KMS_SECRET_ACCESS_KEY: "github-preview-kms-secret",
  SECRETS_KMS_KEY_ID: "github-production-kms-key",
  AWS_ACCESS_KEY_ID: "github-production-kms-access-key",
  AWS_SECRET_ACCESS_KEY: "github-production-kms-secret"
}')"

run_action() {
  local doppler_secrets_json="$1"
  local test_dir="$2"
  local input_app="${3:-api}"
  local input_environment="${4:-preview}"
  local var_overrides="${5:-"{}"}"
  local secret_overrides="${6:-"{}"}"
  local input_job_ref="${7-pr-123}"
  local input_api_backend_url="${8-https://pr-123-api-backend.okou.test}"
  local input_extension_release_created="${9:-true}"
  local input_extension_id="${10-$BROWSER_EXTENSION_ID}"
  local github_output="${test_dir}/github-output"
  local repo_vars_json="$BASE_REPO_VARS_JSON"
  local repo_secrets_json="$BASE_REPO_SECRETS_JSON"

  if [[ "$var_overrides" != "{}" ]]; then
    repo_vars_json="$(jq -c --argjson overrides "$var_overrides" '. + $overrides' <<< "$repo_vars_json")"
  fi
  if [[ "$secret_overrides" != "{}" ]]; then
    repo_secrets_json="$(jq -c --argjson overrides "$secret_overrides" '. + $overrides' <<< "$repo_secrets_json")"
  fi

  env \
    RUNNER_TEMP="$test_dir" \
    GITHUB_OUTPUT="$github_output" \
    GITHUB_SHA="test-sha" \
    INPUT_APP="$input_app" \
    INPUT_ENVIRONMENT="$input_environment" \
    INPUT_DATABASE_URL="postgres://preview-db" \
    INPUT_JOB_REF="$input_job_ref" \
    INPUT_APP_URL="https://pr-123-app.okou.test" \
    INPUT_API_BACKEND_URL="$input_api_backend_url" \
    INPUT_BROWSER_EXTENSION_RELEASE_CREATED="$input_extension_release_created" \
    INPUT_BROWSER_EXTENSION_ID="$input_extension_id" \
    REPO_VARS_JSON="$repo_vars_json" \
    REPO_SECRETS_JSON="$repo_secrets_json" \
    DOPPLER_SECRETS_JSON="$doppler_secrets_json" \
    bash "$CACHED_ACTION_SCRIPT"
}

resolve_internal_jobs() {
  local jobs="${WORKFLOW_SCRIPT_TEST_INTERNAL_JOBS:-}"
  if [[ "$jobs" =~ ^[1-9][0-9]*$ ]]; then
    printf '%s\n' "$jobs"
    return
  fi
  local cpus=1
  if command -v nproc >/dev/null 2>&1; then
    cpus="$(nproc)"
  fi
  if (( cpus > 4 )); then
    cpus=4
  elif (( cpus < 1 )); then
    cpus=1
  fi
  printf '%s\n' "$cpus"
}

MAX_JOBS="$(resolve_internal_jobs)"
BG_LOGS=()

drain_oldest_bg() {
  local pid="${BG_PIDS[0]}"
  local log="${BG_LOGS[0]}"
  BG_PIDS=("${BG_PIDS[@]:1}")
  BG_LOGS=("${BG_LOGS[@]:1}")
  if ! wait "$pid"; then
    cat "$log" >&2
    exit 1
  fi
}

wait_all_bg() {
  while (( ${#BG_PIDS[@]} > 0 )); do
    drain_oldest_bg
  done
}

integration_config_keys='[
  "AGENTPHONE_API_KEY",
  "AGENTPHONE_WEBHOOK_SECRET",
  "LARK_OFFICIAL_APP_ID",
  "LARK_OFFICIAL_APP_SECRET",
  "LARK_OFFICIAL_VERIFICATION_TOKEN",
  "LARK_OFFICIAL_ENCRYPT_KEY",
  "FINICITY_APP_KEY",
  "FINICITY_APP_SECRET",
  "GITHUB_APP_CLIENT_SECRET",
  "GITHUB_APP_PRIVATE_KEY",
  "GITHUB_APP_WEBHOOK_SECRET",
  "GOOGLE_ADS_DEVELOPER_TOKEN",
  "MICROSOFT_TEAMS_BOT_APP_PASSWORD",
  "RESEND_API_KEY",
  "RESEND_WEBHOOK_SECRET",
  "SLACK_SIGNING_SECRET",
  "STEAM_WEB_API_KEY",
  "STRIPE_AUTOMATION_WEBHOOK_SECRET",
  "TELEGRAM_OFFICIAL_BOT_TOKEN",
  "TELEGRAM_OFFICIAL_WEBHOOK_SECRET",
  "AGENTPHONE_AGENT_ID",
  "AGENTPHONE_API_BASE_URL",
  "AGENTPHONE_PHONE_NUMBER",
  "FINICITY_PARTNER_ID",
  "GITHUB_APP_CLIENT_ID",
  "GITHUB_APP_ID",
  "GITHUB_APP_SLUG",
  "GMAIL_PUBSUB_PUSH_AUDIENCE",
  "GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  "GMAIL_PUBSUB_TOPIC_NAME",
  "GOOGLE_FORMS_PUBSUB_PUSH_AUDIENCE",
  "GOOGLE_FORMS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  "GOOGLE_FORMS_PUBSUB_TOPIC_NAME",
  "GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_AUDIENCE",
  "GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  "GOOGLE_WORKSPACE_EVENTS_PUBSUB_TOPIC_NAME",
  "MERCURY_OAUTH_ENVIRONMENT",
  "MICROSOFT_TEAMS_APP_TENANT_ID",
  "MICROSOFT_TEAMS_BOT_APP_ID",
  "RESEND_FROM_DOMAIN",
  "TELEGRAM_OFFICIAL_BOT_USERNAME",
  "VERCEL_INTEGRATION_SLUG"
]'
gateway_config_keys='[
  "DISCORD_APPLICATION_ID",
  "DISCORD_PUBLIC_KEY",
  "DISCORD_BOT_TOKEN",
  "DISCORD_GATEWAY_SECRET",
  "DISCORD_OAUTH_CLIENT_SECRET",
  "LINK_APPROVAL_WORKER_URL",
  "LINK_APPROVAL_WORKER_SECRET",
  "LINK_APPROVAL_CONTROL_SECRET",
  "WECHAT_GATEWAY_URL",
  "WECHAT_GATEWAY_SECRET",
  "WECHAT_GATEWAY_CONTROL_SECRET"
]'

# Both apps use the same integration inputs. The API exposes gateway credentials
# and derived URLs, while the web render omits them.
integration_api_origin="https://pr-123-api.okou.test"
integration_api_url="$integration_api_origin/"
integration_mcp_issuer="https://clerk-dev.example.test"
integration_doppler_json="$(
  jq -cn --argjson keys "$integration_config_keys" --argjson gateway_keys "$gateway_config_keys" '
    reduce ($keys + $gateway_keys)[] as $key ({}; .[$key] = ("doppler-integration-" + $key)) |
    . + {
      AXIOM_USAGE_QUERY_TOKEN: "doppler-axiom-usage-query-token",
      BILLING_FEEDBACK_WEBHOOK_SECRET: "doppler-billing-feedback-secret",
      DISCORD_APPLICATION_ID: "123456789012345678",
      DISCORD_PUBLIC_KEY: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
      GITHUB_APP_SLUG: " doppler-integration-slug ",
      LINK_APPROVAL_WORKER_URL: "https://link-approval.example.test",
      WECHAT_GATEWAY_URL: "https://wechat.example.test"
    }
  '
)"
integration_repo_secrets="$(
  jq -c 'with_entries(
    .key |= (if startswith("GITHUB_APP_") then "OKOU_" + . else . end)
    | .value = "github-conflicting-integration"
  )' <<< "$integration_doppler_json"
)"
integration_repo_vars="$(
  jq -c --arg issuer "$integration_mcp_issuer" '
    {
      WHATSAPP_ALLOWED_COUNTRY_PREFIXES: "+1,+49",
      MCP_OAUTH_ISSUER: $issuer,
      MCP_RESOURCE_URL: "https://wrong-resource.example.test/mcp",
      OKOU_RELAY_CN2_US_URL: "https://us-cn2-preview.relay.okou.site",
      OKOU_RELAY_CN2_AP_URL: "https://ap-cn2-preview.relay.okou.site"
    }
  ' <<< "$integration_repo_secrets"
)"
integration_secrets="$(
  jq -c --argjson vars "$integration_doppler_json" '. + $vars' <<< "$BASE_DOPPLER_SECRETS_JSON"
)"
for integration_app in api web; do
  integration_dir="$(mktemp -d)"
  TEMP_DIRS+=("$integration_dir")
  integration_backend_url=""
  if [[ "$integration_app" == api ]]; then
    integration_backend_url="$integration_api_url"
  fi
  integration_output="$(
    run_action "$integration_secrets" "$integration_dir" "$integration_app" preview \
      "$integration_repo_vars" "$integration_repo_secrets" pr-123 "$integration_backend_url" 2>&1
  )"
  integration_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${integration_dir}/github-output")"
  if [[ ! -f "$integration_env_file" || ! -r "$integration_env_file" || ! -s "$integration_env_file" ]]; then
    fail "expected a readable, nonempty rendered environment for ${integration_app}"
  fi
  assert_no_fixture_secret_values "$integration_output"
  assert_env_absent_value "$integration_env_file" "github-conflicting-integration"
  if [[ "$integration_app" == api ]]; then
    integration_rows="$(jq -er 'to_entries[] | [.key, .value] | @tsv' <<< "$integration_doppler_json")"
    while IFS=$'\t' read -r integration_key integration_value; do
      assert_env_value "$integration_env_file" "$integration_key" "$integration_value"
    done <<< "$integration_rows"
    assert_github_app_source_keys_absent "$integration_env_file"
    assert_env_value "$integration_env_file" WHATSAPP_ALLOWED_COUNTRY_PREFIXES "+1,+49"
    assert_api_backend_url_canonical "$integration_env_file" "$integration_api_url"
    assert_env_value "$integration_env_file" MCP_RESOURCE_URL "$integration_api_origin/mcp"
    assert_env_value "$integration_env_file" MCP_OAUTH_ISSUER "$integration_mcp_issuer"
    assert_env_value "$integration_env_file" OKOU_RELAY_CN2_US_URL "https://us-cn2-preview.relay.okou.site"
    assert_env_value "$integration_env_file" OKOU_RELAY_CN2_AP_URL "https://ap-cn2-preview.relay.okou.site"
    assert_env_value "$integration_env_file" FEISHU_CALLBACK_BASE_URL "$integration_api_url"
    assert_env_value "$integration_env_file" FINICITY_WEBHOOK_BASE_URL "$integration_api_url"
  else
    integration_rows="$(jq -er --argjson keys "$gateway_config_keys" '$keys[] as $key | [$key, .[$key]] | @tsv' \
      <<< "$integration_doppler_json")"
    while IFS=$'\t' read -r integration_key integration_value; do
      assert_env_key_absent "$integration_env_file" "$integration_key"
      assert_env_absent_value "$integration_env_file" "$integration_value"
    done <<< "$integration_rows"
    assert_env_key_absent "$integration_env_file" AXIOM_USAGE_QUERY_TOKEN
    assert_env_absent_value "$integration_env_file" "doppler-axiom-usage-query-token"
    assert_env_key_absent "$integration_env_file" BILLING_FEEDBACK_WEBHOOK_SECRET
    assert_env_absent_value "$integration_env_file" "doppler-billing-feedback-secret"
    assert_env_key_absent "$integration_env_file" WHATSAPP_ALLOWED_COUNTRY_PREFIXES
    assert_api_backend_url_absent "$integration_env_file"
    assert_env_key_absent "$integration_env_file" MCP_RESOURCE_URL
    assert_env_key_absent "$integration_env_file" MCP_OAUTH_ISSUER
    assert_env_key_absent "$integration_env_file" OKOU_RELAY_CN2_US_URL
    assert_env_key_absent "$integration_env_file" OKOU_RELAY_CN2_AP_URL
  fi
done

# The optional Link and Antigravity values stay empty despite conflicting GitHub inputs.
machine_secret_dir="$(mktemp -d)"
TEMP_DIRS+=("$machine_secret_dir")
machine_secret_output="$(run_action \
  "$(jq -c 'del(.LINK_OAUTH_CLIENT_ID, .LINK_OAUTH_CLIENT_SECRET, .LINK_STRIPE_PUBLISHABLE_KEY, .ANTIGRAVITY_OAUTH_CLIENT_ID, .ANTIGRAVITY_OAUTH_CLIENT_SECRET)' <<< "$BASE_DOPPLER_SECRETS_JSON")" \
  "$machine_secret_dir" api preview "" \
  '{"OKOU_MACHINE_SECRET_KEY":" preview-canonical-machine-secret=bytes "}' "" 2>&1)"
machine_secret_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${machine_secret_dir}/github-output")"
assert_no_fixture_secret_values "$machine_secret_output"
assert_not_contains "$machine_secret_output" " preview-canonical-machine-secret=bytes "
assert_machine_secret_canonical "$machine_secret_env_file" " preview-canonical-machine-secret=bytes "
assert_preview_job_ref_absent "$machine_secret_env_file"
assert_env_value "$machine_secret_env_file" LINK_OAUTH_CLIENT_ID ""
assert_env_value "$machine_secret_env_file" LINK_OAUTH_CLIENT_SECRET ""
assert_env_value "$machine_secret_env_file" ANTIGRAVITY_OAUTH_CLIENT_ID ""
assert_env_value "$machine_secret_env_file" ANTIGRAVITY_OAUTH_CLIENT_SECRET ""

api_backend_url_absent_dir="$(mktemp -d)"
TEMP_DIRS+=("$api_backend_url_absent_dir")
status=0
api_backend_url_absent_output="$(
  run_action "$BASE_DOPPLER_SECRETS_JSON" "$api_backend_url_absent_dir" api preview "" "" pr-123 "" 2>&1
)" || status=$?
if [[ "$status" -eq 0 || -e "${api_backend_url_absent_dir}/web-api-api-preview.env" ]]; then
  fail "missing API backend URL must fail before creating an environment file"
fi
assert_contains "$api_backend_url_absent_output" "::error::api-backend-url is required for API deployments"

success_dir="$(mktemp -d)"
TEMP_DIRS+=("$success_dir")
success_output="$(run_action "$BASE_DOPPLER_SECRETS_JSON" "$success_dir" 2>&1)"
success_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${success_dir}/github-output")"
assert_no_fixture_secret_values "$success_output"
assert_env_value "$success_env_file" SECRETS_KMS_KEY_ID "github-preview-kms-key"
assert_env_value "$success_env_file" AWS_ACCESS_KEY_ID "github-preview-kms-access-key"
assert_env_value "$success_env_file" AWS_SECRET_ACCESS_KEY "github-preview-kms-secret"
assert_env_absent_value "$success_env_file" "github-production-kms"
assert_debug_canonical "$success_env_file"
assert_github_app_empty_outputs "$success_env_file"
assert_github_app_source_keys_absent "$success_env_file"

assert_env_value "$success_env_file" R2_STATIC_BUCKET_NAME "static-releases"
assert_env_value "$success_env_file" R2_STATIC_ACCESS_KEY_ID "static-release-key"
assert_env_value "$success_env_file" R2_STATIC_SECRET_ACCESS_KEY "static-release-secret"
assert_not_contains "$success_output" "static-release-secret"
assert_env_value "$success_env_file" R2_MARKETING_HANDOFF_BUCKET_NAME "marketing-handoff-dev"
assert_env_value "$success_env_file" R2_MARKETING_HANDOFF_ACCESS_KEY_ID "handoff-dev-key"
assert_env_value "$success_env_file" R2_MARKETING_HANDOFF_SECRET_ACCESS_KEY "handoff-dev-secret"
assert_not_contains "$success_output" "handoff-dev-secret"
assert_env_value "$success_env_file" R2_PRIVATE_ARTIFACTS_BUCKET_NAME "user-artifact-private-dev"
assert_env_value "$success_env_file" R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID "private-dev-key"
assert_env_value "$success_env_file" R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY "private-dev-secret"
assert_env_value "$success_env_file" EXPENSIFY_OAUTH_CLIENT_ID "doppler-expensify-client-id"
assert_env_value "$success_env_file" EXPENSIFY_OAUTH_CLIENT_SECRET "doppler-expensify-client-secret"
assert_env_value "$success_env_file" CODEX_OAUTH_CLIENT_ID "doppler-CODEX_OAUTH_CLIENT_ID"
assert_env_value "$success_env_file" CLAUDE_CODE_OAUTH_CLIENT_ID "doppler-CLAUDE_CODE_OAUTH_CLIENT_ID"
assert_env_value "$success_env_file" ANTIGRAVITY_OAUTH_CLIENT_ID "doppler-antigravity-client-id"
assert_env_value "$success_env_file" ANTIGRAVITY_OAUTH_CLIENT_SECRET "doppler-antigravity-client-secret"
assert_env_value "$success_env_file" GH_OAUTH_CLIENT_ID "doppler-GH_OAUTH_CLIENT_ID"
assert_env_value "$success_env_file" GH_OAUTH_CLIENT_SECRET "doppler-GH_OAUTH_CLIENT_SECRET"
assert_env_value "$success_env_file" SLACK_OAUTH_CLIENT_ID "doppler-SLACK_OAUTH_CLIENT_ID"
assert_env_value "$success_env_file" SLACK_OAUTH_CLIENT_SECRET "doppler-SLACK_OAUTH_CLIENT_SECRET"
assert_env_value "$success_env_file" MICROSOFT_TEAMS_BOT_APP_ID ""
assert_env_value "$success_env_file" MICROSOFT_TEAMS_BOT_APP_PASSWORD "doppler-teams-bot-app-password"
assert_env_value "$success_env_file" MICROSOFT_TEAMS_APP_TENANT_ID ""
assert_env_value "$success_env_file" GOOGLE_ADS_DEVELOPER_TOKEN "doppler-google-ads-secret"
assert_env_value "$success_env_file" OKOU_BROWSER_USE_API_KEY "github-browser-use-api-key"
assert_env_value "$success_env_file" OKOU_BROWSER_USE_EXTENSION_ID "$BROWSER_EXTENSION_ID"
assert_env_value "$success_env_file" STEAM_WEB_API_KEY "doppler-steam-web-api-key"
assert_env_value "$success_env_file" LINK_OAUTH_CLIENT_ID "doppler-link-client-id"
assert_env_value "$success_env_file" LINK_OAUTH_CLIENT_SECRET "doppler-link-client-secret"
assert_env_absent_value "$success_env_file" "github-link-client-id"
assert_env_absent_value "$success_env_file" "github-link-client-secret"
assert_not_contains "$success_output" "doppler-link-client-secret"
assert_env_value "$success_env_file" LINK_STRIPE_PUBLISHABLE_KEY "pk_live_link_fixture"
assert_env_value "$success_env_file" FINICITY_APP_KEY "doppler-finicity-app-key"
assert_env_value "$success_env_file" FINICITY_APP_SECRET "doppler-finicity-app-secret"
assert_env_value "$success_env_file" FINICITY_PARTNER_ID ""
assert_machine_secret_canonical "$success_env_file" "github-atom-machine-secret"
assert_env_value "$success_env_file" VERCEL_AUTOMATION_BYPASS_SECRET "github-vercel-bypass-secret"
assert_env_value "$success_env_file" OKOU_PREVIEW_JOB_REF "pr-123"
assert_api_backend_url_canonical "$success_env_file" "https://pr-123-api-backend.okou.test"
assert_env_value "$success_env_file" MCP_RESOURCE_URL "https://pr-123-api-backend.okou.test/mcp"
assert_env_value "$success_env_file" MCP_OAUTH_ISSUER ""
assert_google_fcm_config "$success_env_file" "fcm-dev@vm0-ai-488909.iam.gserviceaccount.com"
assert_env_value "$success_env_file" FEISHU_CALLBACK_BASE_URL "https://pr-123-api-backend.okou.test"
assert_env_value "$success_env_file" FINICITY_WEBHOOK_BASE_URL "https://pr-123-api-backend.okou.test"
assert_env_value "$success_env_file" GIT_COMMIT_SHA "$EXPECTED_BUILD_COMMIT_SHA"
assert_env_value "$success_env_file" OKOU_PRICE_PRO "price_test_pro"
assert_env_value "$success_env_file" OKOU_PRICE_PLAN_GRANT_PRO ""
assert_env_value "$success_env_file" OKOU_PRICE_PLAN_GRANT_TEAM ""
assert_env_value "$success_env_file" OKOU_PRICE_CREDIT_SINGLE ""
assert_env_value "$success_env_file" OKOU_PUBLIC_ARTIFACTS_BASE_URL "https://cdn.okou.test"
assert_env_value "$success_env_file" PUBLIC_ARTIFACT_SHARES_BASE_URL "https://files.sites.vm7.io"
assert_env_value "$success_env_file" OKOU_PUBLIC_HOST_DOMAIN "okou.app"
assert_env_value "$success_env_file" OKOU_HOST_SCHEME "https"
assert_env_value "$success_env_file" GMAIL_PUBSUB_TOPIC_NAME ""
assert_env_value "$success_env_file" GMAIL_PUBSUB_PUSH_AUDIENCE ""
assert_env_value "$success_env_file" GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL ""
assert_env_value "$success_env_file" GOOGLE_WORKSPACE_EVENTS_PUBSUB_TOPIC_NAME ""
assert_env_value "$success_env_file" GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_AUDIENCE ""
assert_env_value "$success_env_file" GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL ""
assert_env_value "$success_env_file" STRIPE_OAUTH_CLIENT_ID "doppler-STRIPE_OAUTH_CLIENT_ID"
assert_env_value "$success_env_file" STRIPE_OAUTH_CLIENT_SECRET "doppler-STRIPE_OAUTH_CLIENT_SECRET"
assert_env_value "$success_env_file" STRIPE_CONCURRENCY_PORTAL_CONFIGURATION_ID "bpc_test_concurrency"
assert_env_absent_value "$success_env_file" "github-gh-client-id"
assert_env_absent_value "$success_env_file" "github-gh-client-secret"
assert_env_absent_value "$success_env_file" "github-slack-client-id"
assert_env_absent_value "$success_env_file" "github-slack-client-secret"
assert_env_key_absent "$success_env_file" POSTHOG_KEY
assert_env_key_absent "$success_env_file" POSTHOG_HOST
assert_env_absent_value "$success_env_file" "github-cloudflare-browser-rendering-token"
assert_env_absent_value "$success_env_file" "github-artifact-preview-waf-secret"

preview_web_dir="$(mktemp -d)"
TEMP_DIRS+=("$preview_web_dir")
preview_web_output="$(run_action "$BASE_DOPPLER_SECRETS_JSON" "$preview_web_dir" web preview 2>&1)"
preview_web_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${preview_web_dir}/github-output")"
assert_no_fixture_secret_values "$preview_web_output"
assert_preview_job_ref_absent "$preview_web_env_file"
assert_debug_canonical "$preview_web_env_file"
assert_api_backend_url_canonical "$preview_web_env_file" "https://pr-123-api-backend.okou.test"
assert_env_key_absent "$preview_web_env_file" OKOU_MACHINE_SECRET_KEY
assert_env_key_absent "$preview_web_env_file" GCP_LLM_PROJECT_ID
assert_env_key_absent "$preview_web_env_file" GCP_LLM_WORKLOAD_IDENTITY_PROVIDER
assert_env_key_absent "$preview_web_env_file" GCP_FCM_SERVICE_ACCOUNT_EMAIL
assert_env_key_absent "$preview_web_env_file" POSTHOG_KEY
assert_env_key_absent "$preview_web_env_file" POSTHOG_HOST

production_web_dir="$(mktemp -d)"
TEMP_DIRS+=("$production_web_dir")
production_web_output="$(run_action "$BASE_DOPPLER_SECRETS_JSON" "$production_web_dir" web production \
  '{"MCP_OAUTH_ISSUER":"https://clerk.example.test","MCP_RESOURCE_URL":"https://wrong-resource.example.test/mcp"}' 2>&1)"
production_web_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${production_web_dir}/github-output")"
assert_no_fixture_secret_values "$production_web_output"
assert_env_value "$production_web_env_file" OKOU_HOST_SCHEME "https"
assert_debug_absent "$production_web_env_file"
assert_api_backend_url_canonical "$production_web_env_file" "https://pr-123-api-backend.okou.test"
assert_env_key_absent "$production_web_env_file" MCP_RESOURCE_URL
assert_env_key_absent "$production_web_env_file" MCP_OAUTH_ISSUER
assert_env_key_absent "$production_web_env_file" GCP_LLM_PROJECT_ID
assert_env_key_absent "$production_web_env_file" GCP_LLM_WORKLOAD_IDENTITY_PROVIDER
assert_env_key_absent "$production_web_env_file" GCP_FCM_SERVICE_ACCOUNT_EMAIL
assert_env_value "$production_web_env_file" POSTHOG_KEY "github-posthog-key"
assert_env_value "$production_web_env_file" POSTHOG_HOST "https://posthog.github.test"
assert_env_value "$production_web_env_file" GIT_COMMIT_SHA "$EXPECTED_BUILD_COMMIT_SHA"
assert_env_key_absent "$production_web_env_file" OKOU_MACHINE_SECRET_KEY
assert_env_absent_value "$production_web_env_file" "OKOU_BROWSER_USE_API_KEY="
assert_env_key_absent "$production_web_env_file" OKOU_BROWSER_USE_EXTENSION_ID
assert_env_absent_value "$production_web_env_file" "github-cloudflare-browser-rendering-token"
assert_env_absent_value "$production_web_env_file" "github-artifact-preview-waf-secret"

production_api_dir="$(mktemp -d)"
TEMP_DIRS+=("$production_api_dir")
production_api_doppler_json="$(jq -c '. + {AXIOM_USAGE_QUERY_TOKEN: "doppler-axiom-usage-query-token", BILLING_FEEDBACK_WEBHOOK_SECRET: "doppler-billing-feedback-secret"}' <<< "$BASE_DOPPLER_SECRETS_JSON")"
production_api_vars='{
  "RUNNER_CONNECTOR_SKILL_PULL_READY": "true",
  "GCP_FCM_SERVICE_ACCOUNT_EMAIL": "fcm-prod@vm0-ai-488909.iam.gserviceaccount.com",
  "OKOU_PRICE_USAGE_PACK_PLAN_PRO_V2": "price_fixture_pro_v2",
  "OKOU_PRICE_PLAN_GRANT_PRO": "price_fixture_grant_pro",
  "OKOU_PRICE_PLAN_GRANT_TEAM": "price_fixture_grant_team",
  "OKOU_PRICE_CREDIT_SINGLE": "price_fixture_credit_single",
  "OKOU_REWARD_CATALOG_PRODUCT_ID": "prod_fixture_reward_catalog_v1",
  "OKOU_RELAY_CN2_US_URL": "https://us-cn2.relay.okou.site",
  "OKOU_RELAY_CN2_AP_URL": "https://ap-cn2.relay.okou.site"
}'
production_api_output="$(run_action "$production_api_doppler_json" "$production_api_dir" api production "$production_api_vars" '{"PREVIEW_KMS_KEY_ID":null,"PREVIEW_KMS_ACCESS_KEY_ID":null,"PREVIEW_KMS_SECRET_ACCESS_KEY":null}' 2>&1)"
production_api_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${production_api_dir}/github-output")"
assert_env_value "$production_api_env_file" RUNNER_CONNECTOR_SKILL_PULL_READY "true"
assert_env_value "$production_api_env_file" OKOU_PRICE_USAGE_PACK_PLAN_PRO_V2 "price_fixture_pro_v2"
assert_env_value "$production_api_env_file" OKOU_PRICE_PLAN_GRANT_PRO "price_fixture_grant_pro"
assert_env_value "$production_api_env_file" OKOU_PRICE_PLAN_GRANT_TEAM "price_fixture_grant_team"
assert_env_value "$production_api_env_file" OKOU_PRICE_CREDIT_SINGLE "price_fixture_credit_single"
assert_env_value "$production_api_env_file" OKOU_REWARD_CATALOG_PRODUCT_ID "prod_fixture_reward_catalog_v1"
assert_env_value "$production_api_env_file" OKOU_RELAY_ENV "production"
assert_env_value "$production_api_env_file" OKOU_RELAY_TOKEN_PRIVATE_KEY "relay-token-production-fixture"
assert_env_value "$production_api_env_file" OKOU_RELAY_CN2_US_URL "https://us-cn2.relay.okou.site"
assert_env_value "$production_api_env_file" OKOU_RELAY_CN2_AP_URL "https://ap-cn2.relay.okou.site"
assert_env_key_absent "$production_api_env_file" OKOU_TUNNEL_V3_ENABLED
assert_env_value "$success_env_file" OKOU_RELAY_ENV "preview"
assert_env_value "$success_env_file" OKOU_RELAY_TOKEN_PRIVATE_KEY "relay-token-preview-fixture"
assert_env_value "$success_env_file" OKOU_RELAY_CN2_US_URL ""
assert_env_value "$success_env_file" OKOU_RELAY_CN2_AP_URL ""
for web_file in "$preview_web_env_file" "$production_web_env_file"; do
  assert_env_key_absent "$web_file" OKOU_RELAY_ENV
  assert_env_key_absent "$web_file" OKOU_RELAY_TOKEN_PRIVATE_KEY
  assert_env_key_absent "$web_file" OKOU_RELAY_CN2_US_URL
  assert_env_key_absent "$web_file" OKOU_RELAY_CN2_AP_URL
  for key in OKOU_PRICE_PLAN_GRANT_PRO OKOU_PRICE_PLAN_GRANT_TEAM OKOU_PRICE_CREDIT_SINGLE OKOU_REWARD_CATALOG_PRODUCT_ID; do
    assert_env_key_absent "$web_file" "$key"
  done
  assert_env_key_absent "$web_file" R2_PREFILL_BUCKET_NAME
  assert_env_key_absent "$web_file" R2_PREFILL_ACCESS_KEY_ID
  assert_env_key_absent "$web_file" R2_PREFILL_SECRET_ACCESS_KEY
done
assert_env_value "$success_env_file" R2_PREFILL_BUCKET_NAME "prefill-preview-fixture"
assert_env_value "$success_env_file" R2_PREFILL_ACCESS_KEY_ID "prefill-preview-key"
assert_env_value "$success_env_file" R2_PREFILL_SECRET_ACCESS_KEY "prefill-preview-secret"
assert_env_value "$production_api_env_file" R2_PREFILL_BUCKET_NAME "prefill-prod-fixture"
assert_env_value "$production_api_env_file" R2_PREFILL_ACCESS_KEY_ID "prefill-prod-key"
assert_env_value "$production_api_env_file" R2_PREFILL_SECRET_ACCESS_KEY "prefill-prod-secret"

# Clearing the selection rolls back the reader. A configured key may also be
# present while another PR or the shared staging deployment is being built.
queue_prefill_preview_off() {
  local ref="$1"
  local selection="$2"
  local case_dir
  case_dir="$(mktemp -d)"
  TEMP_DIRS+=("$case_dir")
  (
    local overrides key
    overrides="$(jq -nc --arg selected "$selection" '{MARKETING_PREFILL_READER_REF: $selected}')"
    run_action "$production_api_doppler_json" "$case_dir" api preview "$overrides" '{}' "$ref" > "$case_dir/off.log"
    for key in R2_PREFILL_BUCKET_NAME R2_PREFILL_ACCESS_KEY_ID R2_PREFILL_SECRET_ACCESS_KEY; do
      assert_env_key_absent "$case_dir/web-api-api-preview.env" "$key"
    done
  ) >"${case_dir}/worker.log" 2>&1 &
  BG_PIDS+=("$!")
  BG_LOGS+=("${case_dir}/worker.log")
  if (( ${#BG_PIDS[@]} >= MAX_JOBS )); then
    drain_oldest_bg
  fi
}
queue_prefill_preview_off pr-123 ""
queue_prefill_preview_off pr-124 pr-123
queue_prefill_preview_off staging-123456789abc staging-123456789abc
for prefill_missing in \
  'R2_PREFILL_PREVIEW_BUCKET_NAME|selected preview requires its dedicated bucket' \
  'R2_PREFILL_SECRET_ACCESS_KEY_DEV|configured preview prefill bucket requires its dedicated reader credentials'; do
  prefill_case_dir="$(mktemp -d)"
  TEMP_DIRS+=("$prefill_case_dir")
  (
    missing_key="${prefill_missing%%|*}"
    failure_msg="${prefill_missing#*|}"
    override_json="$(jq -cn --arg key "$missing_key" '{($key): null}')"
    if run_action "$production_api_doppler_json" "$prefill_case_dir" api preview '{}' "$override_json" > "$prefill_case_dir/missing.log" 2>&1; then
      fail "$failure_msg"
    fi
    assert_contains "$(cat "$prefill_case_dir/missing.log")" "${missing_key} is missing"
  ) >"${prefill_case_dir}/worker.log" 2>&1 &
  BG_PIDS+=("$!")
  BG_LOGS+=("${prefill_case_dir}/worker.log")
  if (( ${#BG_PIDS[@]} >= MAX_JOBS )); then
    drain_oldest_bg
  fi
done
assert_no_fixture_secret_values "$production_api_output"
assert_env_value "$production_api_env_file" POSTHOG_KEY "github-posthog-key"
assert_env_value "$production_api_env_file" POSTHOG_HOST "https://posthog.github.test"
assert_env_value "$production_api_env_file" APNS_PRIVATE_KEY_BASE64 "github-apns-test-key"
assert_env_value "$production_api_env_file" APNS_KEY_ID "TESTKEY001"
assert_env_value "$production_api_env_file" APNS_TEAM_ID "TESTTEAM01"
assert_env_key_absent "$success_env_file" APNS_PRIVATE_KEY_BASE64
assert_env_key_absent "$success_env_file" APNS_KEY_ID
assert_env_key_absent "$success_env_file" APNS_TEAM_ID
assert_env_key_absent "$preview_web_env_file" APNS_PRIVATE_KEY_BASE64
assert_env_key_absent "$preview_web_env_file" APNS_KEY_ID
assert_env_key_absent "$preview_web_env_file" APNS_TEAM_ID
assert_env_key_absent "$production_web_env_file" APNS_PRIVATE_KEY_BASE64
assert_env_key_absent "$production_web_env_file" APNS_KEY_ID
assert_env_key_absent "$production_web_env_file" APNS_TEAM_ID
assert_env_key_absent "$production_web_env_file" R2_STATIC_ACCESS_KEY_ID
assert_env_key_absent "$production_web_env_file" R2_STATIC_SECRET_ACCESS_KEY
assert_env_value "$production_api_env_file" R2_STATIC_BUCKET_NAME "static-releases"
assert_env_value "$production_api_env_file" R2_STATIC_ACCESS_KEY_ID "static-release-key"
assert_env_value "$production_api_env_file" R2_STATIC_SECRET_ACCESS_KEY "static-release-secret"
assert_env_value "$production_api_env_file" SECRETS_KMS_KEY_ID "github-production-kms-key"
assert_env_value "$production_api_env_file" AWS_ACCESS_KEY_ID "github-production-kms-access-key"
assert_env_value "$production_api_env_file" AWS_SECRET_ACCESS_KEY "github-production-kms-secret"
assert_env_absent_value "$production_api_env_file" "github-preview-kms"
assert_env_value "$production_api_env_file" OKOU_HOST_SCHEME "https"
assert_debug_absent "$production_api_env_file"
assert_google_fcm_config "$production_api_env_file" "fcm-prod@vm0-ai-488909.iam.gserviceaccount.com"
assert_env_value "$production_api_env_file" R2_MARKETING_HANDOFF_BUCKET_NAME "marketing-handoff-prod"
assert_env_value "$production_api_env_file" R2_MARKETING_HANDOFF_ACCESS_KEY_ID "handoff-prod-key"
assert_env_value "$production_api_env_file" R2_MARKETING_HANDOFF_SECRET_ACCESS_KEY "handoff-prod-secret"
assert_env_value "$production_api_env_file" R2_PRIVATE_ARTIFACTS_BUCKET_NAME "user-artifact-private-prod"
assert_env_value "$production_api_env_file" R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID "private-prod-key"
assert_env_value "$production_api_env_file" R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY "private-prod-secret"
assert_api_backend_url_canonical "$production_api_env_file" "https://pr-123-api-backend.okou.test"
assert_env_value "$production_api_env_file" FEISHU_CALLBACK_BASE_URL "https://pr-123-api-backend.okou.test"
assert_env_value "$production_api_env_file" FINICITY_WEBHOOK_BASE_URL "https://pr-123-api-backend.okou.test"
assert_machine_secret_canonical "$production_api_env_file" "github-atom-machine-secret"
assert_env_value "$production_api_env_file" MICROSOFT_TEAMS_BOT_APP_ID ""
assert_env_value "$production_api_env_file" MICROSOFT_TEAMS_BOT_APP_PASSWORD "doppler-teams-bot-app-password"
assert_env_value "$production_api_env_file" MICROSOFT_TEAMS_APP_TENANT_ID ""
assert_env_value "$production_api_env_file" OKOU_BROWSER_USE_API_KEY "github-browser-use-api-key"
assert_env_value "$production_api_env_file" OKOU_BROWSER_USE_EXTENSION_ID "$BROWSER_EXTENSION_ID"
assert_env_value "$production_api_env_file" STRIPE_WEBHOOK_SECRET "github-stripe-billing-webhook-secret"
assert_env_value "$production_api_env_file" STRIPE_AUTOMATION_WEBHOOK_SECRET "doppler-stripe-automation-webhook-secret"
assert_env_value "$production_api_env_file" AXIOM_USAGE_QUERY_TOKEN "doppler-axiom-usage-query-token"
assert_env_value "$production_api_env_file" BILLING_FEEDBACK_WEBHOOK_SECRET "doppler-billing-feedback-secret"
assert_env_absent_value "$production_api_env_file" "doppler-stripe-billing-webhook-secret"
assert_preview_job_ref_absent "$production_api_env_file"

for kms_secret in PREVIEW_KMS_KEY_ID PREVIEW_KMS_ACCESS_KEY_ID PREVIEW_KMS_SECRET_ACCESS_KEY; do
  missing_kms_dir="$(mktemp -d)"
  TEMP_DIRS+=("$missing_kms_dir")
  (
    missing_kms_secret="$(jq -cn --arg key "$kms_secret" '{($key): null}')"
    status=0
    missing_kms_output="$(run_action "$BASE_DOPPLER_SECRETS_JSON" "$missing_kms_dir" api preview "" "$missing_kms_secret" 2>&1)" || status=$?
    if [[ "$status" -eq 0 ]]; then
      fail "preview must reject incomplete KMS credentials instead of using production credentials"
    fi
    assert_contains "$missing_kms_output" "${kms_secret} is missing from GitHub secrets"
    assert_no_fixture_secret_values "$missing_kms_output"
  ) >"${missing_kms_dir}/worker.log" 2>&1 &
  BG_PIDS+=("$!")
  BG_LOGS+=("${missing_kms_dir}/worker.log")
  if (( ${#BG_PIDS[@]} >= MAX_JOBS )); then
    drain_oldest_bg
  fi
done

# Staging verifies Clerk's own deliveries, so it must not deploy without the
# signing key. PR previews overwrite the rendered key with a run-scoped one.
assert_env_value "$success_env_file" CLERK_WEBHOOK_SIGNING_SECRET ""
clerk_staging_missing_dir="$(mktemp -d)"
TEMP_DIRS+=("$clerk_staging_missing_dir")
status=0
clerk_staging_missing_output="$(run_action "$BASE_DOPPLER_SECRETS_JSON" "$clerk_staging_missing_dir" api preview "" '{"CLERK_WEBHOOK_SIGNING_SECRET": null}' staging 2>&1)" || status=$?
if [[ "$status" -eq 0 ]]; then
  fail "staging must reject a missing Clerk webhook signing secret"
fi
assert_contains "$clerk_staging_missing_output" "CLERK_WEBHOOK_SIGNING_SECRET is missing from GitHub secrets"
assert_no_fixture_secret_values "$clerk_staging_missing_output"
clerk_staging_dir="$(mktemp -d)"
TEMP_DIRS+=("$clerk_staging_dir")
clerk_staging_output="$(run_action "$BASE_DOPPLER_SECRETS_JSON" "$clerk_staging_dir" api preview "" '{"CLERK_WEBHOOK_SIGNING_SECRET": "github-clerk-webhook-signing-secret"}' staging 2>&1)" ||
  fail "staging must render a configured Clerk webhook signing secret"
assert_no_fixture_secret_values "$clerk_staging_output"
assert_env_value "${clerk_staging_dir}/web-api-api-preview.env" CLERK_WEBHOOK_SIGNING_SECRET "github-clerk-webhook-signing-secret"
assert_env_value "${clerk_staging_dir}/web-api-api-preview.env" OKOU_RELAY_ENV "staging"
assert_env_value "${clerk_staging_dir}/web-api-api-preview.env" OKOU_RELAY_TOKEN_PRIVATE_KEY "relay-token-staging-fixture"

# Both default API renders have no Doppler Discord config.
for discord_env_file in "$success_env_file" "$production_api_env_file"; do
  for discord_key in DISCORD_APPLICATION_ID DISCORD_PUBLIC_KEY DISCORD_BOT_TOKEN DISCORD_GATEWAY_SECRET DISCORD_OAUTH_CLIENT_SECRET; do
    assert_env_value "$discord_env_file" "$discord_key" ""
  done
  assert_env_absent_value "$discord_env_file" "github-discord-oauth-secret"
done

for missing_oauth_case in \
  'GH_OAUTH_CLIENT_SECRET|missing Doppler OAuth client secret must stop environment publication' \
  'STRIPE_OAUTH_CLIENT_ID|missing Doppler OAuth client id must stop environment publication'; do
  missing_oauth_dir="$(mktemp -d)"
  TEMP_DIRS+=("$missing_oauth_dir")
  (
    oauth_key="${missing_oauth_case%%|*}"
    failure_msg="${missing_oauth_case#*|}"
    status=0
    missing_oauth_output="$(run_action "$(jq -c --arg key "$oauth_key" 'del(.[$key])' <<< "$BASE_DOPPLER_SECRETS_JSON")" "$missing_oauth_dir" 2>&1)" || status=$?
    if [[ "$status" -eq 0 || -s "${missing_oauth_dir}/github-output" ]]; then
      fail "$failure_msg"
    fi
    assert_contains "$missing_oauth_output" "::error::${oauth_key} is missing from Doppler OAuth config"
    assert_no_fixture_secret_values "$missing_oauth_output"
  ) >"${missing_oauth_dir}/worker.log" 2>&1 &
  BG_PIDS+=("$!")
  BG_LOGS+=("${missing_oauth_dir}/worker.log")
  if (( ${#BG_PIDS[@]} >= MAX_JOBS )); then
    drain_oldest_bg
  fi
done

assert_env_value "$production_api_env_file" OKOU_DATA_ROUTER_URL "https://data.okou.ai/mcp"
assert_env_value "$production_api_env_file" OKOU_DATA_TOKEN "github-data-router-token"

assert_env_value "$success_env_file" WHATSAPP_ALLOWED_COUNTRY_PREFIXES ""
assert_env_value "$production_api_env_file" WHATSAPP_ALLOWED_COUNTRY_PREFIXES ""
assert_env_key_absent "$production_web_env_file" WHATSAPP_ALLOWED_COUNTRY_PREFIXES
# Exercise the no-release branch through the actual environment producer too.
coproc EXTENSION_REGISTRY {
  exec node --input-type=module <<'JS'
import { createServer } from "node:http";
let lookups = 0;
const server = createServer((request, response) => {
  if (request.headers["x-browser-use-api-key"] !== "github-browser-use-api-key") {
    response.writeHead(403).end();
    return;
  }
  const items = lookups++ === 0 ? [{
      id: "22222222-2222-4222-8222-222222222222",
      name: "Okou Browser",
      version: "0.10.0",
      createdAt: "2026-10-30T00:00:00Z",
  }] : [];
  response.setHeader("Content-Type", "application/json");
  response.end(JSON.stringify({
    items,
    totalItems: items.length,
    pageNumber: 1,
    pageSize: 100,
  }));
});
server.listen(0, "127.0.0.1", () => {
  console.log(`http://127.0.0.1:${server.address().port}`);
});
JS
}
REGISTRY_PID="$EXTENSION_REGISTRY_PID"
IFS= read -r registry_origin <&"${EXTENSION_REGISTRY[0]}"
lookup_dir="$(mktemp -d)"
TEMP_DIRS+=("$lookup_dir")
BROWSER_USE_API_URL="$registry_origin" run_action \
  "$BASE_DOPPLER_SECRETS_JSON" "$lookup_dir" api preview \
  "{}" "{}" pr-123 https://pr-123-api-backend.okou.test false "" \
  > "${lookup_dir}/output"
lookup_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${lookup_dir}/github-output")"
assert_env_value "$lookup_env_file" OKOU_BROWSER_USE_EXTENSION_ID "22222222-2222-4222-8222-222222222222"
missing_lookup_dir="$(mktemp -d)"
TEMP_DIRS+=("$missing_lookup_dir")
status=0
missing_lookup_output="$(BROWSER_USE_API_URL="$registry_origin" run_action \
  "$BASE_DOPPLER_SECRETS_JSON" "$missing_lookup_dir" api production \
  "{}" "{}" "" https://api.okou.test false "" 2>&1)" || status=$?
if [[ "$status" -eq 0 || -s "${missing_lookup_dir}/github-output" ]]; then
  fail "expected an unavailable extension to stop environment publication"
fi
assert_contains "$missing_lookup_output" "No uploaded Okou Browser extension was found"
kill "$REGISTRY_PID"
wait "$REGISTRY_PID" 2>/dev/null || true
REGISTRY_PID=""

# Picker configuration is optional and only reaches the selected API environment.
for picker_env_file in "$success_env_file" "$production_api_env_file"; do
  assert_env_key_absent "$picker_env_file" GOOGLE_PICKER_APP_ID
  assert_env_key_absent "$picker_env_file" GOOGLE_PICKER_API_KEY
done
for picker_mode in api:preview api:production web:preview web:production; do
  picker_dir="$(mktemp -d)"
  TEMP_DIRS+=("$picker_dir")
  (
    picker_app="${picker_mode%%:*}"
    picker_environment="${picker_mode##*:}"
    picker_json="$(jq -c --arg environment "$picker_environment" '. + {
      GOOGLE_PICKER_APP_ID: "123456789012",
      GOOGLE_PICKER_API_KEY: ("doppler-picker-" + $environment)
    }' <<< "$BASE_DOPPLER_SECRETS_JSON")"
    picker_output="$(run_action "$picker_json" "$picker_dir" "$picker_app" "$picker_environment" 2>&1)"
    picker_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${picker_dir}/github-output")"
    assert_no_fixture_secret_values "$picker_output"
    if [[ "$picker_app" == "api" ]]; then
      assert_env_value "$picker_env_file" GOOGLE_PICKER_APP_ID "123456789012"
      assert_env_value "$picker_env_file" GOOGLE_PICKER_API_KEY "doppler-picker-${picker_environment}"
    else
      assert_env_key_absent "$picker_env_file" GOOGLE_PICKER_APP_ID
      assert_env_key_absent "$picker_env_file" GOOGLE_PICKER_API_KEY
    fi
  ) >"${picker_dir}/worker.log" 2>&1 &
  BG_PIDS+=("$!")
  BG_LOGS+=("${picker_dir}/worker.log")
  if (( ${#BG_PIDS[@]} >= MAX_JOBS )); then
    drain_oldest_bg
  fi
done

# Custom-domain configuration is scoped to the API and its Doppler environment.
hosted_domain_keys=(
  HOSTED_SITE_DOMAIN_CONNECT_CLOUDFLARE_HOSTNAMES
  HOSTED_SITE_DOMAIN_CONNECT_PRIVATE_KEY_BASE64
  HOSTED_SITE_DOMAIN_CONNECT_KEY_HOST
  HOSTED_SITE_CUSTOM_DOMAIN_API_TOKEN
  HOSTED_SITE_CUSTOM_DOMAIN_ZONE_ID
  HOSTED_SITE_CUSTOM_DOMAIN_TARGET
  HOSTED_SITE_CUSTOM_DOMAIN_WORKER
  HOSTED_SITE_CUSTOM_DOMAIN_APEX_ADDRESSES
)
for hosted_domain_key in "${hosted_domain_keys[@]}"; do
  assert_env_key_absent "$success_env_file" "$hosted_domain_key"
  assert_env_key_absent "$production_api_env_file" "$hosted_domain_key"
done
for hosted_domain_mode in api:preview api:production web:production; do
  hosted_domain_app="${hosted_domain_mode%%:*}"
  hosted_domain_environment="${hosted_domain_mode##*:}"
  hosted_domain_dir="$(mktemp -d)"
  TEMP_DIRS+=("$hosted_domain_dir")
  hosted_domain_json="$(jq -c --arg environment "$hosted_domain_environment" '. + {
    HOSTED_SITE_DOMAIN_CONNECT_CLOUDFLARE_HOSTNAMES: ("preview-" + $environment + ".example.test"),
    HOSTED_SITE_DOMAIN_CONNECT_PRIVATE_KEY_BASE64: "ZmFrZS1kb21haW4tY29ubmVjdC1rZXk=",
    HOSTED_SITE_DOMAIN_CONNECT_KEY_HOST: "_key1",
    HOSTED_SITE_CUSTOM_DOMAIN_API_TOKEN: ("fixture-domain-token-" + $environment),
    HOSTED_SITE_CUSTOM_DOMAIN_ZONE_ID: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    HOSTED_SITE_CUSTOM_DOMAIN_TARGET: ("connect-" + $environment + ".example.test"),
    HOSTED_SITE_CUSTOM_DOMAIN_WORKER: "zero-host-worker",
    HOSTED_SITE_CUSTOM_DOMAIN_APEX_ADDRESSES: "203.0.113.3"
  }' <<< "$BASE_DOPPLER_SECRETS_JSON")"
  (
    hosted_domain_output="$(run_action "$hosted_domain_json" "$hosted_domain_dir" "$hosted_domain_app" "$hosted_domain_environment" 2>&1)"
    hosted_domain_env_file="$(awk -F= '$1 == "file" { sub(/^[^=]*=/, ""); print }' "${hosted_domain_dir}/github-output")"
    assert_not_contains "$hosted_domain_output" "fixture-domain-token-"
    assert_not_contains "$hosted_domain_output" "ZmFrZS1kb21haW4tY29ubmVjdC1rZXk="
    for hosted_domain_key in "${hosted_domain_keys[@]}"; do
      if [[ "$hosted_domain_app" == "api" ]]; then
        hosted_domain_expected="$(jq -r --arg key "$hosted_domain_key" '.[$key]' <<< "$hosted_domain_json")"
        assert_env_value "$hosted_domain_env_file" "$hosted_domain_key" "$hosted_domain_expected"
      else
        assert_env_key_absent "$hosted_domain_env_file" "$hosted_domain_key"
      fi
    done
  ) >"${hosted_domain_dir}/worker.log" 2>&1 &
  BG_PIDS+=("$!")
  BG_LOGS+=("${hosted_domain_dir}/worker.log")
  if (( ${#BG_PIDS[@]} >= MAX_JOBS )); then
    drain_oldest_bg
  fi
done

wait_all_bg

echo "web-api-env-action-test: ok"
