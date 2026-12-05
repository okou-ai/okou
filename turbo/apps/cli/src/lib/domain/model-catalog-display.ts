import type { V2ModelItem } from "@okouai/api-contracts/contracts/models";
import { isAutoSelectedModel } from "@okouai/core/auto-run-model";

/** Per-model saved preferences keyed by plain catalog model id. */
type ThreadModelSettings = Readonly<
  Record<string, { readonly effort?: string } | undefined>
>;

function findModel(
  models: readonly V2ModelItem[],
  model: string,
): V2ModelItem | undefined {
  return models.find((candidate) => {
    return candidate.id === model;
  });
}

/** The CLI argument for Auto, which the API represents as a null selection. */
const AUTO_MODEL_ARGUMENT = "auto";
export const AUTO_MODEL_LABEL = "Auto";

/** Auto aliases send nullable intent to both API releases; other IDs pass through. */
export function parseModelSelectionArgument(value: string): string | null {
  return isAutoSelectedModel(value.trim().toLowerCase()) ? null : value;
}

/** The argument that selects a model: its id, or `auto` for Auto. */
export function formatModelSelectionArgument(model: string | null): string {
  return model === null || isAutoSelectedModel(model)
    ? AUTO_MODEL_ARGUMENT
    : model;
}

/** `Auto`, or `Display Name (model-id)` for any other selection. */
export function formatModelSelection(
  models: readonly V2ModelItem[],
  model: string | null,
): string {
  if (model === null || isAutoSelectedModel(model)) {
    return AUTO_MODEL_LABEL;
  }
  const name = getModelDisplayName(models, model);
  return name === model ? model : `${name} (${model})`;
}

export function getModelDisplayName(
  models: readonly V2ModelItem[],
  model: string,
): string {
  return findModel(models, model)?.name ?? model;
}

/** Efforts the model accepts, as narrowed by `GET /api/v2/models`. */
export function getModelEfforts(
  models: readonly V2ModelItem[],
  model: string | null,
): readonly string[] | undefined {
  if (model === null || isAutoSelectedModel(model)) {
    return [];
  }
  const entry = findModel(models, model);
  if (!entry) {
    return undefined;
  }
  return entry.efforts ?? [];
}

/**
 * The effort a thread runs with: its saved override when supported by the
 * model, otherwise the model's default effort.
 */
export function getThreadEffort(
  models: readonly V2ModelItem[],
  model: string | null,
  settings: ThreadModelSettings | null | undefined,
): string | null {
  if (model === null || isAutoSelectedModel(model)) {
    return null;
  }
  const entry = findModel(models, model);
  const saved = settings?.[model]?.effort;
  if (saved !== undefined) {
    if (
      !entry ||
      (entry.efforts ?? []).some((effort) => {
        return effort === saved;
      })
    ) {
      return saved;
    }
  }
  return entry?.defaultEffort ?? null;
}

/**
 * `Auto`, or `Display Name (model-id)` for the thread's selected model,
 * followed by its effective effort.
 */
export function formatThreadModel(
  models: readonly V2ModelItem[],
  storedModel: string | null,
  settings?: ThreadModelSettings | null,
): string {
  const effort = getThreadEffort(models, storedModel, settings);
  const suffix = effort ? ` · effort ${effort}` : "";
  return `${formatModelSelection(models, storedModel)}${suffix}`;
}
