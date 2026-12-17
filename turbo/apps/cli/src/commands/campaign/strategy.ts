import {
  createCampaignEmailStrategyInputSchema,
  updateCampaignEmailStrategyInputSchema,
} from "@okouai/api-contracts/contracts/campaign";
import { Command } from "commander";

import {
  createCampaignEmailStrategy,
  getCampaignEmailStrategy,
  updateCampaignEmailStrategy,
} from "../../lib/api/domains/campaign";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { readJsonInput } from "./shared";

interface JsonInputOptions {
  readonly file?: string;
  readonly stdin?: boolean;
  readonly json?: boolean;
}

const createStrategyCommand = new Command()
  .name("create")
  .description(
    "Create an outreach email strategy (auto-binds default Gmail/Outlook sender if omitted)",
  )
  .option("--file <path>", "Read JSON strategy definition from file")
  .option("--stdin", "Read JSON strategy definition from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (opts: JsonInputOptions) => {
      const raw = await readJsonInput(opts);
      const payload = createCampaignEmailStrategyInputSchema.parse(raw);
      const result = await createCampaignEmailStrategy(payload);
      if (opts.json) {
        console.log(JSON.stringify(result, null, 2));
        return;
      }
      console.log(
        `Created email strategy (${result.strategyId}).\n\n${result.strategyUrl}`,
      );
    }),
  );

const getStrategyCommand = new Command()
  .name("get")
  .description(
    "Read an outreach email strategy and its resolved sender account",
  )
  .argument("<strategyId>", "Email strategy UUID")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(
      async (strategyId: string, opts: { readonly json?: boolean }) => {
        const result = await getCampaignEmailStrategy(strategyId);
        console.log(
          JSON.stringify(opts.json ? result : result.emailStrategy, null, 2),
        );
      },
    ),
  );

const updateStrategyCommand = new Command()
  .name("update")
  .description("Update active strategy, follow-up days, sender, or templates")
  .argument("<strategyId>", "Email strategy UUID")
  .option("--file <path>", "Read JSON patch from file")
  .option("--stdin", "Read JSON patch from stdin")
  .option("--json", "Output full response as JSON")
  .action(
    withErrorHandler(async (strategyId: string, opts: JsonInputOptions) => {
      const raw = await readJsonInput(opts);
      const payload = updateCampaignEmailStrategyInputSchema.parse(raw);
      const result = await updateCampaignEmailStrategy(strategyId, payload);
      console.log(
        JSON.stringify(opts.json ? result : result.emailStrategy, null, 2),
      );
    }),
  );

export const campaignStrategyCommand = new Command()
  .name("strategy")
  .description("Create, inspect, and update campaign email strategies")
  .addCommand(createStrategyCommand)
  .addCommand(getStrategyCommand)
  .addCommand(updateStrategyCommand);
