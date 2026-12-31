import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { approvalOption } from "../../lib/approval";
import { workflowTerms } from "../../lib/workflow-terms";
import { Command } from "commander";
import chalk from "chalk";
import { connectorAccountTargetKey } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  searchConnectors,
  listConnectedConnectors,
} from "../../lib/api/domains/connectors";
import { googleAgentRequirements } from "../../lib/okou-env";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { getPlatformOrigin } from "../../lib/platform-url";
import { padEndAnsi, stripAnsi } from "./connected-as";
import {
  isWorkspaceService,
  workspaceReplacements,
} from "@okouai/connectors/connector-catalog/artifacts/google-workspace";
import {
  requiresWorkspaceService,
  workspaceMcpGuidance,
} from "./workspace-guidance";
import {
  connectorHasSavedAccounts,
  connectorDiscoveryJson,
  connectorDiscoveryTarget,
  renderConnectorDiscoveryConnectedAsCell,
  type ConnectorDiscoveryDefinition,
} from "./discovery";
import { CONNECTOR_SEARCH_LIMIT } from "@okouai/api-contracts/contracts/connectors";
import {
  currentConnectorSearchAction,
  connectorSearchActionLinks,
  printConnectorSearchGuidance,
  runConnectorSearchAction,
  type ConnectorSearchAction,
} from "./search-guidance";
import {
  isRunBoundConnectorContext,
  resolveRunConnectorActionLookups,
  type RunConnectorAccountLookup,
} from "./run-account-context";
import { connectorInspectionType } from "./inspection";
import {
  CALLBACK_PROMPT_GUIDANCE,
  CALLBACK_PROMPT_MAX_LENGTH,
} from "./action-url";

const EXACT_MATCH_THRESHOLD = 80;

function parseLimit(raw: string): number {
  const trimmed = raw.trim();
  const n = Number(trimmed);
  if (!/^\d+$/.test(trimmed) || !Number.isSafeInteger(n) || n <= 0) {
    throw new Error(`--limit must be a positive integer, got "${raw}".`);
  }
  return n;
}

function renderRunAccountCell(lookup: RunConnectorAccountLookup): string {
  switch (lookup.state) {
    case "available":
      return lookup.label;
    case "metadata-unavailable":
      return lookup.connectionId;
    case "not-admitted":
    case "context-unavailable":
      return chalk.dim("-");
  }
}

function renderRunAvailabilityCell(lookup: RunConnectorAccountLookup): string {
  switch (lookup.state) {
    case "available":
      if (lookup.metadata.connectionStatus === "reconnect-required") {
        return chalk.yellow("no (reconnect needed)");
      }
      return chalk.green("yes");
    case "metadata-unavailable":
      return chalk.dim("no (metadata unavailable or deleted)");
    case "not-admitted":
      return chalk.dim("no (not admitted)");
    case "context-unavailable":
      return chalk.dim("unknown (run context unavailable)");
  }
}

interface SearchMatches {
  readonly total: number;
  readonly access: ReturnType<typeof googleAgentRequirements>;
  readonly results: readonly {
    readonly connector: ConnectorDiscoveryDefinition;
    readonly score: number;
    readonly skillAvailable: boolean;
  }[];
}

function legacyWorkspaceGuidance(
  slug: string,
  matches: SearchMatches,
  gmailMcp: boolean,
) {
  const { driveMcpOnly, slidesMcpOnly, gmailMcpOnly } = matches.access;
  const official = workspaceReplacements.get(slug);
  if (
    slug !== "google-drive" &&
    slug !== "gmail" &&
    official &&
    requiresWorkspaceService(official, matches.access)
  ) {
    const trigger =
      slug === "google-calendar"
        ? `Keep existing Calendar ${workflowTerms.noun} triggers on their original connection. `
        : "";
    return `${trigger}Use ${official} for agent tasks. Check the selected account with okou mcp list --json. Stop if access is unavailable.`;
  }
  if (slug === "google-drive" && driveMcpOnly && slidesMcpOnly) {
    return `Keep google-drive for existing ${workflowTerms.noun} triggers and user-initiated file actions. Use google-workspace-drive-mcp for Drive agent tasks and google-workspace-slides-mcp for Slides. Check the selected account separately for each service. Stop if access is unavailable.`;
  }
  if (slug === "gmail" && gmailMcpOnly) {
    return (
      `Existing Gmail ${workflowTerms.noun} triggers keep their original connection. ` +
      (gmailMcp
        ? "Use google-gmail-mcp for agent tasks."
        : "The Gmail connection for agent tasks is unavailable in these results. Stop if access is missing.")
    );
  }
  return undefined;
}

function sharedDriveGuidance(slug: string, access: SearchMatches["access"]) {
  if (slug !== "google-drive" || access.driveMcpOnly === access.slidesMcpOnly)
    return undefined;
  return access.driveMcpOnly
    ? "Use google-workspace-drive-mcp for Drive agent tasks. The google-drive skill is available for Slides only."
    : "Use google-workspace-slides-mcp for Slides agent tasks. The google-drive skill is available for Drive only.";
}

async function searchDefinitions(
  keyword: string,
  limit: number | undefined,
): Promise<SearchMatches> {
  if (limit !== undefined && limit > CONNECTOR_SEARCH_LIMIT) {
    throw new Error(`--limit cannot exceed ${CONNECTOR_SEARCH_LIMIT}.`);
  }
  const {
    connectors,
    total,
    gmailMcpOnly,
    driveMcpOnly,
    slidesMcpOnly,
    docsMcpOnly,
    sheetsMcpOnly,
    calendarMcpOnly,
    contactsMcpOnly,
  } = await searchConnectors(keyword, limit);
  const run = googleAgentRequirements();
  const results = connectors.map(
    ({ slug, label, custom, score, skillAvailable }) => {
      const connector: ConnectorDiscoveryDefinition = custom
        ? {
            kind: "custom",
            slug,
            label,
            customConnector: custom,
            integrationManaged: custom.integrationManaged,
          }
        : { kind: "catalog", slug, label };
      return { connector, score, skillAvailable };
    },
  );
  return {
    results,
    total,
    access: {
      gmailMcpOnly: gmailMcpOnly || run.gmailMcpOnly,
      driveMcpOnly: driveMcpOnly || run.driveMcpOnly,
      slidesMcpOnly: slidesMcpOnly || run.slidesMcpOnly,
      docsMcpOnly: docsMcpOnly || run.docsMcpOnly,
      sheetsMcpOnly: sheetsMcpOnly || run.sheetsMcpOnly,
      calendarMcpOnly: calendarMcpOnly || run.calendarMcpOnly,
      contactsMcpOnly: contactsMcpOnly || run.contactsMcpOnly,
    },
  };
}

async function workspaceGuides(
  matches: SearchMatches,
  runAccount?: (
    connector: ConnectorDiscoveryDefinition,
  ) => RunConnectorAccountLookup,
) {
  const guides = new Map<
    string,
    Awaited<ReturnType<typeof workspaceMcpGuidance>>
  >();
  for (const { connector } of matches.results) {
    if (connector.kind !== "catalog") continue;
    const slug = connector.slug;
    if (
      isWorkspaceService(slug) &&
      requiresWorkspaceService(slug, matches.access)
    ) {
      guides.set(
        slug,
        await workspaceMcpGuidance(slug, runAccount?.(connector)),
      );
    }
  }
  return guides;
}

async function printSearchResults(args: {
  readonly matches: SearchMatches;
  readonly runAccount?: (
    connector: ConnectorDiscoveryDefinition,
  ) => RunConnectorAccountLookup;
  readonly keyword: string;
  readonly limit: number | undefined;
  readonly json: boolean | undefined;
  readonly jsonConnector: (connector: ConnectorDiscoveryDefinition) => object;
  readonly availabilityHeader: string;
  readonly renderAvailability: (
    connector: ConnectorDiscoveryDefinition,
  ) => string;
  readonly accountHeader: string;
  readonly renderAccount: (connector: ConnectorDiscoveryDefinition) => string;
  readonly connectionAction: (
    connector: ConnectorDiscoveryDefinition,
  ) => ConnectorSearchAction | null;
  readonly origin: string;
  readonly approval?: ApprovalPresentation;
  readonly callbackPrompt: string | undefined;
}): Promise<void> {
  const { total } = args.matches;
  const runBound = args.runAccount !== undefined;

  if (args.callbackPrompt !== undefined && args.matches.results.length !== 1) {
    throw new Error(
      "--callback-prompt requires a single connector match. Narrow the search to the intended connector with --limit 1.",
    );
  }

  const guides = await workspaceGuides(args.matches, args.runAccount);
  const results = args.matches.results.map(
    ({ connector, score, skillAvailable }) => {
      const legacy =
        connector.kind === "catalog"
          ? legacyWorkspaceGuidance(
              connector.slug,
              args.matches,
              guides.has("google-gmail-mcp"),
            )
          : undefined;
      const mcp =
        connector.kind === "catalog" ? guides.get(connector.slug) : undefined;
      const hasSkill =
        !legacy && (mcp ? mcp.status === "ready" : skillAvailable);
      return {
        connector,
        score,
        skillCommand: hasSkill
          ? `okou connector skill ${connector.slug}`
          : undefined,
        guidance:
          legacy ??
          mcp?.guidance ??
          (connector.kind === "catalog"
            ? sharedDriveGuidance(connector.slug, args.matches.access)
            : undefined),
        unavailable: mcp?.status === "unavailable",
        action: legacy ? null : args.connectionAction(connector),
      };
    },
  );
  const actions = results.flatMap(({ action }) => {
    return action ? [action] : [];
  });
  if (args.json) {
    console.log(
      JSON.stringify(
        {
          context: runBound ? "run" : "current",
          query: { keyword: args.keyword, limit: args.limit ?? null },
          total,
          exactMatch:
            results.length > 0 && results[0]!.score >= EXACT_MATCH_THRESHOLD,
          connectors: results.map((result) => {
            return {
              ...args.jsonConnector(result.connector),
              ...(result.unavailable ? { availableForRun: false } : {}),
              score: result.score,
              skillCommand: result.skillCommand,
              guidance: result.guidance,
            };
          }),
          actions: await connectorSearchActionLinks({
            actions,
            origin: args.origin,
            callbackPrompt: args.callbackPrompt,
            approval: args.approval,
          }),
        },
        null,
        2,
      ),
    );
    return;
  }

  if (results.length === 0) {
    console.log("No matches found.");
    return;
  }

  const topScore = results[0]!.score;
  if (topScore < EXACT_MATCH_THRESHOLD) {
    console.log("No exact match. Showing closest:");
  }
  console.log(
    total > results.length
      ? `Supported connector matches: ${total}. Showing top ${results.length}:`
      : `Supported connector matches: ${total}.`,
  );

  const connectorSlugHeader = "SLUG";
  const availabilityCells = results.map((result) => {
    return result.unavailable
      ? chalk.dim("no (connection unavailable)")
      : args.renderAvailability(result.connector);
  });
  const accountCells = results.map((result) => {
    return args.renderAccount(result.connector);
  });
  const connectorSlugWidth = Math.max(
    connectorSlugHeader.length,
    ...results.map((result) => {
      return result.connector.slug.length;
    }),
  );
  const availabilityWidth = Math.max(
    args.availabilityHeader.length,
    ...availabilityCells.map((cell) => {
      return stripAnsi(cell).length;
    }),
  );
  const accountWidth = Math.max(
    args.accountHeader.length,
    ...accountCells.map((cell) => {
      return stripAnsi(cell).length;
    }),
  );

  const headerParts = [
    connectorSlugHeader.padEnd(connectorSlugWidth),
    args.availabilityHeader.padEnd(availabilityWidth),
    args.accountHeader.padEnd(accountWidth),
  ];
  console.log(chalk.dim(headerParts.join("  ")));

  for (let index = 0; index < results.length; index++) {
    const result = results[index]!;
    const parts = [
      result.connector.slug.padEnd(connectorSlugWidth),
      padEndAnsi(availabilityCells[index]!, availabilityWidth),
      padEndAnsi(accountCells[index]!, accountWidth),
    ];
    console.log(parts.join("  "));
  }

  for (const { guidance } of results) {
    if (guidance) console.log(guidance);
  }
  const skills = results.flatMap(({ skillCommand }) => {
    return skillCommand ? [skillCommand] : [];
  });
  if (skills.length > 0) {
    console.log(
      "Before using a connector, run its command and read the returned SKILL.md:",
    );
    for (const command of skills) console.log(`  ${command}`);
  }

  await printConnectorSearchGuidance({
    actions,
    origin: args.origin,
    runBound,
    callbackPrompt: args.callbackPrompt,
    approval: args.approval,
  });
}

export const searchCommand = new Command()
  .name("search")
  .addOption(approvalOption("connector.connect"))
  .description(
    "Search supported connectors by slug, label, description, category, generation type, or tag and show availability and connection links",
  )
  .argument("<keyword>", "Search keyword (case-insensitive)")
  .option("--json", "Output connector matches and actions as JSON")
  .option(
    "--callback-prompt <prompt>",
    `Required for a Web Chat connection link (use --limit 1; max ${CALLBACK_PROMPT_MAX_LENGTH} characters)`,
  )
  .option("--limit <n>", "Maximum number of results to display", parseLimit)
  .addHelpText(
    "after",
    `
Search the builtin catalog and workspace custom HTTP/MCP definitions.
Inside a Run, availability and account identity come from the Run's accounts.
Outside a Run, saved-account presence includes accounts that need reconnect.
Use custom:<uuid> to target an exact custom connector. A reconnect link may
also identify this Chat's selected account when stale credentials kept it out of the Run.

A settings link manages accounts and has no callback. A connection or reconnect
link can resume the task after sign-in. Web Chat requires --callback-prompt for this link.
With --limit 1, a single match without a prompt returns a command template. ${CALLBACK_PROMPT_GUIDANCE}

Examples
  okou connector search github --limit 1 --approval '{"title":"Review open issues"}' --callback-prompt "Check the open issues."
  okou connector search notion --json
`,
  )
  .action(
    withErrorHandler(
      async (
        keyword: string,
        options: {
          limit?: number;
          approval?: ApprovalPresentation;
          callbackPrompt?: string;
          json?: boolean;
        },
      ) => {
        const trimmed = keyword.trim();
        if (!trimmed) {
          throw new Error("Keyword cannot be empty.");
        }

        const runBound = isRunBoundConnectorContext();
        const [matches, origin, directory] = await Promise.all([
          searchDefinitions(trimmed, options.limit),
          getPlatformOrigin(),
          runBound ? null : listConnectedConnectors(),
        ]);
        if (!directory) {
          const targets = matches.results.map(({ connector }) => {
            return connectorDiscoveryTarget(connector);
          });
          const lookups = await resolveRunConnectorActionLookups(targets);
          const lookupsByTarget = new Map(
            targets.map((target, index) => {
              return [
                connectorAccountTargetKey(target),
                lookups[index]!,
              ] as const;
            }),
          );
          const runAccountForConnector = (
            connector: ConnectorDiscoveryDefinition,
          ): RunConnectorAccountLookup => {
            const lookup = lookupsByTarget.get(
              connectorAccountTargetKey(connectorDiscoveryTarget(connector)),
            );
            if (!lookup) {
              throw new Error("Missing run account lookup for connector");
            }
            return lookup;
          };
          await printSearchResults({
            matches,
            runAccount: runAccountForConnector,
            keyword: trimmed,
            limit: options.limit,
            json: options.json,
            jsonConnector: (connector) => {
              const target = connectorDiscoveryTarget(connector);
              const account = runAccountForConnector(connector);
              return {
                target,
                connectorType: connectorInspectionType(
                  target,
                  connector.kind === "custom"
                    ? connector.customConnector
                    : null,
                ),
                slug: connector.slug,
                label: connector.label,
                account,
                availableForRun:
                  account.state === "context-unavailable"
                    ? null
                    : account.state === "available" &&
                      account.metadata.connectionStatus === "connected",
              };
            },
            availabilityHeader: "AVAILABLE THIS RUN",
            renderAvailability: (connector) => {
              return renderRunAvailabilityCell(
                runAccountForConnector(connector),
              );
            },
            accountHeader: "ACCOUNT USED BY THIS RUN",
            renderAccount: (connector) => {
              return renderRunAccountCell(runAccountForConnector(connector));
            },
            connectionAction: (connector) => {
              return runConnectorSearchAction(
                connector,
                runAccountForConnector(connector),
              );
            },
            origin,
            callbackPrompt: options.callbackPrompt,
            approval: options.approval,
          });
          return;
        }

        await printSearchResults({
          matches,
          keyword: trimmed,
          limit: options.limit,
          json: options.json,
          jsonConnector: (connector) => {
            return connectorDiscoveryJson(connector, directory);
          },
          availabilityHeader: "SAVED ACCOUNTS",
          renderAvailability: (connector) => {
            return connectorHasSavedAccounts(connector, directory)
              ? "yes"
              : "no";
          },
          accountHeader: "ACCOUNT STATUS",
          renderAccount: (connector) => {
            return renderConnectorDiscoveryConnectedAsCell(
              connector,
              directory,
            );
          },
          connectionAction: (connector) => {
            return currentConnectorSearchAction(connector, directory);
          },
          origin,
          callbackPrompt: options.callbackPrompt,
          approval: options.approval,
        });
      },
    ),
  );
