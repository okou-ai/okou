import { Command } from "commander";
import chalk from "chalk";
import { connectorAccountTargetKey } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  searchConnectors,
  onDemandConnectorSkillsEnabled,
  listConnectorCatalog,
  listCustomConnectors,
  listConnectedConnectors,
} from "../../lib/api/domains/connectors";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { getPlatformOrigin } from "../../lib/platform-url";
import { padEndAnsi, stripAnsi } from "./connected-as";
import {
  connectorHasSavedAccounts,
  connectorDiscoveryItems,
  connectorDiscoveryJson,
  connectorDiscoveryTarget,
  renderConnectorDiscoveryConnectedAsCell,
  type ConnectorDiscoveryDefinition,
} from "./discovery";
import { CONNECTOR_SEARCH_LIMIT } from "@okouai/api-contracts/contracts/connectors";
import { searchConnectorCatalog } from "./public-catalog";
import { customConnectorIdFromSelector } from "./custom-connector-guidance";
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
  readonly results: readonly {
    readonly connector: ConnectorDiscoveryDefinition;
    readonly score: number;
    readonly skillCommand?: string;
  }[];
}

async function searchDefinitions(
  keyword: string,
  limit: number | undefined,
): Promise<SearchMatches> {
  const customId = customConnectorIdFromSelector(keyword);
  if (!(await onDemandConnectorSkillsEnabled())) {
    const [{ connectors }, custom] = await Promise.all([
      listConnectorCatalog(),
      listCustomConnectors(),
    ]);
    const items = connectorDiscoveryItems(connectors, custom);
    if (customId !== undefined) {
      const connector = items.find((item) => {
        return (
          item.kind === "custom" &&
          item.customConnector.id.toLowerCase() === customId.toLowerCase()
        );
      });
      return {
        results: connector ? [{ connector, score: 100 }] : [],
        total: connector ? 1 : 0,
      };
    }
    const definitions = items.map((item) => {
      return item.kind === "catalog"
        ? { ...item.catalogConnector, ...item }
        : {
            ...item,
            description: "",
            category: "custom",
            tags: [],
            generation: [],
            authMethods: [],
          };
    });
    return searchConnectorCatalog(
      definitions,
      keyword,
      limit ?? definitions.length,
    );
  }
  if (limit !== undefined && limit > CONNECTOR_SEARCH_LIMIT) {
    throw new Error(`--limit cannot exceed ${CONNECTOR_SEARCH_LIMIT}.`);
  }
  const { connectors, total } = await searchConnectors(keyword, limit);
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
      return {
        connector,
        score,
        skillCommand: skillAvailable
          ? `okou connector skill ${slug}`
          : undefined,
      };
    },
  );
  return { results, total };
}

function printSearchResults(args: {
  readonly matches: SearchMatches;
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
  readonly runBound: boolean;
  readonly callbackPrompt: string | undefined;
}): void {
  const { results, total } = args.matches;

  if (args.callbackPrompt !== undefined && results.length !== 1) {
    throw new Error(
      "--callback-prompt requires a single connector match. Narrow the search to the intended connector with --limit 1.",
    );
  }

  if (args.json) {
    const actions = results.flatMap((result) => {
      const action = args.connectionAction(result.connector);
      return action ? [action] : [];
    });
    console.log(
      JSON.stringify(
        {
          context: args.runBound ? "run" : "current",
          query: { keyword: args.keyword, limit: args.limit ?? null },
          total,
          exactMatch:
            results.length > 0 && results[0]!.score >= EXACT_MATCH_THRESHOLD,
          connectors: results.map((result) => {
            return {
              ...args.jsonConnector(result.connector),
              score: result.score,
              skillCommand: result.skillCommand,
            };
          }),
          actions: connectorSearchActionLinks({
            actions,
            origin: args.origin,
            callbackPrompt: args.callbackPrompt,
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
    return args.renderAvailability(result.connector);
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

  const skills = results.flatMap(({ skillCommand }) => {
    return skillCommand ? [skillCommand] : [];
  });
  if (skills.length > 0) {
    console.log(
      "Before using a connector, run its command and read the returned SKILL.md:",
    );
    for (const command of skills) console.log(`  ${command}`);
  }

  printConnectorSearchGuidance({
    actions: results.flatMap((result) => {
      const action = args.connectionAction(result.connector);
      return action ? [action] : [];
    }),
    origin: args.origin,
    runBound: args.runBound,
    callbackPrompt: args.callbackPrompt,
  });
}

export const searchCommand = new Command()
  .name("search")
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

Web Chat requires --callback-prompt for a connection or reconnect link.
Choose one match with --limit 1. Without a prompt, use the returned command template. ${CALLBACK_PROMPT_GUIDANCE}

Examples
  okou connector search github --limit 1
  okou connector search notion --json
`,
  )
  .action(
    withErrorHandler(
      async (
        keyword: string,
        options: {
          limit?: number;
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
          printSearchResults({
            matches,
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
            runBound: true,
            callbackPrompt: options.callbackPrompt,
          });
          return;
        }

        printSearchResults({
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
          runBound: false,
          callbackPrompt: options.callbackPrompt,
        });
      },
    ),
  );
