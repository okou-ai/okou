import type {
  ConnectorCheckChatAccount,
  ConnectorCheckDiagnosticResult,
} from "@okouai/api-contracts/contracts/connector-check";
import type { ConnectorAccountTarget } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  customConnectorManagedStatusSchema,
  isIntegrationManagedCustomConnector,
} from "@okouai/api-contracts/contracts/custom-connectors";
import { readMemberAccountFacts } from "./member-status";
import { diagnosticRequirement } from "./workspace-guidance";

import {
  getCustomConnector,
  type ConnectorDiagnosticRequest,
} from "../../lib/api/domains/connectors";
import { getPlatformOrigin } from "../../lib/platform-url";
import {
  AWS_INCOMPLETE_CONTEXT_GUIDANCE,
  connectorCheckDiagnosticError,
  connectorCheckRetryCommand,
  connectorPermissionRequestCommand,
  diagnosticEnvironmentNames,
  requireUrlRequest,
  type ResolvedDiagnostic,
} from "./check-diagnostic";
import {
  customConnectorSettingsGuidance,
  customUnknownEndpointPolicyGuidance,
} from "./custom-connector-guidance";
import { connectorInspectionType } from "./inspection";
import {
  isRunBoundConnectorContext,
  runCheckAccount,
  resolveRunConnectorActionLookups,
} from "./run-account-context";
import {
  connectorSearchActionLinks,
  runConnectorSearchAction,
  type ConnectorSearchAction,
} from "./search-guidance";

type CheckAction =
  | {
      readonly kind: "command";
      readonly command: string;
      readonly callbackCommand?: string;
    }
  | {
      readonly kind: "link";
      readonly label: string;
      readonly url: string;
      readonly guidance?: string;
    }
  | { readonly kind: "guidance"; readonly message: string };

function diagnosticContextGuidance(
  request: ConnectorDiagnosticRequest,
): string[] {
  return request.mode === "url" && request.aws !== undefined
    ? [
        "AWS selectors describe the intended operation only; no SigV4 signature was validated and no AWS request was sent.",
      ]
    : [];
}

function customUnknownEndpointGuidance(
  diagnostic: ResolvedDiagnostic,
): string[] {
  if (
    diagnostic.connector.target.kind === "custom" &&
    diagnostic.mode === "url" &&
    diagnostic.permission.kind === "unknown-endpoint"
  ) {
    return [customUnknownEndpointPolicyGuidance(diagnostic.permission.policy)];
  }
  return [];
}

function permissionActions(
  request: ConnectorDiagnosticRequest,
  diagnostic: ResolvedDiagnostic,
  evidence: Awaited<ReturnType<typeof loadCheckEvidence>>,
  awsContextIncomplete: boolean,
): CheckAction[] {
  const { origin, definition } = evidence;
  if (definition !== null && isIntegrationManagedCustomConnector(definition)) {
    return [];
  }
  if (
    awsContextIncomplete &&
    diagnostic.mode === "url" &&
    diagnostic.permission.kind === "unknown-endpoint" &&
    diagnostic.connector.target.kind === "builtin"
  ) {
    return [];
  }
  const permissions =
    diagnostic.mode === "url"
      ? diagnostic.permission.kind === "matched"
        ? diagnostic.permission.permissions
        : [{ name: "__unknown__", policy: diagnostic.permission.policy }]
      : diagnostic.permission === null
        ? []
        : [
            {
              name: environmentPermissionName(request),
              policy: diagnostic.permission,
            },
          ];
  const target = diagnostic.connector.target;
  return permissions.flatMap((permission): CheckAction[] => {
    if (
      permission.policy.outcome !== "deny" &&
      permission.policy.outcome !== "ask"
    ) {
      return [];
    }
    if (target.kind === "custom") {
      return [
        {
          kind: "link",
          label: `Review ${permission.name} for custom connector ${target.customConnectorId}`,
          url: new URL("/connectors", origin).toString(),
          guidance: customConnectorSettingsGuidance(
            target.customConnectorId,
            origin,
            permission.name,
          ),
        },
      ];
    }
    if (request.mode !== "url") {
      return [
        {
          kind: "guidance",
          message:
            "Diagnose the failed request with okou connector check --url <FAILED_URL> --method <METHOD> before requesting this permission.",
        },
      ];
    }
    return [
      {
        kind: "command",
        ...connectorPermissionRequestCommand(
          target.connectorSlug,
          permission.name,
          request,
        ),
      },
    ];
  });
}

function environmentPermissionName(
  request: ConnectorDiagnosticRequest,
): string {
  if (request.mode !== "environment" || request.permission === undefined) {
    throw new Error(
      "Connector diagnostic returned a permission outcome without a requested permission.",
    );
  }
  return request.permission;
}

async function loadCheckEvidence(
  target: ConnectorAccountTarget,
  runBound: boolean,
  outcome: "resolved" | "target-unavailable",
  selected?: ConnectorCheckChatAccount,
) {
  const [definition, run, origin] = await Promise.all([
    target.kind === "custom"
      ? getCustomConnector(target.customConnectorId)
      : null,
    runBound ? runCheckAccount(target, outcome, selected) : null,
    getPlatformOrigin(),
  ]);
  const memberFacts =
    !runBound &&
    !(definition && isIntegrationManagedCustomConnector(definition))
      ? await readMemberAccountFacts(target)
      : null;
  return {
    definition,
    account: run?.account ?? null,
    allowedInChat: run?.allowedInChat ?? null,
    origin,
    accountSummary: memberFacts?.accountSummary ?? null,
    memberStatus: memberFacts?.memberStatus ?? null,
  };
}

function checkConnectionActions(
  target: ConnectorAccountTarget,
  label: string,
  evidence: Awaited<ReturnType<typeof loadCheckEvidence>>,
): ConnectorSearchAction[] {
  const { definition, account, allowedInChat, memberStatus } = evidence;
  const integrationManaged =
    definition !== null && isIntegrationManagedCustomConnector(definition);
  const connectionActions: ConnectorSearchAction[] = [];
  if (account !== null) {
    const action = runConnectorSearchAction(
      {
        kind: target.kind === "builtin" ? "catalog" : "custom",
        slug:
          target.kind === "builtin"
            ? target.connectorSlug
            : (definition?.slug ?? `custom:${target.customConnectorId}`),
        label,
        integrationManaged,
      },
      account,
    );
    if (action !== null) {
      connectionActions.push(action);
    }
  } else if (target.kind === "builtin") {
    if (
      memberStatus === "not-connected" ||
      memberStatus === "reconnect-required"
    ) {
      connectionActions.push({
        label: `Connect or reconnect ${label}`,
        selector: target.connectorSlug,
        supportsCallback: true,
      });
    } else if (memberStatus !== "connected") {
      connectionActions.push({
        label: `Review ${label} accounts and setup`,
        supportsCallback: false,
      });
    }
  } else if (
    memberStatus !== null
      ? memberStatus !== "connected"
      : definition === null ||
        !isIntegrationManagedCustomConnector(definition) ||
        !definition.connected
  ) {
    connectionActions.push(
      integrationManaged && definition
        ? {
            label: `Connect ${label}`,
            selector: definition.slug,
            supportsCallback: true,
          }
        : {
            label: `Review ${label} accounts`,
            supportsCallback: false,
          },
    );
  }
  if (allowedInChat === false && !integrationManaged) {
    connectionActions.push({
      label: `Review ${label} Chat account access`,
      supportsCallback: false,
    });
  }
  return connectionActions;
}

async function unadmittedChatReconnectEvidence(
  target: Extract<ConnectorAccountTarget, { kind: "custom" }>,
) {
  const [account] = await resolveRunConnectorActionLookups([target]);
  if (account?.state !== "not-admitted") return null;
  const [definition, origin] = await Promise.all([
    getCustomConnector(target.customConnectorId),
    getPlatformOrigin(),
  ]);
  const integrationManaged =
    definition !== null && isIntegrationManagedCustomConnector(definition);
  if (!account.chatReconnectAccount && !integrationManaged) return null;
  return {
    account,
    definition,
    origin,
    allowedInChat: account.chatReconnectAccount ? true : null,
    accountSummary: null,
    memberStatus: null,
  };
}

async function unavailableCustomConnectorEvidence(
  diagnostic: ConnectorCheckDiagnosticResult,
  runBound: boolean,
) {
  if (
    diagnostic.outcome !== "target-unavailable" ||
    (diagnostic.reason !== "connector-unavailable" &&
      diagnostic.reason !== "not-admitted") ||
    diagnostic.target.kind !== "custom"
  ) {
    return null;
  }
  const target = diagnostic.target;
  const evidence =
    diagnostic.reason === "not-admitted"
      ? await unadmittedChatReconnectEvidence(target)
      : await loadCheckEvidence(target, runBound, diagnostic.outcome);
  if (!evidence) return null;
  const label = evidence.definition?.displayName ?? target.customConnectorId;
  return {
    account: evidence.account,
    accountSummary: evidence.accountSummary,
    memberStatus: evidence.memberStatus,
    allowedInChat: evidence.allowedInChat,
    actions: (
      await connectorSearchActionLinks({
        actions: checkConnectionActions(target, label, evidence),
        origin: evidence.origin,
        callbackPrompt: undefined,
      })
    ).map((link): CheckAction => {
      return link.command !== undefined
        ? { kind: "command", ...link }
        : { kind: "link", ...link };
    }),
  };
}

function workspaceActions(required: {
  message: string;
  command: string;
}): CheckAction[] {
  return [
    { kind: "guidance", message: required.message },
    { kind: "command", command: required.command },
  ];
}

async function unresolvedGuidance(
  request: ConnectorDiagnosticRequest,
  diagnostic: Exclude<ConnectorCheckDiagnosticResult, ResolvedDiagnostic>,
  runBound: boolean,
  retry: CheckAction,
) {
  const required = diagnosticRequirement(diagnostic, request);
  if (required)
    return {
      message: required.message,
      guidance: [],
      actions: workspaceActions(required),
    };
  const evidence = await unavailableCustomConnectorEvidence(
    diagnostic,
    runBound,
  );
  return {
    message: connectorCheckDiagnosticError(request, diagnostic).message,
    guidance: diagnosticContextGuidance(request),
    ...evidence,
    actions: [...(evidence?.actions ?? []), retry],
  };
}

export async function printConnectorCheckJson(
  request: ConnectorDiagnosticRequest,
  diagnostic: ConnectorCheckDiagnosticResult,
  awsContextIncomplete: boolean,
  selected?: ConnectorCheckChatAccount,
): Promise<void> {
  const runBound = isRunBoundConnectorContext();
  const context = runBound ? "run" : "current";
  const retry: CheckAction = {
    kind: "command",
    command: `${connectorCheckRetryCommand(request)} --json`,
  };
  if (diagnostic.outcome !== "resolved") {
    console.log(
      JSON.stringify(
        {
          context,
          request,
          diagnostic,
          ...(await unresolvedGuidance(request, diagnostic, runBound, retry)),
        },
        null,
        2,
      ),
    );
    process.exitCode = 1;
    return;
  }
  if (diagnostic.mode === "url") {
    requireUrlRequest(request);
  }
  const target = diagnostic.connector.target;
  const required = diagnosticRequirement(diagnostic, request);
  const incompleteUnknown =
    awsContextIncomplete &&
    diagnostic.mode === "url" &&
    diagnostic.permission.kind === "unknown-endpoint";
  const evidence = await loadCheckEvidence(
    target,
    runBound,
    diagnostic.outcome,
    selected,
  );
  const { definition, account, allowedInChat, origin } = evidence;
  const label =
    target.kind === "builtin"
      ? diagnostic.connector.label
      : (definition?.displayName ?? target.customConnectorId);
  const connectionActions = checkConnectionActions(target, label, evidence);
  const actions: CheckAction[] = [
    ...(
      await connectorSearchActionLinks({
        actions: connectionActions,
        origin,
        callbackPrompt: undefined,
      })
    ).map((link): CheckAction => {
      return link.command !== undefined
        ? { kind: "command", ...link }
        : { kind: "link", ...link };
    }),
    ...permissionActions(request, diagnostic, evidence, incompleteUnknown),
  ];
  if (diagnostic.run.status === "not-configured") {
    actions.push({
      kind: "guidance",
      message:
        "Review this Chat's allowed accounts, then retry with an available account.",
    });
  }
  actions.push(retry);
  const environmentNames = diagnosticEnvironmentNames(diagnostic);
  console.log(
    JSON.stringify(
      {
        context,
        request,
        diagnostic,
        connector: {
          ...diagnostic.connector,
          label,
          connectorType: connectorInspectionType(target, definition),
          definitionAvailable:
            target.kind === "custom"
              ? definition !== null
              : diagnostic.connector.visibility === "available",
        },
        environment:
          environmentNames === null
            ? null
            : environmentNames.map((name) => {
                return { name, present: Boolean(process.env[name]) };
              }),
        account,
        accountSummary: evidence.accountSummary,
        memberStatus: evidence.memberStatus,
        managedStatus:
          !runBound &&
          definition !== null &&
          isIntegrationManagedCustomConnector(definition)
            ? customConnectorManagedStatusSchema.parse(definition)
            : null,
        allowedInChat,
        guidance: [
          "Routing and permission diagnostics describe current intended state; they do not confirm that the runner has applied the latest update.",
          ...customUnknownEndpointGuidance(diagnostic),
          ...diagnosticContextGuidance(request),
          ...(incompleteUnknown ? [AWS_INCOMPLETE_CONTEXT_GUIDANCE] : []),
          ...(runBound && !required
            ? [
                "Inspect connector account list for Chat allowance. Use connector account switch for an enabled account, or switch-request for owner approval.",
              ]
            : []),
        ],
        actions: required ? workspaceActions(required) : actions,
      },
      null,
      2,
    ),
  );
}
