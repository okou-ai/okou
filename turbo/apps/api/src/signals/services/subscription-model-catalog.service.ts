import { accept } from "@okouai/connectors/accept";
import type { ModelProviderSubscriptionModelAccess } from "@okouai/db/jsonb-contracts/model-provider-account";
import { array, boolean, object, record, string } from "zod";

const codexModelsSchema = object({
  models: array(
    object({
      slug: string(),
      visibility: string(),
      service_tiers: array(object({ id: string() })).optional(),
      additional_speed_tiers: array(string()).optional(),
    }),
  ),
});

const claudeBootstrapSchema = object({
  model_access: array(
    object({ api_name: string(), entitled: boolean() }),
  ).nullish(),
});

const antigravityModelsSchema = object({
  models: record(
    string(),
    object({
      selectable: boolean().optional(),
      disabled: boolean().optional(),
    }),
  ),
  agentModelSorts: array(
    object({
      groups: array(
        object({ modelIds: array(string()).optional() }),
      ).optional(),
    }),
  ).optional(),
  tieredModelIds: record(string(), array(string())).optional(),
});

function catalogSignal(signal: AbortSignal): AbortSignal {
  return AbortSignal.any([signal, AbortSignal.timeout(5000)]);
}

export async function fetchCodexSubscriptionModelAccess(
  args: { readonly accessToken: string; readonly accountId: string },
  signal: AbortSignal,
): Promise<ModelProviderSubscriptionModelAccess> {
  // Use the catalog protocol understood by the Runner's pinned Codex client.
  const response = await accept(
    fetch(
      "https://chatgpt.com/backend-api/codex/models?client_version=0.175.0",
      {
        headers: {
          authorization: `Bearer ${args.accessToken}`,
          "chatgpt-account-id": args.accountId,
          originator: "codex_cli_rs",
          "user-agent": "codex_cli_rs/0.175.0",
        },
        signal: catalogSignal(signal),
      },
    ),
    [200],
  );
  const { models } = codexModelsSchema.parse(await response.json());
  const selectable = models.filter((model) => {
    return model.visibility === "list";
  });
  return {
    allowedModels: selectable.map((model) => {
      return model.slug;
    }),
    serviceTiers: Object.fromEntries(
      selectable.map((model) => {
        return [
          model.slug,
          [
            ...new Set([
              ...(model.service_tiers?.map((tier) => {
                return tier.id;
              }) ?? []),
              ...(model.additional_speed_tiers?.map((tier) => {
                return tier === "fast" ? "priority" : tier;
              }) ?? []),
            ]),
          ],
        ];
      }),
    ),
  };
}

export async function fetchClaudeSubscriptionModelAccess(
  args: { readonly accessToken: string },
  signal: AbortSignal,
): Promise<ModelProviderSubscriptionModelAccess | undefined> {
  // This is the same account-entitlement source used by Claude Code's picker.
  const response = await accept(
    fetch(
      "https://api.anthropic.com/api/claude_cli/bootstrap?entrypoint=cli&model=claude-sonnet-5-5",
      {
        headers: {
          authorization: `Bearer ${args.accessToken}`,
          "anthropic-beta": "oauth-2025-04-20",
          "user-agent": "claude-code/2.1.337",
        },
        signal: catalogSignal(signal),
      },
    ),
    [200],
  );
  const { model_access: access } = claudeBootstrapSchema.parse(
    await response.json(),
  );
  return access === null || access === undefined
    ? undefined
    : {
        deniedModels: access.flatMap((model) => {
          return model.entitled ? [] : [model.api_name];
        }),
      };
}

export async function fetchAntigravitySubscriptionModelAccess(
  args: { readonly accessToken: string; readonly project?: string },
  signal: AbortSignal,
): Promise<ModelProviderSubscriptionModelAccess> {
  const response = await accept(
    fetch(
      "https://daily-cloudcode-pa.googleapis.com/v1internal:fetchAvailableModels",
      {
        method: "POST",
        headers: {
          authorization: `Bearer ${args.accessToken}`,
          "content-type": "application/json",
          "user-agent":
            "antigravity/hub/2.24.0 (aidev_client; os_type=darwin; arch=arm64)",
        },
        body: JSON.stringify(args.project ? { project: args.project } : {}),
        signal: catalogSignal(signal),
      },
    ),
    [200],
  );
  const { models, agentModelSorts, tieredModelIds } =
    antigravityModelsSchema.parse(await response.json());
  if (agentModelSorts === undefined && tieredModelIds === undefined) {
    // The complete catalog does not establish this account's model access.
    throw new Error(
      "Google AI model catalog did not include account permissions",
    );
  }
  const visibleIds =
    agentModelSorts?.flatMap((sort) => {
      return (
        sort.groups?.flatMap((group) => {
          return group.modelIds ?? [];
        }) ?? []
      );
    }) ?? [];
  const selectable = new Set([
    ...visibleIds,
    ...Object.values(tieredModelIds ?? {}).flat(),
  ]);
  return {
    allowedModels: Object.entries(models).flatMap(([model, info]) => {
      // Remaining quota is deliberately not an entitlement signal.
      return info.selectable === false ||
        info.disabled === true ||
        !selectable.has(model)
        ? []
        : [model];
    }),
  };
}
