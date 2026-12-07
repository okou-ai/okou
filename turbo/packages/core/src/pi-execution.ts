import { isBuiltInModelProviderType } from "@okouai/api-contracts/contracts/model-provider-types";
import {
  AUTO_SELECTED_MODEL,
  AUTO_RUN_PROVIDER,
  isAutoSelectedModel,
} from "./auto-run-model";
import {
  isPiRuntimeIdentityResolvable,
  type PiRuntimeIdentity,
} from "./pi-runtime-capability";

/**
 * The selected model as Pi admission sees it. Auto is the only Pi route and its
 * capabilities are platform-owned, so no catalog column feeds this projection.
 */
export interface PiCatalogModel {
  readonly model: string;
}

/** Any catalog projection whose rows carry model IDs. */
export interface PiCatalogSource {
  readonly models: readonly { readonly model: string }[];
}

export function piCatalogModel(
  catalog: PiCatalogSource | null,
  model: string | null | undefined,
): PiCatalogModel | null {
  if (isAutoSelectedModel(model)) {
    return { model: AUTO_SELECTED_MODEL };
  }
  const row = catalog?.models.find((entry) => {
    return entry.model === model;
  });
  return row ? { model: row.model } : null;
}

export function isPresetUpstreamModel(
  upstreamModel: string | null | undefined,
): boolean {
  return upstreamModel?.startsWith("@preset/") ?? false;
}

export interface PiRouteArgs {
  readonly catalogModel: PiCatalogModel | null;
  readonly modelProviderType: string | null | undefined;
  readonly runtimeProviderType: string | null | undefined;
}

export interface PiExecutionRouteArgs extends PiRouteArgs {
  readonly codexServiceTier: "fast" | "ultrafast" | undefined;
}

function isAutoRoute(args: PiRouteArgs): boolean {
  return (
    isAutoSelectedModel(args.catalogModel?.model) &&
    isBuiltInModelProviderType(args.modelProviderType) &&
    (args.runtimeProviderType == null ||
      isBuiltInModelProviderType(args.runtimeProviderType) ||
      args.runtimeProviderType === AUTO_RUN_PROVIDER)
  );
}

/**
 * Only Auto runs on Pi. Personal subscriptions always run on their vendor's
 * native harness: Codex for ChatGPT and Claude Code for Claude.
 */
export function isPiAdmittedRoute(args: PiExecutionRouteArgs): boolean {
  return isAutoRoute(args) && args.codexServiceTier === undefined;
}

export function piRouteCatalogIdentities(
  args: PiRouteArgs,
): readonly PiRuntimeIdentity[] {
  return isAutoRoute(args)
    ? [{ provider: "openrouter", model: AUTO_SELECTED_MODEL }]
    : [];
}

export function isPiRouteRuntimeCapable(args: PiRouteArgs): boolean {
  const identities = piRouteCatalogIdentities(args);
  return (
    identities.length > 0 && identities.every(isPiRuntimeIdentityResolvable)
  );
}

export function isPiExecutionRoute(args: PiExecutionRouteArgs): boolean {
  return isPiAdmittedRoute(args) && isPiRouteRuntimeCapable(args);
}
