import { Command } from "commander";
import chalk from "chalk";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { searchChat } from "../../lib/api/domains/chat";
import type {
  ChatSearchMessage,
  ChatSearchResponse,
} from "@okouai/api-contracts/contracts/chat-threads";
import { formatIsoTimestamp } from "../../lib/utils/time-format";
import { parseSearchQuery } from "../../lib/utils/search-query";

const SUPPORTED_SOURCES = ["agent-session", "chat", "slack"] as const;
type Source = (typeof SUPPORTED_SOURCES)[number];

export const SEARCH_EXPLAINER = `
Available sources:
  agent-session  prints local Claude Code, Codex, Antigravity, and Grok session-file locations for direct inspection
  chat           user/assistant text messages from web chat (up to 25 newest matches)
  slack          returns a recipe for calling the Slack API directly; requires the Slack connector

Usage: okou search <query> --source <agent-session|chat|slack> [flags]
Run 'okou search --help' for all flags.`;

function buildAgentSessionGuidance(query: string): string {
  return `Local agent session-file locations in this sandbox (not searched automatically):

  Claude Code: /home/user/.claude/projects/-home-user-workspace/
  Codex:       /home/user/.codex/sessions/
  Grok:        /home/user/.grok/okou-session.jsonl
  Antigravity:
    Persisted SQLite conversation DB (protobuf-backed):
      /home/user/.gemini/antigravity-cli/conversations/<session-id>.db
    Same-sandbox readable JSONL transcript:
      /home/user/.gemini/antigravity-cli/brain/<session-id>/.system_generated/logs/transcript.jsonl

A single thread may use Claude Code, Codex, Antigravity, and Grok across turns.
Only session files present in or restored to this sandbox exist locally; remote history is not fetched here.
Inspect any locally available session files directly for: ${query}`;
}

export function buildSlackRecipe(query: string): string {
  const encoded = encodeURIComponent(query);
  return `The \`slack\` source does not call Slack from this CLI. Run the
following inside an agent sandbox that has $SLACK_TOKEN available:

  curl -H "Authorization: Bearer $SLACK_TOKEN" \\
    "https://slack.com/api/search.messages?query=${encoded}"

If you don't have $SLACK_TOKEN, check the connector status:
  okou connector status slack

To verify the token and network policy end-to-end:
  okou connector check --env-name SLACK_TOKEN

Slack API docs: https://api.slack.com/methods/search.messages

Add time filters directly to the Slack search query.`;
}

interface SearchOptions {
  source: string[];
}

function collectSource(value: string, previous: string[]): string[] {
  return [...previous, value];
}

function formatTimestamp(iso: string): string {
  return formatIsoTimestamp(iso);
}

function renderChatMessage(msg: ChatSearchMessage): void {
  const header = `${chalk.yellow("▸")} ${chalk.dim(msg.role)} ${chalk.dim(formatTimestamp(msg.createdAt))}`;
  console.log(header);
  console.log(msg.content);
}

function renderChatResults(response: ChatSearchResponse): void {
  let isFirst = true;
  for (const result of response.results) {
    if (!isFirst) console.log();
    isFirst = false;

    console.log(chalk.bold(`── Thread ${result.chatThreadId} ──────────`));
    renderChatMessage(result.matchedMessage);
  }
}

async function runChatSource(query: string): Promise<void> {
  const response = await searchChat({ keyword: query });

  if (response.results.length === 0) {
    console.log(chalk.dim("No matches found"));
    console.log(chalk.dim("  Try a different keyword"));
    return;
  }

  renderChatResults(response);
}

async function runSlackSource(
  query: string,
  _options: SearchOptions,
): Promise<void> {
  console.log(buildSlackRecipe(query));
}

async function runAgentSessionSource(
  query: string,
  _options: SearchOptions,
): Promise<void> {
  console.log(buildAgentSessionGuidance(query));
}

export const searchCommand = new Command()
  .name("search")
  .description("Search chat or locate sources for direct analysis")
  .argument("<query>", "Search query")
  .option(
    "--source <type>",
    "Source to search: agent-session | chat | slack (pass once)",
    collectSource,
    [] as string[],
  )
  .addHelpText("after", SEARCH_EXPLAINER)
  .action(
    withErrorHandler(async (query: string, options: SearchOptions) => {
      const searchQuery = parseSearchQuery(query, "Query");
      const sources = options.source;

      if (sources.length === 0) {
        console.log(SEARCH_EXPLAINER);
        return;
      }

      if (sources.length > 1) {
        throw new Error("Only one --source is allowed.");
      }

      const source = sources[0]!;
      if (!SUPPORTED_SOURCES.includes(source as Source)) {
        throw new Error(
          `Unknown --source "${source}". Expected one of: ${SUPPORTED_SOURCES.join(", ")}`,
        );
      }

      switch (source as Source) {
        case "agent-session":
          await runAgentSessionSource(searchQuery, options);
          return;
        case "chat":
          await runChatSource(searchQuery);
          return;
        case "slack":
          await runSlackSource(searchQuery, options);
          return;
      }
    }),
  );
