import { MODEL_PROVIDER_TYPES } from "../../lib/model-provider-config";
import { AUTO_RUN_PROVIDER } from "@okouai/core/auto-run-model";
import type { ModelSourceSnapshot } from "./execution-model-source.service";

type ModelRuntimeSelection =
  | {
      readonly kind: "built-in";
      readonly selectedModel: string;
      readonly providerType: string;
      readonly upstreamModel: string;
      readonly modelKeyId: string;
    }
  | {
      readonly kind: "subscription";
      readonly selectedModel: string;
      readonly upstreamModel: string;
    };
interface ModelRuntimeInput {
  readonly selection: ModelRuntimeSelection;
  readonly source: ModelSourceSnapshot;
}

/** Every model provider is firewall-injected: env carries secret references. */
function secretReference(secretName: string): string {
  return `\${{ secrets.${secretName} }}`;
}

function compileManagedEnvironment(
  source: ModelSourceSnapshot,
  selection: Extract<ModelRuntimeSelection, { kind: "built-in" }>,
): Record<string, string> {
  if (
    source.identity.kind !== "built-in" ||
    source.identity.modelKeyId !== selection.modelKeyId
  ) {
    throw new Error("Managed model source and route identity mismatch");
  }
  // The managed source loader admits only the Auto key vendor.
  if (selection.providerType !== AUTO_RUN_PROVIDER) {
    throw new Error(
      "Managed model vendor does not match its selected provider",
    );
  }
  const secretName = MODEL_PROVIDER_TYPES[AUTO_RUN_PROVIDER].secretName;
  if (
    !source.credentials.some((credential) => {
      return (
        credential.kind === "managed-key" &&
        credential.modelKeyId === selection.modelKeyId &&
        credential.name === secretName
      );
    })
  ) {
    throw new Error(
      "Managed model credential reference does not match its selected route",
    );
  }
  return {
    OPENAI_API_KEY: secretReference(secretName),
    OPENAI_BASE_URL:
      MODEL_PROVIDER_TYPES[AUTO_RUN_PROVIDER].envBindings.OPENAI_BASE_URL,
    OPENAI_MODEL: selection.upstreamModel,
  };
}

/** Pure selected-route conversion. It neither reads nor decrypts a source. */
export function compileModelEnvironment({
  source,
  selection,
}: ModelRuntimeInput): Record<string, string> {
  const { selectedModel, upstreamModel } = selection;
  if (!selectedModel || !upstreamModel) {
    throw new Error(
      "Model runtime requires its selected logical and upstream facts",
    );
  }
  if (selection.kind === "built-in") {
    return compileManagedEnvironment(source, selection);
  }
  if (source.identity.kind !== "member") {
    throw new Error(
      "Subscription runtime requires a personal subscription account",
    );
  }
  const type = source.configuration.providerType;
  switch (type) {
    case "codex-oauth-token": {
      const accountId = source.identity.externalAccountId;
      if (!accountId) {
        throw new Error("Codex account routing identity is missing");
      }
      return {
        CHATGPT_ACCESS_TOKEN: secretReference("CHATGPT_ACCESS_TOKEN"),
        CHATGPT_ACCOUNT_ID: secretReference("CHATGPT_ACCOUNT_ID"),
        OPENAI_MODEL: upstreamModel,
        CODEX_OAUTH_ACCOUNT_ID: accountId,
      };
    }
    case "claude-code-oauth-token": {
      return {
        CLAUDE_CODE_OAUTH_TOKEN: secretReference(
          MODEL_PROVIDER_TYPES[type].secretName,
        ),
        ANTHROPIC_MODEL: upstreamModel,
      };
    }
    case "grok":
    case "antigravity": {
      // Native login uses a placeholder. Only the host receives the grant.
      return {};
    }
    default: {
      throw new Error("Unsupported subscription provider");
    }
  }
}
