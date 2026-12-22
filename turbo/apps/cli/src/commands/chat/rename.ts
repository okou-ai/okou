import chalk from "chalk";
import { Command } from "commander";

import { renameChatThread } from "../../lib/api/domains/chat";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { isUuid } from "../../lib/utils/uuid";
import { getOkouChatThreadId } from "../../lib/okou-env";

interface RenameOptions {
  readonly json?: boolean;
  readonly thread?: string;
}

function getCurrentChatThreadId(): string | undefined {
  return getOkouChatThreadId()?.trim() || undefined;
}

function printUsageError(message: string, hint: string): never {
  console.error(chalk.red(`✗ ${message}`));
  console.error(chalk.dim(`  ${hint}`));
  process.exit(1);
}

export const renameCommand = new Command()
  .name("rename")
  .description("Rename a web chat thread")
  .argument("<title...>", "New chat title")
  .option("--thread <id>", "Chat thread ID (defaults to OKOU_CHAT_THREAD_ID)")
  .option("--json", "Print machine-readable JSON")
  .addHelpText(
    "after",
    `
Examples:
  Rename this chat:  okou chat rename "Launch plan"
  Rename another:    okou chat rename --thread <thread-id> "Launch plan"

Notes:
  - Defaults --thread to OKOU_CHAT_THREAD_ID
  - Authenticates via OKOU_TOKEN`,
  )
  .action(
    withErrorHandler(async (titleParts: string[], options: RenameOptions) => {
      const title = titleParts.join(" ").trim();
      if (!title) {
        printUsageError(
          "Title is required",
          'Run: okou chat rename "New title"',
        );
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

      const result = await renameChatThread({ threadId, title });
      if (options.json) {
        console.log(JSON.stringify(result));
        return;
      }

      console.log(chalk.green("✓ Chat title updated"));
      console.log(chalk.dim(`  Thread: ${result.threadId}`));
      console.log(chalk.dim(`  Title:  ${result.title}`));
    }),
  );
