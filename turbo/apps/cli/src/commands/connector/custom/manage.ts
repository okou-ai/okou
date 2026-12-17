import { customConnectorAccessModeSchema } from "@okouai/api-contracts/validators/custom-connectors";
import { Command } from "commander";
import {
  getCustomConnector,
  deleteCustomConnector,
  shareCustomConnector,
} from "../../../lib/api/domains/connectors";
import { decodeSandboxTokenPayload } from "../../../lib/api/sandbox-token";
import { withErrorHandler } from "../../../lib/command/with-error-handler";
import { resolveCustomConnectorId } from "../custom-connector-selector";
import { customConnectorMetadata } from "../management";
import { readMemberConnectorFacts } from "../member-status";

export const showCustomConnectorCommand = new Command("show")
  .description(
    "Show whitelisted custom HTTP/MCP definition and member connection metadata",
  )
  .argument(
    "<selector>",
    "Custom UUID, slug, or exact unique name; custom: prefix accepted",
  )
  .option("--json", "Print whitelisted metadata as JSON")
  .action(
    withErrorHandler(async (selector: string, options: { json?: boolean }) => {
      const connector = await getCustomConnector(
        await resolveCustomConnectorId(selector),
      );
      if (!connector) throw new Error("Custom connector is unavailable.");
      const facts = await readMemberConnectorFacts(connector);
      if (!options.json) console.log("Custom connector metadata:");
      console.log(
        JSON.stringify(
          {
            ...customConnectorMetadata(connector),
            ...facts,
          },
          null,
          2,
        ),
      );
    }),
  );

export const deleteCustomConnectorCommand = new Command("delete")
  .description("Delete an org custom connector definition and its accounts")
  .argument(
    "<selector>",
    "Custom UUID, slug, or exact unique name; custom: prefix accepted",
  )
  .option("--json", "Print deleted definition ID as JSON")
  .action(
    withErrorHandler(async (selector: string, options: { json?: boolean }) => {
      const payload = decodeSandboxTokenPayload();
      if (payload && !payload.capabilities.includes("connector:write"))
        throw new Error(
          "Custom connector deletion is not enabled for this Run",
        );
      const id = await resolveCustomConnectorId(selector);
      await deleteCustomConnector(id);
      if (options.json)
        console.log(JSON.stringify({ deletedCustomConnectorId: id }, null, 2));
      else console.log(`Custom connector deleted: ${id}`);
    }),
  );

export const shareCustomConnectorCommand = new Command("share")
  .description(
    "Change access to a custom connector you created. Accounts remain personal. Share with the workspace only on explicit request. Editors can update the definition.",
  )
  .argument("<selector>", "Custom UUID, slug, or exact unique name")
  .requiredOption(
    "--access <mode>",
    "private (only me), viewer (workspace can view), or editor (workspace can edit)",
  )
  .option("--json", "Print the updated access as JSON")
  .action(
    withErrorHandler(
      async (selector: string, options: { access: string; json?: boolean }) => {
        const payload = decodeSandboxTokenPayload();
        if (payload && !payload.capabilities.includes("connector:write"))
          throw new Error(
            "Custom connector sharing is not enabled for this Run",
          );
        const mode = customConnectorAccessModeSchema.safeParse(options.access);
        if (!mode.success)
          throw new Error("Use --access private, viewer, or editor");
        const id = await resolveCustomConnectorId(selector);
        const connector = await getCustomConnector(id);
        if (!connector?.access)
          throw new Error("Sharing is unavailable for this connector");
        if (!connector.access.owner)
          throw new Error("Only the creator can change access");
        await shareCustomConnector(id, mode.data);
        console.log(
          options.json
            ? JSON.stringify({ id, access: { mode: mode.data, owner: true } })
            : `Custom connector ${id} access: ${mode.data}`,
        );
      },
    ),
  );
