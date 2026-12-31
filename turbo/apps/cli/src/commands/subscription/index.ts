import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { approvalOption } from "../../lib/approval";
import { requestChatAction } from "../../lib/api/domains/chat-actions";
import { Command, InvalidArgumentError } from "commander";
import { uuid } from "zod";
import {
  getModelProviderPresentationLabel,
  type ModelProviderResponse,
} from "@okouai/api-contracts/contracts/model-providers";

import {
  getSubscription,
  listSubscriptions,
  switchSubscription,
} from "../../lib/api/domains/subscriptions";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { printLinkInstruction } from "../shared/action-link-instruction";

const SWITCH_EFFECT =
  "This changes the default subscription for this provider in the current organization. It applies to subsequent runs that do not explicitly pin an account; running runs keep their captured subscription. The model and other providers are unchanged.";

const SUBSCRIPTION_LABEL_OVERRIDES: Partial<
  Record<ModelProviderResponse["type"], string>
> = {
  "codex-oauth-token": "Codex",
  "claude-code-oauth-token": "Claude Code",
};

function subscriptionId(value: string): string {
  const result = uuid().safeParse(value);
  if (!result.success) {
    throw new InvalidArgumentError(
      "Use an exact subscription ID from `okou subscription list`.",
    );
  }
  return result.data;
}

function summary(account: ModelProviderResponse) {
  return {
    id: account.id,
    provider: account.type,
    active: account.isActive ?? false,
    email: account.accountEmail ?? null,
    workspace: account.workspaceName ?? null,
    plan: account.planType ?? null,
    needsReconnect: account.needsReconnect,
    usage: account.subscriptionUsage ?? null,
    usageCachedAt: account.subscriptionUsageCachedAt ?? null,
    nextResetAt: account.subscriptionNextResetAt ?? null,
    resetSupported: account.subscriptionResetSupported ?? false,
    resetCredits: account.subscriptionResetCredits ?? null,
    resetCreditsNextExpiresAt:
      account.subscriptionResetCreditsNextExpiresAt ?? null,
  };
}

function printWindow(
  label: string,
  window:
    | NonNullable<ModelProviderResponse["subscriptionUsage"]>["fiveHour"]
    | undefined,
) {
  const used =
    window?.usedPercent === null || window?.usedPercent === undefined
      ? "unknown"
      : `${window.usedPercent}%`;
  const remaining =
    window?.remainingPercent === null || window?.remainingPercent === undefined
      ? "unknown"
      : `${window.remainingPercent}%`;
  console.log(
    `  ${label}: used ${used}, remaining ${remaining}; reset ${window?.resetAt ?? "unknown"}`,
  );
}

function printSubscription(account: ModelProviderResponse) {
  const provider =
    SUBSCRIPTION_LABEL_OVERRIDES[account.type] ??
    getModelProviderPresentationLabel(account.type);
  console.log(
    `${account.id} — ${provider}${account.isActive ? " (active)" : ""}`,
  );
  console.log(
    `  account: ${account.accountEmail ?? "unknown"}; workspace: ${account.workspaceName ?? "unknown"}; plan: ${account.planType ?? "unknown"}`,
  );
  if (account.subscriptionUsageCachedAt) {
    console.log(`  Usage updated at ${account.subscriptionUsageCachedAt}`);
  }
  printWindow("5-hour", account.subscriptionUsage?.fiveHour);
  printWindow("Weekly", account.subscriptionUsage?.weekly);
  for (const window of account.subscriptionUsage?.modelWindows ?? []) {
    printWindow(`${window.label} (weekly)`, window);
  }
  if (account.subscriptionNextResetAt) {
    console.log(`  Next reset: ${account.subscriptionNextResetAt}`);
  }
  console.log(
    `  Reset supported: ${account.subscriptionResetSupported === true ? "yes" : "no"}; remaining reset credits: ${account.subscriptionResetCredits ?? "unknown"}`,
  );
  if (account.subscriptionResetCreditsNextExpiresAt) {
    console.log(
      `  Reset credits next expire: ${account.subscriptionResetCreditsNextExpiresAt}`,
    );
  }
  if (account.needsReconnect) {
    console.log("  Reconnect this subscription in Settings > Models.");
  }
}

const listCommand = new Command("list")
  .alias("ls")
  .description(
    "List your connected Claude Code, Codex, and Google AI subscriptions and last observed usage",
  )
  .option("--json", "Output structured JSON")
  .action(
    withErrorHandler(async (options: { json?: boolean }) => {
      const subscriptions = await listSubscriptions();
      const counts = {
        total: subscriptions.length,
        claudeCode: subscriptions.filter((account) => {
          return account.type === "claude-code-oauth-token";
        }).length,
        codex: subscriptions.filter((account) => {
          return account.type === "codex-oauth-token";
        }).length,
        antigravity: subscriptions.filter((account) => {
          return account.type === "antigravity";
        }).length,
      };
      if (options.json) {
        console.log(
          JSON.stringify(
            { counts, subscriptions: subscriptions.map(summary) },
            null,
            2,
          ),
        );
        return;
      }
      console.log(
        `Subscriptions: ${counts.total} (${counts.claudeCode} Claude Code, ${counts.codex} Codex, ${counts.antigravity} Google AI)`,
      );
      for (const account of subscriptions) {
        printSubscription(account);
      }
      console.log(
        subscriptions.length
          ? "Use `okou subscription show <id>`, `reset-link <id>`, or `switch <id>`."
          : "Connect a subscription in Settings > Models.",
      );
    }),
  );

const showCommand = new Command("show")
  .description("Read one personal subscription and its last observed usage")
  .argument("<subscription-id>", "Exact subscription ID", subscriptionId)
  .option("--json", "Output structured JSON")
  .action(
    withErrorHandler(async (id: string, options: { json?: boolean }) => {
      const account = await getSubscription(id);
      if (options.json) {
        console.log(JSON.stringify(summary(account), null, 2));
      } else {
        printSubscription(account);
      }
    }),
  );

const resetLinkCommand = new Command("reset-link")
  .addOption(approvalOption("subscription.reset"))
  .description(
    "Create a user-confirmed Codex Reset Card link; does not reset usage",
  )
  .argument("<subscription-id>", "Exact subscription ID", subscriptionId)
  .option("--json", "Output structured JSON")
  .action(
    withErrorHandler(
      async (
        id: string,
        options: {
          approval?: ApprovalPresentation;
          json?: boolean;
        },
      ) => {
        const account = await getSubscription(id);
        if (
          account.type !== "codex-oauth-token" ||
          account.subscriptionResetSupported !== true
        ) {
          throw new Error(
            "Manual reset is unavailable for this subscription. Use `okou subscription show` to check its natural reset time.",
          );
        }
        const url = await requestChatAction(
          {
            actionType: "subscription.reset",
            arguments: { accountId: id },
          },
          undefined,
          options.approval,
        );
        if (options.json) {
          console.log(
            JSON.stringify(
              {
                subscriptionId: id,
                url: url,
                requiresUserConfirmation: true,
              },
              null,
              2,
            ),
          );
        } else {
          console.log(url);
          printLinkInstruction({
            endTurn: true,
            note: "The link opens a review. A reset uses one credit only after the user confirms.",
          });
        }
      },
    ),
  );

const switchCommand = new Command("switch")
  .description(
    "Switch the default subscription for this provider for subsequent runs",
  )
  .argument("<subscription-id>", "Exact subscription ID", subscriptionId)
  .option("--json", "Output structured JSON")
  .action(
    withErrorHandler(async (id: string, options: { json?: boolean }) => {
      const account = await switchSubscription(id);
      if (options.json) {
        console.log(
          JSON.stringify(
            { subscription: summary(account), effect: SWITCH_EFFECT },
            null,
            2,
          ),
        );
      } else {
        console.log(
          `Active subscription: ${account.id} (${account.accountEmail ?? account.type})`,
        );
        console.log(SWITCH_EFFECT);
      }
    }),
  );

export const subscriptionCommand = new Command("subscription")
  .description(
    "Inspect and switch personal subscriptions; create user-confirmed reset links",
  )
  .addCommand(listCommand)
  .addCommand(showCommand)
  .addCommand(resetLinkCommand)
  .addCommand(switchCommand);
