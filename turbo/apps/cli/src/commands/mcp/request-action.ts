import { Command, InvalidArgumentError } from "commander";
import { toJSONSchema, uuid } from "zod";
import { workspaceOperationSchema } from "@okouai/api-contracts/validators/workspace-operation";
import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { requestChatAction } from "../../lib/api/domains/chat-actions";
import { approvalOption } from "../../lib/approval";
import { withErrorHandler } from "../../lib/command/with-error-handler";

const operations = workspaceOperationSchema.options;
const names = operations.map((entry) => {
  return entry.shape.kind.value;
});

export const requestActionCommand = new Command("request-action")
  .description(
    "Request a one-time Google Workspace action for a capability missing from the official MCP tools",
  )
  .option(
    "--schema <kind>",
    "Show the JSON input schema without creating an approval",
  )
  .option(
    "--connection-id <uuid>",
    "The selected official MCP connection from okou mcp list --json",
  )
  .option("--input <json>", "One operation object including kind")
  .option("--json")
  .addOption(approvalOption("google.workspace"))
  .addHelpText(
    "after",
    `
Web chat only. Verify the selected MCP account and tools first. Use the matching
service's connection ID. Use Drive for file permissions and recovery.
Never use this after a refusal, policy block, expired approval, tool failure or
uncertain outcome. Never use it in place of an available MCP tool. Use contact
matches only after explicit confirmation. Require an explicit request for a
deletion, permission change or transfer. Check IDs, roles and affected ranges.
Share the exact returned URL on its own line and wait. Approval continues the
task automatically. Do not submit the request again.

Supported kinds:
  ${names.join("\n  ")}

Examples:
  okou mcp request-action --schema contacts.create
  okou mcp request-action --connection-id <uuid> --input '{"kind":"groups.list","pageSize":20}'
  okou mcp request-action --connection-id <uuid> --input '{"kind":"drive.restore","fileId":"<fileId>"}'`,
  )
  .action(
    withErrorHandler(
      async (options: {
        connectionId?: string;
        schema?: string;
        input?: string;
        approval?: ApprovalPresentation;
        json?: boolean;
      }) => {
        if (options.schema) {
          const selected = operations.find((entry) => {
            return entry.shape.kind.value === options.schema;
          });
          if (!selected)
            throw new InvalidArgumentError("Choose a kind listed in --help.");
          console.log(JSON.stringify(toJSONSchema(selected)));
          return;
        }
        const connectionId = uuid().safeParse(options.connectionId).data;
        if (!connectionId || !options.input)
          throw new InvalidArgumentError(
            "Supply --connection-id and --input. See --help for supported operations.",
          );
        let data: unknown;
        try {
          data = JSON.parse(options.input);
        } catch {
          throw new InvalidArgumentError(
            "Supply a valid JSON object for --input.",
          );
        }
        const result = workspaceOperationSchema.safeParse(data);
        if (!result.success)
          throw new InvalidArgumentError(
            "Invalid operation. Check --schema <kind> and keep the request under 8 KiB.",
          );
        const url = await requestChatAction(
          {
            actionType: "google.workspace",
            arguments: { connectionId, operation: result.data },
          },
          undefined,
          options.approval,
        );
        console.log(options.json ? JSON.stringify({ url }) : url);
      },
    ),
  );
