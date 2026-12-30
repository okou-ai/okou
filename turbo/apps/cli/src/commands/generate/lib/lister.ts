import chalk from "chalk";
import type { ConnectorCatalogItem } from "../../../lib/api/domains/connectors";
import {
  listConnectorCatalog,
  listConnectedConnectors,
} from "../../../lib/api/domains/connectors";
import { getPlatformOrigin } from "../../../lib/platform-url";
import { isPaidToolEnabled } from "../../../lib/command/paid-tools";
import {
  connectorSetupLink,
  printConnectorSetup,
  connectorActionCallbackAvailable,
} from "../../connector/action-url";
import { printLinkInstruction } from "../../shared/action-link-instruction";
import {
  isRunBoundConnectorContext,
  resolveRunConnectorAccountLookups,
  type RunConnectorAccountLookup,
} from "../../connector/run-account-context";
import {
  DEFAULT_IMAGE_MODEL,
  IMAGE_MODEL_CONFIGS,
  IMAGE_MODEL_PICKER_ALIASES,
} from "@okouai/core/image-model-catalog";
import {
  getConnectorGenerationType,
  type ConnectorGenerationType,
  type GenerationType,
} from "./generation-type";

const IMAGE_MODEL_SETTING_SUMMARY = `the image model selected in Settings › Built-in tools (default ${IMAGE_MODEL_CONFIGS[DEFAULT_IMAGE_MODEL].alias})`;

interface BuiltInGenerationCommand {
  label: string;
  command: string;
  description: string;
}

interface GenerationContext {
  readonly lines: readonly string[];
}

const BUILT_IN_GENERATION_COMMANDS: Partial<
  Record<GenerationType, BuiltInGenerationCommand>
> = {
  image: {
    label: "Built-in image generation",
    command: "okou generate image --provider built-in -h",
    description: `Models: Uses ${IMAGE_MODEL_SETTING_SUMMARY}. Available: ${IMAGE_MODEL_PICKER_ALIASES.join(", ")}. Where enabled, qwen-image-3.5 replaces qwen-image-3.`,
  },
  presentation: {
    label: "Built-in presentation generation",
    command: "okou generate presentation -h",
    description: "Returns authoring instructions for the current Run.",
  },
  report: {
    label: "Built-in report generation",
    command: "okou generate report -h",
    description: "Returns authoring instructions for the current Run.",
  },
  "docs-design": {
    label: "Built-in docs design generation",
    command: "okou generate docs-design -h",
    description: "Returns authoring instructions for the current Run.",
  },
  poster: {
    label: "Built-in poster generation",
    command: "okou generate poster -h",
    description: "Returns authoring instructions for the current Run.",
  },
  "dashboard-design": {
    label: "Built-in dashboard design generation",
    command: "okou generate dashboard-design -h",
    description: "Returns authoring instructions for the current Run.",
  },
  "mobile-app-design": {
    label: "Built-in mobile app design generation",
    command: "okou generate mobile-app-design -h",
    description: "Returns authoring instructions for the current Run.",
  },
  website: {
    label: "Built-in website generation",
    command: "okou generate website -h",
    description: "Returns authoring instructions for the current Run.",
  },
  sprite: {
    label: "Built-in sprite asset generation",
    command: "okou generate sprite -h",
    description: `Models: Built-in image generation with ${IMAGE_MODEL_SETTING_SUMMARY}`,
  },
};

const GENERATION_CONTEXT: Partial<Record<GenerationType, GenerationContext>> = {
  website: {
    lines: [
      "Standalone static website artifacts can be authored locally and published with okou host for a hosted URL.",
      "okou host is for static directories with index.html; it is not a general deploy system for apps that need a backend, database, worker, or long-running process.",
      "Existing web app changes should usually follow the project's own build, test, and deploy workflow.",
    ],
  },
};

const GENERATION_TYPE_LABELS: Record<GenerationType, string> = {
  code: "Code",
  "dashboard-design": "Dashboard design",
  document: "Document",
  "docs-design": "Docs design",
  image: "Image",
  "mobile-app-design": "Mobile app design",
  music: "Music",
  poster: "Poster",
  presentation: "Presentation",
  report: "Report",
  sprite: "Sprite",
  text: "Text",
  website: "Website",
};

type CandidateStatus =
  | "ready"
  | "needs-reconnect"
  | "saved-accounts"
  | "not-connected"
  | "unavailable-for-run";

interface ListerOptions {
  all?: boolean;
}

interface GenerationCandidate {
  connectorSlug: string;
  label: string;
  status: CandidateStatus;
  reason: string;
  account?: string;
  authMethod?: string;
  action?: {
    label: string;
    setup: Awaited<ReturnType<typeof connectorSetupLink>>;
  };
}

function getBuiltInCommand(
  generationType: GenerationType,
): BuiltInGenerationCommand | null {
  if (generationType === "image" && !isPaidToolEnabled("image-generation"))
    return null;
  return BUILT_IN_GENERATION_COMMANDS[generationType] ?? null;
}

function getGenerationContext(
  generationType: GenerationType,
): GenerationContext | null {
  return GENERATION_CONTEXT[generationType] ?? null;
}

function getGenerationConnectors<T extends ConnectorCatalogItem>(
  generationType: ConnectorGenerationType,
  connectors: readonly T[],
): T[] {
  return connectors
    .filter((connector) => {
      return connector.generation.includes(generationType);
    })
    .sort((a, b) => {
      return a.slug.localeCompare(b.slug);
    });
}

async function toCurrentCandidate(params: {
  connector: ConnectorCatalogItem;
  hasSavedAccounts: boolean;
  platformOrigin: string;
}): Promise<GenerationCandidate> {
  const { connector, hasSavedAccounts, platformOrigin } = params;
  return {
    connectorSlug: connector.slug,
    label: connector.label,
    status: hasSavedAccounts ? "saved-accounts" : "not-connected",
    reason: hasSavedAccounts
      ? `saved accounts; inspect with okou connector status ${connector.slug}`
      : "no saved accounts",
    action: hasSavedAccounts
      ? {
          label: `Manage ${connector.label} accounts`,
          setup: { url: `${platformOrigin}/connectors` },
        }
      : {
          label: `Connect ${connector.label}`,
          setup: await connectorSetupLink(platformOrigin, connector.slug),
        },
  };
}

type RunUnavailableAccountLookup = Exclude<
  RunConnectorAccountLookup,
  { readonly state: "available" }
>;

function runUnavailableReason(lookup: RunUnavailableAccountLookup): string {
  switch (lookup.state) {
    case "context-unavailable":
      return "run account context unavailable; start a new run";
    case "not-admitted":
      return "not admitted for this run; change the thread selection and start a new run";
    case "metadata-unavailable":
      return `selected account ${lookup.connectionId} metadata unavailable or deleted; select an account and start a new run`;
  }
}

async function toRunCandidate(params: {
  connector: ConnectorCatalogItem;
  lookup: RunConnectorAccountLookup;
  platformOrigin: string;
}): Promise<GenerationCandidate> {
  const { connector, lookup, platformOrigin } = params;
  if (lookup.state !== "available") {
    return {
      connectorSlug: connector.slug,
      label: connector.label,
      status: "unavailable-for-run",
      reason: runUnavailableReason(lookup),
    };
  }

  const needsReconnect =
    lookup.metadata.connectionStatus === "reconnect-required";
  const status: CandidateStatus = needsReconnect ? "needs-reconnect" : "ready";
  const reason = needsReconnect
    ? "connected, reconnect required"
    : "connected and selected for this Run";
  const action = needsReconnect
    ? {
        label: `Reconnect ${connector.label}`,
        setup: await connectorSetupLink(
          platformOrigin,
          connector.slug,
          lookup.connectionId,
        ),
      }
    : undefined;
  return {
    connectorSlug: connector.slug,
    label: connector.label,
    status,
    reason,
    account: lookup.label,
    authMethod: lookup.metadata.authMethod,
    action,
  };
}

function pad(value: string, width: number): string {
  return value.padEnd(width);
}

function renderRows(candidates: GenerationCandidate[]): void {
  const connectorSlugWidth = Math.max(
    4,
    ...candidates.map((candidate) => {
      return candidate.connectorSlug.length;
    }),
  );
  const labelWidth = Math.max(
    5,
    ...candidates.map((candidate) => {
      return candidate.label.length;
    }),
  );

  for (const candidate of candidates) {
    const suffix =
      candidate.status === "ready"
        ? (candidate.account ?? candidate.authMethod ?? "")
        : candidate.reason;
    console.log(
      `  ${pad(candidate.connectorSlug, connectorSlugWidth)}  ${pad(candidate.label, labelWidth)}  ${suffix}`,
    );
  }
}

function renderActions(
  candidates: GenerationCandidate[],
  runBound: boolean,
): void {
  const actions = candidates.flatMap((candidate) => {
    return candidate.action ? [candidate.action] : [];
  });
  if (actions.length === 0) return;

  console.log("");
  console.log("Next actions:");
  for (const action of actions) {
    printConnectorSetup(action.label, action.setup);
  }
  if (
    actions.some((action) => {
      return Boolean(action.setup.url);
    })
  ) {
    printLinkInstruction({
      note:
        runBound && !connectorActionCallbackAvailable()
          ? "After completing connector or authorization changes, start a new run."
          : undefined,
    });
  } else if (runBound && !connectorActionCallbackAvailable()) {
    console.log("");
    console.log(
      "After completing connector or authorization changes, start a new run.",
    );
  }
}

function renderBuiltInCommand(generationType: GenerationType): void {
  const command = getBuiltInCommand(generationType);
  if (!command) return;

  console.log("");
  console.log("Built-in command:");
  console.log(`  Okou  ${command.label}`);
  if (generationType !== "sprite" || isPaidToolEnabled("image-generation")) {
    console.log(`  ${command.description}`);
  }
  console.log(`  Use: ${command.command}`);
}

function renderGenerationContext(generationType: GenerationType): void {
  const context = getGenerationContext(generationType);
  if (!context) return;

  console.log("");
  console.log("Context:");
  for (const line of context.lines) {
    console.log(`  - ${line}`);
  }
}

function renderText(params: {
  generationType: GenerationType;
  ready: GenerationCandidate[];
  other: GenerationCandidate[];
  showAll: boolean;
  runBound: boolean;
}): void {
  const { generationType, ready, other, showAll, runBound } = params;
  const label = GENERATION_TYPE_LABELS[generationType];
  const scope = runBound ? "for current run" : "(saved-account directory)";

  console.log(`${label} generation choices ${scope}`);
  console.log("");

  if (!runBound) {
    console.log(
      "Saved accounts may need setup, reconnect, or permission updates. Inspect connector status before use; directory membership does not establish availability in a Run.",
    );
    console.log("");
  }

  const hasBuiltInCommand = getBuiltInCommand(generationType) !== null;
  const showConnectorSummary =
    ready.length > 0 || !hasBuiltInCommand || showAll;
  if (showConnectorSummary) {
    console.log("Connectors:");
    if (ready.length > 0) {
      renderRows(ready);
    } else {
      console.log(
        runBound
          ? `  No ready ${generationType} generation connectors found.`
          : `  No ${generationType} generation connectors with saved accounts found.`,
      );
    }
  }

  renderBuiltInCommand(generationType);
  renderGenerationContext(generationType);

  if (showAll && other.length > 0) {
    console.log("");
    console.log(`Other ${generationType} generation connectors`);
    console.log("");
    renderRows(other);
  }

  if (showAll) {
    renderActions(other, runBound);
  }
}

type GenerationCatalogSource =
  | {
      readonly kind: "run";
      readonly connectors: readonly ConnectorCatalogItem[];
    }
  | {
      readonly kind: "current";
      readonly connectors: readonly ConnectorCatalogItem[];
    }
  | { readonly kind: "none"; readonly connectors: readonly [] };

async function loadGenerationCatalog(
  connectorGenerationType: ConnectorGenerationType | null,
  runBound: boolean,
): Promise<GenerationCatalogSource> {
  if (!connectorGenerationType) {
    return { kind: "none", connectors: [] };
  }
  const { connectors } = await listConnectorCatalog({
    generation: connectorGenerationType,
  });
  return { kind: runBound ? "run" : "current", connectors };
}

export async function runLister(
  generationType: GenerationType,
  options: ListerOptions = {},
): Promise<void> {
  const connectorGenerationType = getConnectorGenerationType(generationType);
  const runBound = isRunBoundConnectorContext();
  const [catalog, platformOrigin] = await Promise.all([
    loadGenerationCatalog(connectorGenerationType, runBound),
    getPlatformOrigin(),
  ]);
  const candidates: GenerationCandidate[] = [];
  if (connectorGenerationType && catalog.kind === "run") {
    const connectors = getGenerationConnectors(
      connectorGenerationType,
      catalog.connectors,
    );
    const lookups = await resolveRunConnectorAccountLookups(
      connectors.map((connector) => {
        return { kind: "builtin", connectorSlug: connector.slug };
      }),
    );
    for (const [index, connector] of connectors.entries()) {
      const lookup = lookups[index];
      if (!lookup) {
        throw new Error("Missing run account lookup for generation connector");
      }
      candidates.push(
        await toRunCandidate({
          connector,
          lookup,
          platformOrigin,
        }),
      );
    }
  } else if (connectorGenerationType && catalog.kind === "current") {
    const connectors = getGenerationConnectors(
      connectorGenerationType,
      catalog.connectors,
    );
    const directory =
      connectors.length > 0 ? await listConnectedConnectors() : null;
    const savedSlugs = new Set(
      directory?.builtinConnectors.map((connector) => {
        return connector.slug;
      }),
    );
    for (const connector of connectors) {
      candidates.push(
        await toCurrentCandidate({
          connector,
          hasSavedAccounts: savedSlugs.has(connector.slug),
          platformOrigin,
        }),
      );
    }
  }
  const ready = candidates.filter((candidate) => {
    return (
      candidate.status === "ready" || candidate.status === "saved-accounts"
    );
  });
  const other = candidates.filter((candidate) => {
    return (
      candidate.status !== "ready" && candidate.status !== "saved-accounts"
    );
  });
  renderText({
    generationType,
    ready,
    other,
    showAll: options.all === true,
    runBound,
  });

  const shouldShowOtherHint =
    !options.all &&
    other.length > 0 &&
    (ready.length > 0 || getBuiltInCommand(generationType) === null);
  if (shouldShowOtherHint) {
    console.log("");
    console.log(
      chalk.dim(
        `Use --all to see every ${generationType} generation candidate.`,
      ),
    );
  }
}
