import { randomUUID } from "node:crypto";
import { featureSwitchesContract } from "@okouai/api-contracts/contracts/feature-switches";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  buildElicitationActionUrl,
  isChatQuestion,
  mcpElicitationPayloadSchema,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { Command, Option } from "commander";
import { uuid } from "zod";
import {
  getClientConfig,
  handleError,
} from "../../lib/api/core/client-factory";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  getOkouChatThreadId,
  getOkouCurrentIntegration,
} from "../../lib/okou-env";
import { getPlatformOrigin } from "../../lib/platform-url";
import {
  formatLinkInstruction,
  printLinkInstruction,
} from "./action-link-instruction";
import { parseJsonObjectArg, readMcpInputFile } from "../mcp/input";

const MAX_SCHEMA_FILE_BYTES = 64 * 1024;

interface FormOptions {
  readonly json?: boolean;
  readonly message: string;
  readonly title?: string;
  readonly source?: string;
  readonly schema?: string;
  readonly schemaFile?: string;
}

async function readRawSchemaOption(options: FormOptions): Promise<unknown> {
  if (options.schema === undefined && options.schemaFile === undefined) {
    throw new Error("Provide either --schema or --schema-file");
  }
  const rawText =
    options.schema !== undefined
      ? options.schema
      : await readMcpInputFile(
          options.schemaFile!,
          MAX_SCHEMA_FILE_BYTES,
          "schema",
        );
  return parseJsonObjectArg(
    rawText,
    options.schema !== undefined ? "--schema" : "--schema-file",
  );
}

export async function requireChatForms(
  commandName = "okou chat form",
): Promise<void> {
  if (getOkouCurrentIntegration() !== "web") {
    throw new Error(`Run ${commandName} inside a Web chat.`);
  }
  const client = initClient(featureSwitchesContract, await getClientConfig());
  const features = await client.enabled({});
  if (features.status !== 200) {
    handleError(features, "Unable to check chat form availability.");
  }
  if (!features.body.enabled.includes(FeatureSwitchKey.ChatForms)) {
    throw new Error(
      "Chat forms are not enabled. Ask the question in plain text.",
    );
  }
}

export function createFormCommand(name: "form" | "elicitation-url"): Command {
  return new Command()
    .name(name)
    .description(
      "Generate a form card URL for the current chat without sending it",
    )
    .requiredOption("--message <text>", "Explain what input you need")
    .option("--title <text>", "Optional short heading for the card")
    .option(
      "--source <text>",
      "Optional requesting service or tool display name",
    )
    .addOption(
      new Option("--schema <json>", "Flat JSON Schema object").conflicts(
        "schemaFile",
      ),
    )
    .addOption(
      new Option(
        "--schema-file <path>",
        "Read the schema from a JSON file",
      ).conflicts("schema"),
    )
    .option("--json", "Print compact JSON")
    .addHelpText(
      "after",
      `
Use a flat object with properties and optional required keys. Fields support
string, enum, array of enum values, boolean, number and integer. The reader sees each field title as its label.
Without a title the form displays the field key. Never request credentials or use forms to authorize protected actions.${
        name === "form"
          ? `

Ask single questions and simple confirmations directly in chat. Use a form
for multiple questions and avoid repeating them in your reply. Only require
essential fields. When choices help, offer 3–4 concise options (enum). Web
chat adds a write-in field, so omit an Other option.`
          : ""
      }

  okou ${name === "form" ? "chat form" : "mcp elicitation-url"} --message "Who is this for?" --schema '{"type":"object","properties":{"audience":{"type":"string","title":"Audience","enum":["Design","Engineering"]},"notes":{"type":"string","title":"Additional context"}},"required":["audience"]}' --json

Return actionUrl on its own line. The response arrives as a chat message with
elicitationId, action (accept, decline or cancel) and accepted content.`,
    )
    .action(
      withErrorHandler(async (options: FormOptions) => {
        const thread = uuid().safeParse(getOkouChatThreadId()?.trim());
        if (!thread.success) {
          throw new Error(
            "A form requires an active Okou chat thread (OKOU_CHAT_THREAD_ID).",
          );
        }
        if (name === "form") {
          await requireChatForms();
        }
        const parsed = mcpElicitationPayloadSchema.safeParse({
          v: 1,
          source: options.source,
          title: options.title,
          message: options.message,
          requestedSchema: await readRawSchemaOption(options),
        });
        if (!parsed.success) {
          throw new Error(
            `Invalid form: ${parsed.error.issues[0]?.message ?? "schema validation failed"}`,
          );
        }
        if (!isChatQuestion(parsed.data)) {
          throw new Error(
            Object.keys(parsed.data.requestedSchema.properties).length === 0
              ? "A chat form requires at least one field."
              : "A Google Workspace approval must come from the pending MCP call.",
          );
        }
        const elicitationId = randomUUID();
        const actionUrl = buildElicitationActionUrl({
          origin: await getPlatformOrigin(),
          requestId: elicitationId,
          threadId: thread.data,
          payload: parsed.data,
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
              elicitationId,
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
