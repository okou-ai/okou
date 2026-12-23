import { Command, InvalidArgumentError } from "commander";
import chalk from "chalk";

import { withErrorHandler } from "../lib/command/with-error-handler";
import { getPlatformOrigin } from "../lib/platform-url";
import {
  planUpgradeUrl,
  presentationPlanUpgradeUrl,
} from "./shared/billing-links";
import { printLinkInstruction } from "./shared/action-link-instruction";

type UpgradePlan = "pro";

function parseUpgradePlan(value: string): UpgradePlan {
  if (value !== "pro") {
    throw new InvalidArgumentError("plan must be pro");
  }
  return value;
}

export const upgradeCommand = new Command()
  .name("upgrade")
  .description("Create a link to compare and upgrade workspace plans")
  .argument("[plan]", "Plan to upgrade to: pro", parseUpgradePlan, "pro")
  .option(
    "--presentation-limit",
    "Create an inline upgrade link for a presentation over the free limit",
  )
  .addHelpText(
    "after",
    `
Examples:
  Upgrade to Pro:  okou upgrade pro

Output:
  Prints a platform link that chat can render as an upgrade card`,
  )
  .action(
    withErrorHandler(
      async (plan: UpgradePlan, options: { presentationLimit?: boolean }) => {
        const platformOrigin = await getPlatformOrigin();
        console.log(chalk.bold(`Upgrade to ${plan === "pro" ? "Pro" : plan}:`));
        console.log(
          options.presentationLimit
            ? presentationPlanUpgradeUrl(platformOrigin)
            : planUpgradeUrl(platformOrigin),
        );
        printLinkInstruction(
          options.presentationLimit
            ? {
                note: "Use the URL as an inline Markdown link in the user's language. Ask in plain text whether to make the shorter version.",
              }
            : undefined,
        );
      },
    ),
  );
