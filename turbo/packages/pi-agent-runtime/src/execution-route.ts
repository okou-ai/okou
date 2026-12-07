import {
  piModelConfigSchema,
  type PiModelConfig,
  type PiModelConfigV2,
} from "@okouai/api-contracts/contracts/runners";

import type { PiAgentCredentialReference } from "./types";

type ModelRouteFields = Pick<
  PiModelConfigV2,
  "baseUrl" | "model" | "catalogModel" | "thinkingLevel"
>;

type CredentialBinding<K extends PiAgentCredentialReference["kind"]> =
  PiAgentCredentialReference & { readonly kind: K };

/** In-process captured intent. Never persist this in place of the original wire. */
export type PiExecutionRoute =
  | (ModelRouteFields & {
      readonly provider: "openrouter";
      readonly serviceTier?: "priority";
      readonly dialect: "openai-responses";
      readonly transport: "sse";
      readonly credentialBindings: readonly [CredentialBinding<"api-key">];
    })
  | (ModelRouteFields & {
      readonly provider: "openrouter";
      readonly dialect: "openai-completions";
      readonly transport: "sse";
      readonly credentialBindings: readonly [CredentialBinding<"api-key">];
    });

/**
 * Normalize the supported readers, taking owned copies of nested policy before
 * any asynchronous credential work. Validation remains at the wire boundary;
 * the original generation is still authoritative for claims and observation.
 */
export function normalizePiExecutionRoute(
  wire: PiModelConfig,
): PiExecutionRoute {
  const config = piModelConfigSchema.parse(wire);
  if (config.dialect === "openai-completions") {
    const {
      schemaVersion: _schemaVersion,
      credentialBindings,
      ...route
    } = config;
    const [binding] = credentialBindings;
    if (binding?.kind !== "api-key")
      throw new Error("Pi Chat Completions requires its api-key binding");
    return {
      ...route,
      credentialBindings: [{ ...binding, kind: "api-key" }],
    };
  }
  const {
    schemaVersion: _schemaVersion,
    credentialBindings,
    serviceTier,
    ...route
  } = config;
  const [binding] = credentialBindings;
  if (binding?.kind !== "api-key")
    throw new Error("Pi model config is missing its api-key binding");
  return {
    ...route,
    dialect: "openai-responses",
    ...(serviceTier === undefined ? {} : { serviceTier }),
    credentialBindings: [{ ...binding, kind: "api-key" }],
  };
}
