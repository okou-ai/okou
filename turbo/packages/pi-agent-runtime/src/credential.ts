import type { PiModelConfig } from "@okouai/api-contracts/contracts/runners";
import {
  normalizePiExecutionRoute,
  type PiExecutionRoute,
} from "./execution-route";

import type { PiAgentCredentialReference, PiAgentModelConfig } from "./types";

async function resolvedCredentialValue(args: {
  readonly binding: PiAgentCredentialReference;
  readonly resolveCredential: (
    binding: PiAgentCredentialReference,
  ) => string | Promise<string>;
}): Promise<string> {
  const value = await args.resolveCredential(args.binding);
  if (!value.trim()) {
    throw new Error(`Pi ${args.binding.kind} credential is unavailable`);
  }
  return value;
}

/**
 * Materialize one validated route at an execution edge. Callers control where
 * values come from: maintenance workers supply decrypted secrets, while Sandbox launch
 * supplies only its existing opaque environment placeholders.
 */
export async function materializePiAgentModelConfig(args: {
  readonly config: PiModelConfig;
  readonly resolveCredential: (
    binding: PiAgentCredentialReference,
  ) => string | Promise<string>;
}): Promise<PiAgentModelConfig> {
  return await materializePiExecutionRoute({
    route: normalizePiExecutionRoute(args.config),
    resolveCredential: args.resolveCredential,
  });
}

/** Materialize captured internal intent without reselecting its provider. */
export async function materializePiExecutionRoute(args: {
  readonly route: PiExecutionRoute;
  readonly resolveCredential: (
    binding: PiAgentCredentialReference,
  ) => string | Promise<string>;
}): Promise<PiAgentModelConfig> {
  const { credentialBindings, ...route } = structuredClone(args.route);
  const credential = await resolvedCredentialValue({
    binding: credentialBindings[0],
    resolveCredential: args.resolveCredential,
  });
  return {
    ...route,
    apiKey: credential,
  };
}
