import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import type { MailProvider } from "@okouai/api-contracts/contracts/mail";
import chalk from "chalk";
import { Command } from "commander";

import {
  inspectConnectorAccounts,
  listRunMcpConnectors,
} from "../../lib/api/domains/connectors";
import {
  handleUnavailableRunChatAccess,
  listRunConnectorAccounts,
} from "../../lib/api/domains/run-connector-accounts";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { getOkouChatThreadId, workspaceMcpOnly } from "../../lib/okou-env";
import {
  resolveRunConnectorAccountLookups,
  runConnectorAccountUnavailableMessage,
  type RunConnectorAccountLookup,
} from "../connector/run-account-context";
import {
  MAIL_CONNECTOR_SLUG_BY_PROVIDER,
  requireMailRunContext,
} from "./shared";

interface MailListRow {
  readonly provider: MailProvider;
  readonly connectorSlug: string;
  readonly connectionId: string | null;
  readonly sender: string | null;
  readonly status: "ready" | "reconnect" | "unavailable";
  readonly guidance?: string;
}

function printMailRows(rows: readonly MailListRow[], mcpOnly: boolean): void {
  const providerWidth = Math.max(
    "PROVIDER".length,
    ...rows.map((row) => {
      return row.provider.length;
    }),
  );
  const senderWidth = Math.max(
    "SENDER".length,
    ...rows.map((row) => {
      return (row.sender ?? "-").length;
    }),
  );
  console.log(
    chalk.dim(
      [
        "PROVIDER".padEnd(providerWidth),
        "SENDER".padEnd(senderWidth),
        "STATUS",
      ].join("  "),
    ),
  );
  const color = {
    ready: chalk.green,
    reconnect: chalk.yellow,
    unavailable: chalk.dim,
  };
  for (const row of rows) {
    console.log(
      [
        row.provider.padEnd(providerWidth),
        (row.sender ?? "-").padEnd(senderWidth),
        color[row.status](row.status),
      ].join("  "),
    );
  }
  console.log();
  for (const row of rows) {
    if (row.guidance) console.log(chalk.dim(`  ${row.guidance}`));
    if (
      row.connectorSlug === gmailMcp.connectorSlug &&
      row.status === "ready"
    ) {
      console.log(
        chalk.dim(
          `  Gmail uses ${row.connectorSlug} (connectionId ${row.connectionId}).`,
        ),
      );
    }
  }
  console.log(
    chalk.dim(
      mcpOnly
        ? "  Run: okou mail connect outlook when needed"
        : "  Run: okou mail connect gmail|outlook when needed",
    ),
  );
}

const gmailMcp = {
  provider: "gmail",
  connectorSlug: "google-gmail-mcp",
} as const;

function isGmailMcp(target: ConnectorAccountTarget): boolean {
  return (
    target.kind === "builtin" && target.connectorSlug === gmailMcp.connectorSlug
  );
}

function unavailableGmail(guidance: string): MailListRow {
  return {
    ...gmailMcp,
    sender: null,
    connectionId: null,
    status: "unavailable",
    guidance,
  };
}

async function gmailMcpRow(): Promise<MailListRow> {
  // The Run file can predate an account switch. Match the live Chat choice
  // to the exact route used by `okou mcp list` before reporting a sender.
  const chat = await listRunConnectorAccounts().catch(
    handleUnavailableRunChatAccess,
  );
  if (
    !chat ||
    chat.chatThreadId.toLowerCase() !==
      getOkouChatThreadId()?.trim().toLowerCase()
  ) {
    return unavailableGmail(
      "Cannot verify Gmail MCP access for this Chat. Run okou mail list in the current Chat.",
    );
  }
  const accounts = chat.accounts.filter(({ target }) => {
    return isGmailMcp(target);
  });
  const slug = gmailMcp.connectorSlug;
  if (!accounts.length) {
    return unavailableGmail(
      `Connect Gmail MCP with okou connector oauth start ${slug} --add`,
    );
  }
  const current = accounts.find((account) => {
    return account.isCurrent && account.enabled;
  });
  if (!current) {
    const inspect = `Check okou connector account list ${slug} --json.`;
    return unavailableGmail(
      accounts.some((account) => {
        return account.enabled;
      })
        ? `${inspect} Select an enabled account with okou connector account switch.`
        : `Gmail MCP is disabled in this Chat. ${inspect} Request owner approval with okou connector account switch-request.`,
    );
  }

  const { target, connectionId } = current;
  const [connectors, [account]] = await Promise.all([
    listRunMcpConnectors(),
    inspectConnectorAccounts([{ target, connectionId }]),
  ]);
  const route = connectors.find((item) => {
    return (
      isGmailMcp(item.target) &&
      item.slug === slug &&
      item.connectionId === connectionId
    );
  });
  if (
    account?.kind !== "available" ||
    !isGmailMcp(account.target) ||
    account.connectionId !== connectionId
  ) {
    return unavailableGmail(
      `Cannot verify the selected mailbox. Check okou connector account list ${slug} --json.`,
    );
  }
  if (
    account.connectionStatus === "reconnect-required" ||
    route?.connectionStatus === "reconnect-required"
  ) {
    return {
      ...gmailMcp,
      connectionId,
      sender: account.externalEmail,
      status: "reconnect",
      guidance: `Reconnect Gmail MCP with okou connector oauth start ${slug} --reconnect ${connectionId}`,
    };
  }
  if (!route?.runtimeAvailable) {
    return unavailableGmail(
      `No usable Gmail MCP sender matches this Chat. Compare okou connector account list ${slug} --json with okou mcp list --json before retrying.`,
    );
  }
  if (!account.externalEmail?.trim()) {
    return unavailableGmail(
      `The selected mailbox has no sender address. Check okou connector account list ${slug} --json.`,
    );
  }
  return {
    ...gmailMcp,
    connectionId,
    sender: account.externalEmail,
    status: "ready",
  };
}

function runMailRow(
  provider: MailProvider,
  account: RunConnectorAccountLookup,
): MailListRow {
  const connectorSlug = MAIL_CONNECTOR_SLUG_BY_PROVIDER[provider];
  if (account.state !== "available") {
    return {
      provider,
      connectorSlug,
      connectionId: null,
      sender: null,
      status: "unavailable",
      guidance:
        account.state === "context-unavailable"
          ? runConnectorAccountUnavailableMessage(account.reason)
          : undefined,
    };
  }
  return {
    provider,
    connectorSlug,
    connectionId: account.connectionId,
    sender: account.metadata.externalEmail,
    status:
      account.metadata.connectionStatus === "connected" ? "ready" : "reconnect",
  };
}

async function printRunMailList(json: boolean): Promise<void> {
  const mcpOnly = workspaceMcpOnly();
  const providers: MailProvider[] = mcpOnly
    ? ["outlook"]
    : ["gmail", "outlook"];
  const [accounts, gmail] = await Promise.all([
    resolveRunConnectorAccountLookups(
      providers.map((provider) => {
        return {
          kind: "builtin",
          connectorSlug: MAIL_CONNECTOR_SLUG_BY_PROVIDER[provider],
        };
      }),
    ),
    mcpOnly ? gmailMcpRow() : undefined,
  ]);
  if (!mcpOnly && !json && accounts[0]?.state === "context-unavailable") {
    console.log(runConnectorAccountUnavailableMessage(accounts[0].reason));
    return;
  }
  const rows = providers.map((provider, index) => {
    return runMailRow(provider, accounts[index]!);
  });
  if (gmail) rows.unshift(gmail);
  if (json) {
    console.log(JSON.stringify({ providers: rows }));
    return;
  }
  printMailRows(rows, mcpOnly);
}

export const listCommand = new Command()
  .name("list")
  .alias("ls")
  .description("List Gmail and Outlook Mail availability for the current Run")
  .option("--json", "Print sender, status and exact connection ID as JSON")
  .action(
    withErrorHandler(async (options: { json?: boolean }) => {
      requireMailRunContext();
      await printRunMailList(options.json ?? false);
    }),
  );
