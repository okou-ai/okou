import type { UsageRecordKindBreakdown } from "@okouai/api-contracts/contracts/usage-record";
import {
  isAutoRunPreset,
  isAutoSelectedModel,
} from "@okouai/core/auto-run-model";
import { getModelDisplayName } from "@okouai/core/model-display-name";
import { i18n } from "../i18n/index.ts";

interface CreditUsageEntry {
  readonly kind: string;
  readonly provider: string;
  readonly displayName?: string;
  readonly credits: number;
}

interface CreditUsageDisplayRow {
  readonly key: string;
  readonly label: string;
  readonly credits: number;
}

const USAGE_DISPLAY_NAMES = {
  avatar(): string {
    return i18n.t(($) => {
      return $.usage.displayNames.avatar;
    });
  },
  dataSearch(): string {
    return i18n.t(($) => {
      return $.usage.displayNames.dataSearch;
    });
  },
  imageRecognition(): string {
    return i18n.t(($) => {
      return $.usage.displayNames.imageRecognition;
    });
  },
  translation(): string {
    return i18n.t(($) => {
      return $.usage.displayNames.translation;
    });
  },
} as const;

// Both row grouping and segment transfers use this set. Reporting retains the
// original ledger kinds in Other; only the display combines them in Connectors.
const DATA_SEARCH_USAGE_KINDS: ReadonlySet<string> = new Set([
  "finance",
  "maps",
  "weather",
  "seo",
  "social",
  "commerce",
  "scrape",
  "web-search",
  "people-search",
  "data-search",
]);

const MANAGED_USAGE_KIND_DISPLAY_NAMES: Readonly<Record<string, () => string>> =
  {
    "data-search": USAGE_DISPLAY_NAMES.dataSearch,
    "image-recognition": USAGE_DISPLAY_NAMES.imageRecognition,
    translation: USAGE_DISPLAY_NAMES.translation,
  };

const MODEL_DISPLAY_NAMES: Readonly<Record<string, () => string>> = {
  "heygen-avatar-iii": USAGE_DISPLAY_NAMES.avatar,
  "joggai-talking-avatar": USAGE_DISPLAY_NAMES.avatar,
  // Rows recorded before image tasks moved to task-scoped kinds carry
  // kind "model" with this provider; nothing else runs it as a chat model.
  "google/gemini-3.5-flash": USAGE_DISPLAY_NAMES.imageRecognition,
};

function titleCaseUsageToken(token: string): string {
  const upper = token.toUpperCase();
  if (["AI", "API", "GLM", "GPT", "ID", "SQL", "URL"].includes(upper)) {
    return upper;
  }

  return token.charAt(0).toUpperCase() + token.slice(1);
}

function formatUsageDisplayName(value: string): string {
  const normalized = value.trim();
  if (!normalized) {
    return i18n.t(($) => {
      return $.usage.displayNames.usage;
    });
  }

  return normalized
    .split(/[/._-]+/)
    .filter((token) => {
      return token.length > 0;
    })
    .map(titleCaseUsageToken)
    .join(" ");
}

function stripUsageProviderPrefix(value: string): string {
  const normalized = value.trim();
  if (normalized.startsWith("fal-ai/")) {
    return normalized.slice("fal-ai/".length);
  }
  if (normalized.startsWith("bytedance/")) {
    return normalized.slice("bytedance/".length);
  }
  if (normalized.startsWith("dreamina-")) {
    return normalized.slice("dreamina-".length);
  }
  return normalized;
}

/**
 * A run model row names the model the run actually used: server-resolved
 * displayName when present (including retired models), localized Auto for
 * Auto/preset providers, otherwise the recorded raw ID.
 */
function runModelDisplayName(
  model: string,
  displayName: string | undefined,
): string {
  const usageDisplayName = MODEL_DISPLAY_NAMES[model];
  if (usageDisplayName) {
    return usageDisplayName();
  }
  const autoIdentity: boolean =
    isAutoSelectedModel(model) || isAutoRunPreset(model);
  if (autoIdentity) {
    return i18n.t(($) => {
      return $.settings.models.picker.auto;
    });
  }
  return displayName ?? model;
}

/**
 * Image and video generation models are not run models and have no server
 * catalog; their labels come from the generation model tables in core.
 */
function generationModelDisplayName(model: string): string {
  const usageDisplayName = MODEL_DISPLAY_NAMES[model];
  if (usageDisplayName) {
    return usageDisplayName();
  }

  const directDisplayName = getModelDisplayName(model);
  if (directDisplayName !== model) {
    return directDisplayName;
  }

  const strippedModel = stripUsageProviderPrefix(model);
  const strippedDisplayName = getModelDisplayName(strippedModel);
  if (strippedDisplayName !== strippedModel) {
    return strippedDisplayName;
  }

  return formatUsageDisplayName(strippedModel);
}

function usageKindBase(kind: string): string {
  return kind.split("/", 1)[0];
}

/**
 * Managed capabilities are one product surface regardless of which vendor
 * served the request. All data kinds share one row; other capabilities merge
 * on their own kind. Stored kinds and provider identities (for example
 * "socialkit" or "monid/instagram") remain untouched.
 */
function managedUsageRowKey(kind: string): string | null {
  const baseKind = usageKindBase(kind);
  if (DATA_SEARCH_USAGE_KINDS.has(baseKind)) {
    return "data-search";
  }
  return Object.hasOwn(MANAGED_USAGE_KIND_DISPLAY_NAMES, baseKind)
    ? baseKind
    : null;
}

function getCreditUsageDisplayName(
  kind: string,
  provider: string,
  displayName: string | undefined,
): string {
  const baseKind = usageKindBase(kind);
  const managedKindDisplayName =
    MANAGED_USAGE_KIND_DISPLAY_NAMES[managedUsageRowKey(kind) ?? baseKind];
  if (managedKindDisplayName) {
    return managedKindDisplayName();
  }

  if (!provider || provider === "unknown") {
    return formatUsageDisplayName(kind);
  }

  const normalizedProvider = provider.trim();
  if (baseKind === "model") {
    return runModelDisplayName(normalizedProvider, displayName);
  }
  if (baseKind === "image" || baseKind === "video") {
    return generationModelDisplayName(normalizedProvider);
  }

  return formatUsageDisplayName(normalizedProvider);
}

function parseUsageKind(kind: string): {
  readonly kind: string;
  readonly provider?: string;
} {
  const parts = kind.split("/");
  const parsedKind = parts[0];
  if (
    (parsedKind === "model" ||
      parsedKind === "image" ||
      parsedKind === "video") &&
    parts.length >= 2
  ) {
    const categoryIndex = parts.findIndex((part, index) => {
      return (
        index > 1 && (part.startsWith("tokens.") || part.startsWith("output_"))
      );
    });
    const providerParts =
      categoryIndex > 1 ? parts.slice(1, categoryIndex) : parts.slice(1);
    const provider = providerParts.join("/");
    if (provider) {
      return { kind: parsedKind, provider };
    }
  }

  return { kind };
}

function modelUsageRowIdentity(
  provider: string,
  displayName: string | undefined,
): string {
  const normalized = provider.trim();
  const autoIdentity: boolean =
    isAutoSelectedModel(normalized) || isAutoRunPreset(normalized);
  if (autoIdentity) {
    return "auto";
  }
  return displayName ?? normalized;
}

export function buildCreditUsageDisplayRows(
  entries: readonly CreditUsageEntry[],
): readonly CreditUsageDisplayRow[] {
  const rows = new Map<string, CreditUsageDisplayRow>();
  for (const entry of entries) {
    const parsed = parseUsageKind(entry.kind);
    const provider = parsed.provider ?? entry.provider;
    const managedKey = managedUsageRowKey(parsed.kind);
    const identity =
      parsed.kind === "model"
        ? modelUsageRowIdentity(provider, entry.displayName)
        : provider;
    const key = managedKey
      ? `kind:${managedKey}`
      : `${parsed.kind}:${identity}`;
    const existing = rows.get(key);
    rows.set(key, {
      key,
      label: getCreditUsageDisplayName(
        parsed.kind,
        provider,
        entry.displayName,
      ),
      credits: (existing?.credits ?? 0) + entry.credits,
    });
  }
  return Array.from(rows.values());
}

export function buildCreditUsageDisplaySegments(
  breakdown: readonly UsageRecordKindBreakdown[],
) {
  const segments = new Map<
    UsageRecordKindBreakdown["kind"],
    {
      kind: UsageRecordKindBreakdown["kind"];
      credits: number;
      entries: CreditUsageEntry[];
    }
  >();

  function getSegment(kind: UsageRecordKindBreakdown["kind"]) {
    let segment = segments.get(kind);
    if (!segment) {
      segment = { kind, credits: 0, entries: [] };
      segments.set(kind, segment);
    }
    return segment;
  }

  for (const source of breakdown) {
    const segment = getSegment(source.kind);
    segment.credits += source.credits;
    for (const provider of source.providers) {
      const usageKinds =
        provider.usageKinds.length > 0
          ? provider.usageKinds
          : [{ kind: source.kind, credits: provider.credits }];
      for (const usageKind of usageKinds) {
        const entry: CreditUsageEntry = {
          ...usageKind,
          provider: provider.provider,
          ...(provider.displayName !== undefined
            ? { displayName: provider.displayName }
            : {}),
        };
        // Move each data entry exactly once, subtracting the same amount from
        // Other that is added to Connectors; already-classified entries stay put.
        const baseKind = usageKindBase(usageKind.kind);
        const target =
          source.kind === "other" && DATA_SEARCH_USAGE_KINDS.has(baseKind)
            ? getSegment("connector")
            : segment;
        if (target !== segment) {
          segment.credits -= entry.credits;
          target.credits += entry.credits;
        }
        target.entries.push(entry);
      }
    }
  }

  return Array.from(segments.values())
    .filter((segment) => {
      return segment.credits > 0;
    })
    .map((segment) => {
      return {
        kind: segment.kind,
        credits: segment.credits,
        rows: buildCreditUsageDisplayRows(segment.entries),
      };
    });
}
