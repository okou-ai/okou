import {
  isV2ModelConfigurable,
  v2ModelSupportsTier,
  type V2ModelItem,
  type V2ModelPreference,
} from "@okouai/api-contracts/contracts/models";
import {
  isAutoSelectedModel,
  sameSelectedModel,
} from "@okouai/core/auto-run-model";
import chalk from "chalk";
import { Command } from "commander";
import { listV2Models, selectRunModel } from "../../lib/api/domains/run-models";
import { decodeSandboxTokenPayload } from "../../lib/api/sandbox-token";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  formatModelSelectionArgument,
  parseModelSelectionArgument,
} from "../../lib/domain/model-catalog-display";
import {
  formatModelEfforts,
  formatModelProviderRoute,
  formatRunModelStatus,
} from "../../lib/domain/run-model-display";

const chatModelHint =
  "Use okou chat model <model> for the current chat. Add --thread <id> if there is no current chat. Pass auto for Okou.";
const runModelHint = `Runs cannot change the default for new chats. The user can set it in Settings > Chat > Default model.\n${chatModelHint}`;

function modelSelectionHint(): string {
  return decodeSandboxTokenPayload()
    ? runModelHint
    : `Use okou model select <model> to set the default for new chats.\n${chatModelHint}`;
}

const listCommand = new Command()
  .name("list")
  .alias("ls")
  .description("List Okou and your connected personal subscription models")
  .action(
    withErrorHandler(async () => {
      const { models } = await listV2Models();
      console.log(chalk.bold("Available Models:"));
      for (const model of models) {
        console.log(
          `  - ${model.name} (${formatModelSelectionArgument(model.id)})${isAutoSelectedModel(model.id) ? " (default)" : ""}`,
        );
        console.log(`    provider: ${formatModelProviderRoute(model)}`);
        console.log(`    efforts: ${formatModelEfforts(model)}`);
        if (model.tiers?.length) {
          console.log(`    tiers: ${model.tiers.join(", ")}`);
        }
        const status = formatRunModelStatus(model);
        if (status) console.log(chalk.yellow(`    status: ${status}`));
      }
      console.log(chalk.dim(modelSelectionHint()));
    }),
  );

interface SelectOptions {
  readonly priority?: boolean;
}

/**
 * Without an explicit flag, keep the saved tier when it still applies: the
 * same model echoes it unchanged, and another subscription model keeps
 * priority only when its subscription offers it.
 */
function resolveServiceTier(
  selected: V2ModelItem,
  stored: V2ModelPreference,
  priority: boolean | undefined,
): "priority" | null {
  if (isAutoSelectedModel(selected.id)) {
    if (priority === true) {
      throw new Error("Fast mode is unavailable for Okou");
    }
    return null;
  }
  if (priority !== undefined) {
    if (priority && !v2ModelSupportsTier(selected, "priority")) {
      throw new Error(`Fast mode is unavailable for ${selected.name}`);
    }
    return priority ? "priority" : null;
  }
  if (stored.serviceTier === null || stored.selectedModel === selected.id) {
    return stored.serviceTier === "priority" ? "priority" : null;
  }
  return stored.serviceTier === "priority" &&
    v2ModelSupportsTier(selected, "priority")
    ? "priority"
    : null;
}

const selectCommand = new Command()
  .name("select")
  .argument(
    "<model>",
    "auto for Okou, or a connected personal subscription model id",
  )
  .description("Set the default model for new chats with a personal CLI token")
  .option("--priority", "Enable priority (Fast) for new chats on this model")
  .option(
    "--no-priority",
    "Use standard priority instead of your saved preference",
  )
  .action(
    withErrorHandler(async (argument: string, options: SelectOptions) => {
      if (decodeSandboxTokenPayload()) {
        throw new Error(runModelHint);
      }
      const model = parseModelSelectionArgument(argument);
      const { models, preference } = await listV2Models();
      const selected = models.find((candidate) => {
        return sameSelectedModel(candidate.id, model);
      });
      if (!selected || !isV2ModelConfigurable(selected)) {
        throw new Error(
          `Model is unavailable: ${argument}. Run okou model ls and connect or reconnect your subscription in Settings > Models.`,
        );
      }
      const serviceTier = resolveServiceTier(
        selected,
        preference,
        options.priority,
      );
      const result = await selectRunModel(model, serviceTier);
      const label = result.selectedModel ?? selected.name;
      console.log(chalk.green(`✓ Default model selected: ${label}`));
      if (result.serviceTier !== null) {
        console.log(chalk.dim(`  Service tier: ${result.serviceTier}`));
      }
    }),
  );

export const switchCommand = new Command()
  .name("switch")
  .description("Show how to switch models in the current environment")
  .action(() => {
    console.log(modelSelectionHint());
  });

export const modelCommand = new Command()
  .name("model")
  .description("List and select Okou or personal subscription models")
  .addCommand(listCommand)
  .addCommand(selectCommand)
  .addCommand(switchCommand);
