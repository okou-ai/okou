import { randomUUID } from "node:crypto";
import {
  buildChatOptionsActionUrl,
  chatOptionsSpecSchema,
} from "@okouai/api-contracts/validators/chat-options";
import { Command, Option } from "commander";
import { uuid } from "zod";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { getOkouChatThreadId } from "../../lib/okou-env";
import { getPlatformOrigin } from "../../lib/platform-url";
import { parseJsonObjectArg, readMcpInputFile } from "../mcp/input";
import {
  formatLinkInstruction,
  printLinkInstruction,
} from "./action-link-instruction";
import { requireChatForms } from "./chat-form";

const MAX_SPEC_FILE_BYTES = 64 * 1024;

interface OptionsCommandArgs {
  readonly json?: boolean;
  readonly spec?: string;
  readonly specFile?: string;
}

async function readRawSpecOption(
  options: OptionsCommandArgs,
): Promise<unknown> {
  if (options.spec === undefined && options.specFile === undefined) {
    throw new Error("Provide either --spec or --spec-file");
  }
  const rawText =
    options.spec !== undefined
      ? options.spec
      : await readMcpInputFile(
          options.specFile!,
          MAX_SPEC_FILE_BYTES,
          "options spec",
        );
  return parseJsonObjectArg(
    rawText,
    options.spec !== undefined ? "--spec" : "--spec-file",
  );
}

export function createOptionsCommand(): Command {
  return new Command()
    .name("options")
    .description(
      "Generate an inline options preview card URL for the current chat without sending it",
    )
    .addOption(
      new Option("--spec <json>", "Options preview card JSON spec").conflicts(
        "specFile",
      ),
    )
    .addOption(
      new Option(
        "--spec-file <path>",
        "Read the options preview card spec from a JSON file",
      ).conflicts("spec"),
    )
    .option("--json", "Print compact JSON")
    .addHelpText(
      "after",
      `
Provide a JSON object with title, optional note, options (1-6 items with unique
id, label, optional description, and Markdown preview supporting inline {{...}}
highlights), and actions (1-2 items with unique type "prefill" | "confirm",
requiring one "confirm" action and explicit non-empty labels; "prefill" inserts
its text into the chat composer with {{option}} replaced by the selected option
label, without auto-sending). Never request credentials or use options cards to
authorize protected actions.

  okou chat options --spec '{"title":"Report structure","note":"Highlighted parts adapt to your source data.","options":[{"id":"executive","label":"Executive brief","description":"Lead with conclusions and key metrics.","preview":"**{{Title}}**\\n\\n- Key takeaway: {{Main finding}}\\n- Next step: {{Recommended action}}"},{"id":"deep-dive","label":"Deep dive","description":"Walk through methodology and full breakdown.","preview":"**{{Title}}**\\n\\n1. Context\\n2. {{Detailed analysis}}\\n3. Recommendations"}],"actions":[{"type":"prefill","label":"Adjust this plan","text":"For {{option}}, please adjust: "},{"type":"confirm","label":"Generate report"}]}' --json

Return actionUrl on its own line. When the user confirms an option, the response
arrives as a chat message with requestId, optionId, and optionLabel.`,
    )
    .action(
      withErrorHandler(async (options: OptionsCommandArgs) => {
        const thread = uuid().safeParse(getOkouChatThreadId()?.trim());
        if (!thread.success) {
          throw new Error(
            "An options card requires an active Okou chat thread (OKOU_CHAT_THREAD_ID).",
          );
        }
        await requireChatForms("okou chat options");
        const parsed = chatOptionsSpecSchema.safeParse(
          await readRawSpecOption(options),
        );
        if (!parsed.success) {
          throw new Error(
            `Invalid options spec: ${parsed.error.issues[0]?.message ?? "schema validation failed"}`,
          );
        }
        const requestId = randomUUID();
        const actionUrl = buildChatOptionsActionUrl({
          origin: await getPlatformOrigin(),
          requestId,
          threadId: thread.data,
          payload: {
            v: 1,
            ...parsed.data,
          },
        });
        const nextStep = formatLinkInstruction({
          target: "actionUrl",
          ownLine: true,
          endTurn: true,
        });
        if (options.json) {
          console.log(
            JSON.stringify({
              status: "ok",
              requestId,
              actionUrl,
              nextStep,
            }),
          );
          return;
        }
        console.log(actionUrl);
        printLinkInstruction({ ownLine: true, endTurn: true });
      }),
    );
}
