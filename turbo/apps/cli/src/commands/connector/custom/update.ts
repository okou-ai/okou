import { readManagementInput } from "../../../lib/management-input";
import { readCustomConnectorIcon } from "../../../lib/custom-connector-icon";
import { customConnectorMetadata } from "../management";

import chalk from "chalk";
import { Command, Option } from "commander";

import { updateCustomConnector } from "../../../lib/api/domains/connectors";
import { decodeSandboxTokenPayload } from "../../../lib/api/sandbox-token";
import { withErrorHandler } from "../../../lib/command/with-error-handler";
import { resolveCustomConnectorId } from "../custom-connector-selector";
import { updateCustomConnectorDefinitionFileSchema } from "./definition";

interface UpdateOptions {
  readonly file: string;
  readonly icon?: string;
  readonly removeIcon?: boolean;
  readonly json?: boolean;
}

function requireCustomConnectorWriteCapability(): void {
  const payload = decodeSandboxTokenPayload();
  if (payload && !payload.capabilities.includes("connector:write")) {
    throw new Error("Custom connector update is not enabled for this Run");
  }
}

export const updateCustomConnectorCommand = new Command()
  .name("update")
  .description("Update a custom HTTP or MCP connector definition from JSON")
  .argument(
    "<selector>",
    "Custom connector slug, UUID, or unique display name (custom: prefix accepted)",
  )
  .requiredOption(
    "-f, --file <path|->",
    "JSON connector definition file, or '-' for stdin",
  )
  .addOption(
    new Option(
      "--icon <path>",
      "Upload a PNG, JPG or WebP connector icon",
    ).conflicts("removeIcon"),
  )
  .addOption(
    new Option("--remove-icon", "Remove the connector icon").conflicts("icon"),
  )
  .option("--json", "Print the updated connector as JSON")
  .addHelpText(
    "after",
    `
The file uses the same complete HTTP or MCP definition shape as create.
HTTP supports authMode: none, manual, oauth; MCP also supports automatic.
authMode is required. See connector custom create --help for mode restrictions
and valid examples. The connector argument accepts a full slug, UUID, or exact
unique display name, optionally prefixed with custom:. Use UUIDs for stable automation.
OAuth updates may omit oauthConfig.clientSecret to preserve the encrypted
current client secret. Never include an end-user token or values array.
Omit networkBinding to preserve the current network requirement, including
when the feature is disabled. Supply networkBinding: null to remove it explicitly.
To change it, use {"type":"cloudflare_access","configId":"<configuration-uuid>"}.
See create --help for HTTPS, organization scope and reserved-header requirements.

--icon reads and normalizes a local image using the same limits as create.
--remove-icon removes the saved icon. These options are mutually exclusive
and override iconDataUrl in the definition JSON. Omit both options and
iconDataUrl to preserve the saved icon, or use iconDataUrl: null to remove it.

Examples:
  okou connector custom update _acme-mcp --file ./connector.json
  okou connector custom update <connector-id> --file ./connector.json
  okou connector custom update <connector-id> --file ./connector.json --icon ./logo.png
  okou connector custom update <connector-id> --file ./connector.json --remove-icon
  okou connector custom update <connector-id> --file ./connector.json --json`,
  )
  .action(
    withErrorHandler(async (selector: string, options: UpdateOptions) => {
      requireCustomConnectorWriteCapability();
      const definition = await readManagementInput(
        options.file,
        updateCustomConnectorDefinitionFileSchema,
      );
      const iconDataUrl = options.removeIcon
        ? null
        : options.icon !== undefined
          ? await readCustomConnectorIcon(options.icon)
          : definition.iconDataUrl;
      const connectorId = await resolveCustomConnectorId(selector);
      const connector = await updateCustomConnector(connectorId, {
        ...definition,
        iconDataUrl,
      });
      if (options.json) {
        console.log(
          JSON.stringify(customConnectorMetadata(connector), null, 2),
        );
        return;
      }
      console.log(
        chalk.green(`✓ Custom connector "${connector.displayName}" updated`),
      );
      console.log(chalk.dim(`  ID:   ${connector.id}`));
      console.log(chalk.dim(`  Slug: ${connector.slug}`));
      console.log(chalk.dim(`  Kind: ${connector.kind}`));
    }),
  );
