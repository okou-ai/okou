import type { ChatThreadMetadata } from "@okouai/api-contracts/contracts/chat-threads";
import {
  isV2ModelAvailable,
  type V2ModelItem,
  type V2ModelsResponse,
} from "@okouai/api-contracts/contracts/models";
import {
  isAutoSelectedModel,
  sameSelectedModel,
} from "@okouai/core/auto-run-model";
import chalk from "chalk";
import { Command } from "commander";
import {
  getChatThread,
  updateChatThreadModelSelection,
} from "../../lib/api/domains/chat";
import { listV2Models } from "../../lib/api/domains/run-models";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  formatModelSelection,
  formatModelSelectionArgument,
  formatThreadModel,
  parseModelSelectionArgument,
} from "../../lib/domain/model-catalog-display";
import {
  formatModelChoice,
  formatRunModelStatus,
} from "../../lib/domain/run-model-display";
import { getOkouChatThreadId } from "../../lib/okou-env";
import { isUuid } from "../../lib/utils/uuid";
import { parseChatEffort } from "./shared";

interface ModelOptions {
  readonly help?: boolean;
  readonly thread?: string;
  readonly effort?: string;
}

function getCurrentChatThreadId(): string | undefined {
  return getOkouChatThreadId()?.trim() || undefined;
}

function printUsageError(message: string, hint: string): never {
  console.error(chalk.red(`✗ ${message}`));
  console.error(chalk.dim(`  ${hint}`));
  process.exit(1);
}

function printSwitchableModels({ models, preference }: V2ModelsResponse): void {
  const switchable = models.filter(isV2ModelAvailable);
  if (switchable.length === 0) {
    console.log(chalk.dim("No switchable models are available for this user"));
    return;
  }

  for (const model of switchable) {
    console.log(formatModelChoice(model, preference.selectedModel));
  }
}

function printCurrentModel(
  thread: ChatThreadMetadata,
  models: readonly V2ModelItem[],
): void {
  console.log(chalk.green("✓ Chat thread loaded"));
  console.log(chalk.dim(`  Thread: ${thread.id}`));
  console.log(chalk.dim(`  Title:  ${thread.title ?? "(untitled)"}`));
  console.log(
    chalk.dim(
      `  Model:  ${formatThreadModel(models, thread.selectedModel, thread.modelSettings)}`,
    ),
  );
}

async function printModelHelp(command: Command): Promise<void> {
  const catalog = await listV2Models();
  console.log(command.helpInformation().trimEnd());
  console.log();
  console.log(
    "This sets a thread preference. A changed preference does not confirm that an in-flight run switched models. For provider defaults see okou subscription --help.",
  );
  console.log(chalk.bold("Switchable models:"));
  printSwitchableModels(catalog);
  console.log();
  console.log(
    "Effort levels depend on the model; Claude uses extra where Codex uses xhigh.",
  );
  console.log("Use the model id in parentheses, or auto for Okou:");
  console.log(
    chalk.cyan(
      "  okou chat model [--thread <thread-id>] <model> [--effort <level>]",
    ),
  );
  console.log(
    chalk.cyan("  okou chat model [--thread <thread-id>] --effort <level>"),
  );
}

async function printCurrentModelAndChoices(threadId: string): Promise<void> {
  const [thread, catalog] = await Promise.all([
    getChatThread({ threadId }),
    listV2Models(),
  ]);

  printCurrentModel(thread, catalog.models);
  console.log();
  console.log(chalk.bold("Switchable models:"));
  printSwitchableModels(catalog);
  console.log();
  console.log("Switch models:");
  console.log(chalk.cyan(`  okou chat model --thread ${threadId} <model>`));
}

async function switchModel(
  threadId: string,
  model: string | null,
  effort?: string,
): Promise<void> {
  const { models } = await listV2Models();
  const runModel = models.find((candidate) => {
    return sameSelectedModel(candidate.id, model);
  });

  const argument = formatModelSelectionArgument(model);
  if (!runModel) {
    printUsageError(
      `Unknown model: ${argument}`,
      "Run: okou chat model --help",
    );
  }

  if (!isV2ModelAvailable(runModel)) {
    const status = formatRunModelStatus(runModel);
    const reason = status ? ` (${status})` : "";
    printUsageError(
      `Model is not switchable: ${argument}${reason}`,
      "Run: okou chat model --help",
    );
  }

  const reasoningEffort =
    effort === undefined
      ? undefined
      : parseChatEffort(effort, { models, model });
  await updateChatThreadModelSelection({
    threadId,
    model,
    ...(reasoningEffort === undefined ? {} : { reasoningEffort }),
  });

  console.log(chalk.green("✓ Chat model updated"));
  console.log(chalk.dim(`  Thread: ${threadId}`));
  console.log(
    chalk.dim(
      `  Model:  ${formatModelSelection(models, model)}${reasoningEffort ? ` · effort ${reasoningEffort}` : ""}`,
    ),
  );
}

async function updateCurrentEffort(
  threadId: string,
  effort: string,
): Promise<void> {
  const [thread, { models }] = await Promise.all([
    getChatThread({ threadId }),
    listV2Models(),
  ]);
  const model =
    thread.selectedModel === null || isAutoSelectedModel(thread.selectedModel)
      ? null
      : thread.selectedModel;
  const reasoningEffort = parseChatEffort(effort, { models, model });
  await updateChatThreadModelSelection({
    threadId,
    model,
    reasoningEffort,
  });
  console.log(chalk.green("✓ Chat model updated"));
  console.log(chalk.dim(`  Thread: ${threadId}`));
  console.log(
    chalk.dim(
      `  Model:  ${formatModelSelection(models, model)} · effort ${reasoningEffort}`,
    ),
  );
}

export const modelCommand = new Command()
  .name("model")
  .description("Show or switch the current web chat thread model")
  .argument("[model]", "Model id to use for this chat thread, or auto for Okou")
  .helpOption(false)
  .option("--thread <id>", "Chat thread ID (defaults to OKOU_CHAT_THREAD_ID)")
  .option("--effort <level>", "Set reasoning effort for the selected model")
  .option("-h, --help", "Show help with switchable models")
  .addHelpText(
    "after",
    `
Examples:
  Show this chat model:     okou chat model
  Show another chat model:  okou chat model --thread <thread-id>
  Switch this model:        okou chat model claude-sonnet-5
  Switch to Okou:           okou chat model auto
  Switch another model:     okou chat model --thread <thread-id> claude-sonnet-5
  Switch with effort:       okou chat model claude-opus-5-5 --effort extra
  Change only effort:      okou chat model --effort max

Notes:
  - Defaults --thread to OKOU_CHAT_THREAD_ID
  - Effort levels depend on the model; Claude uses extra where Codex uses xhigh
  - Authenticates via OKOU_TOKEN`,
  )
  .action(
    withErrorHandler(
      async (model: string | undefined, options: ModelOptions) => {
        if (options.help) {
          await printModelHelp(modelCommand);
          return;
        }

        const threadId = options.thread?.trim() || getCurrentChatThreadId();
        if (!threadId) {
          printUsageError(
            "OKOU_CHAT_THREAD_ID is not set",
            "Pass --thread <thread-id> or run inside a web chat thread.",
          );
        }
        if (!isUuid(threadId)) {
          printUsageError(
            `Invalid thread ID "${threadId}" — expected a UUID`,
            "Pass a valid UUID with --thread <thread-id>.",
          );
        }

        if (!model) {
          if (options.effort !== undefined) {
            await updateCurrentEffort(threadId, options.effort);
          } else {
            await printCurrentModelAndChoices(threadId);
          }
          return;
        }

        await switchModel(
          threadId,
          parseModelSelectionArgument(model),
          options.effort,
        );
      },
    ),
  );
