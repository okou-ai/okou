import { Command } from "commander";
import { checkConnectorCommand } from "./check";
import { connectCommand } from "./connect";
import { listCommand } from "./list";
import { skillCommand } from "./skill";
import { searchCommand } from "./search";
import { statusCommand } from "./status";
import { customConnectorCommand } from "./custom";
import { permissionRequestCommand } from "./permission-request";
import { connectorAccountCommand } from "./account";
import { connectorOAuthCommand } from "./oauth";

export const connectorCommand = new Command()
  .name("connector")
  .description("Manage and diagnose third-party service connections")
  .addCommand(connectorAccountCommand)
  .addCommand(checkConnectorCommand)
  .addCommand(customConnectorCommand)
  .addCommand(connectCommand)
  .addCommand(connectorOAuthCommand)
  .addCommand(listCommand)
  .addCommand(searchCommand)
  .addCommand(skillCommand)
  .addCommand(statusCommand)
  .addCommand(permissionRequestCommand)
  .addHelpText(
    "after",
    `
Account scope
  Inside a Run, list/status report the exact accounts used by the Run.
  Outside a Run, they report your saved accounts. Use connector custom status
  for a custom definition and its saved-account status.
  Run account list <selector> --json and copy the exact returned connectionId
  for the connector. Switch an enabled account with account switch. Use
  switch-request for owner approval of a disabled account.

Permission recovery
  Firewall permissions are shared across your Chats and accounts. Inspect
  whoami --permissions. Diagnose the exact failed URL and method with connector
  check. Use the permission-request command emitted for a deny/ask result.
  Requesting approval does not grant access; when a user-requested task needs a
  blocked operation and the user has not already declined it, generate and
  return the approval link directly instead of asking whether to request it.
  Use provider OAuth scopes only in the provider's authorization flow.
  Custom connector permissions are managed in Connectors settings.
  Web Chat permission requests require --callback-prompt with the next step
  after approval. Use --batch-file for multiple permissions. Return the URL verbatim.

Connector skills
  Use okou connector search <keyword> to find skills for your connected accounts.
  Run okou connector skill <slug> and read SKILL.md at the returned path.

Examples
  okou connector status builtin:github
  okou connector account list github --json
  okou connector custom status "Acme Search"
  okou connector check --connector custom:_acme-search --url https://api.acme.test/items

Use each subcommand's --help for its selectors, input and output.
`,
  );
