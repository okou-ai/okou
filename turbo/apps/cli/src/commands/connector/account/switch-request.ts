import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { approvalOption } from "../../../lib/approval";
import { requestChatAction } from "../../../lib/api/domains/chat-actions";
import {
  connectorAccountTargetKey,
  type ConnectorAccountInspectionResult,
} from "@okouai/api-contracts/contracts/connector-accounts";
import { Command, Option } from "commander";

import {
  inspectConnectorAccounts,
  listConnectorCatalog,
  listCustomConnectors,
} from "../../../lib/api/domains/connectors";
import { withErrorHandler } from "../../../lib/command/with-error-handler";
import { getOkouChatThreadId } from "../../../lib/okou-env";
import { listRunConnectorAccounts } from "../../../lib/api/domains/run-connector-accounts";
import { isUuid } from "../../../lib/utils/uuid";
import { connectorAccountCliLabel } from "../account-label";
import {
  CALLBACK_PROMPT_GUIDANCE,
  CALLBACK_PROMPT_MAX_LENGTH,
  resolveActionCallback,
} from "../action-url";
import { printCallbackTurnInstruction } from "../../shared/action-link-instruction";
import {
  connectorDiscoveryItems,
  connectorDiscoveryTarget,
} from "../discovery";
import {
  findConnectorBySelector,
  parseConnectorSelector,
} from "../connector-selector";

interface SwitchConnectorAccountRequestOptions {
  readonly connectionId: string;
  readonly approval?: ApprovalPresentation;
  readonly callbackPrompt: string;
}

function availableInspection(
  results: readonly ConnectorAccountInspectionResult[],
  connectorSlug: string,
  connectionId: string,
): Extract<ConnectorAccountInspectionResult, { kind: "available" }> {
  const [result] = results;
  if (result === undefined) {
    throw new Error("Connector account inspection returned no result");
  }
  if (result.kind === "unavailable") {
    throw new Error(
      `Connector account ${connectionId} is unavailable for ${connectorSlug}`,
    );
  }
  return result;
}

export const switchConnectorAccountRequestCommand = new Command()
  .name("switch-request")
  .addOption(approvalOption("connector.account"))
  .description("Ask the owner to allow one exact account across their Chats")
  .argument(
    "<selector>",
    "Connector slug, custom UUID, or unique display name; builtin:/custom: prefixes accepted",
  )
  .addOption(
    new Option(
      "--connection-id <uuid>",
      "Exact connection ID returned by connector account list",
    ).makeOptionMandatory(),
  )
  .addOption(
    new Option(
      "--callback-prompt <prompt>",
      `Start the next web chat round with this prompt after confirmation (max ${CALLBACK_PROMPT_MAX_LENGTH} characters)`,
    ).makeOptionMandatory(),
  )
  .addHelpText(
    "after",
    `
Example:
  okou connector account switch-request github --connection-id <uuid> --approval '{"title":"Review work issues"}' --callback-prompt "Continue the task with the approved GitHub account"

Notes:
  - First run okou connector account list <slug> --json and use an exact returned connectionId
  - The approval card grants access. Switch to the approved account in the next Run before using it
  - ${CALLBACK_PROMPT_GUIDANCE}
  - Use this callback flow only when account switching is this turn's single access action
  - Return the generated URL verbatim with all query parameters, then end the current turn`,
  )
  .action(
    withErrorHandler(
      async (
        slug: string,
        options: SwitchConnectorAccountRequestOptions,
      ): Promise<void> => {
        const connectionId = options.connectionId.trim();
        if (!isUuid(connectionId)) {
          throw new Error("--connection-id must be a valid UUID");
        }
        const threadId = getOkouChatThreadId()?.trim();
        if (!threadId) {
          throw new Error(
            "Connector account switches require the current web chat execution context",
          );
        }
        const [{ connectors }, customConnectors, inventory] = await Promise.all(
          [
            listConnectorCatalog({
              selector: parseConnectorSelector(slug).value,
            }),
            listCustomConnectors(),
            listRunConnectorAccounts(),
          ],
        );
        const discoveredConnectors = connectorDiscoveryItems(
          connectors,
          customConnectors,
        );
        const connector = findConnectorBySelector(
          discoveredConnectors,
          slug,
          (item) => {
            return item.kind === "custom"
              ? {
                  kind: "custom",
                  id: item.customConnector.id,
                  slug: item.slug,
                  label: item.label,
                }
              : { kind: "builtin", slug: item.slug, label: item.label };
          },
        );
        if (!connector) {
          throw new Error(`Unknown or unavailable connector: ${slug}`, {
            cause: new Error(
              "Find connectors with: okou connector search <keyword>",
            ),
          });
        }
        const target = connectorDiscoveryTarget(connector);
        const targetKey = connectorAccountTargetKey(target);
        if (
          !inventory.accounts.some((account) => {
            return (
              account.connectionId === connectionId &&
              connectorAccountTargetKey(account.target) === targetKey
            );
          })
        ) {
          throw new Error(
            `Connector account ${connectionId} is unavailable for ${connector.slug}`,
          );
        }
        const inspection = availableInspection(
          await inspectConnectorAccounts([{ connectionId, target }]),
          connector.slug,
          connectionId,
        );
        const callback = resolveActionCallback(options.callbackPrompt);
        const url = await requestChatAction(
          {
            actionType: "connector.account",
            arguments: { connectionId, target },
          },
          callback?.prompt,
          options.approval,
        );
        const label = connectorAccountCliLabel({
          ...inspection,
          connectionId: inspection.connectionId,
        });

        console.log(
          `Allow ${label} for ${connector.label} across your Chats for the duration you choose: [Review account access](${url})`,
        );
        printCallbackTurnInstruction();
      },
    ),
  );
