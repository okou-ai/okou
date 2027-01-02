import {
  notifyDriveUpload$,
  submitDriveUpload$,
} from "../services/drive-upload-action";
import { reviewAccess } from "../services/workspace-review";
import { approveWorkspace$ } from "../services/workspace-decision";
import { submitAttachments$ } from "./gmail-run-attachments";
import { openConnectorAction$ } from "./chat-action-connector";
import { openChannelAction$ } from "../services/chat-action-channels";
import { dispatchChatAction$ } from "../services/dispatch-chat-action";
import {
  startWalletOAuth$,
  getWalletSpend$,
} from "../services/link-wallet.service";
import { settle } from "../utils";
import {
  LinkWalletError,
  linkActionUrl,
} from "../services/link-wallet-provider.service";
import {
  bankingAgentEnablements,
  bankingConnections,
} from "@okouai/db/schema/banking";
import { bankingConnectionCondition } from "../services/banking-connect-read.service";
import { bankingEnabled$ } from "./banking";
import {
  answerToolForm$,
  readToolForm$,
} from "../services/connector-tool-form.service";
import {
  validateElicitationContent,
  formatElicitationIntentMessage,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import { chatActionRequests } from "@okouai/db/schema/chat-action-request";
import {
  ownerCondition,
  decisionWrite$,
  type ActionRow,
} from "../services/chat-action-continuation";
import { command } from "ccstate";
import { sql } from "drizzle-orm";
import { object, uuid } from "zod";
import {
  chatActionsContract,
  type ChatActionDecision,
  type ChatActionView,
} from "@okouai/api-contracts/contracts/chat-actions";
import { parseRawRows } from "../../lib/db-raw-rows";
import { conflict, httpError, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { checkReverification$ } from "../auth/reverification";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { writeDb$ } from "../external/db";
import {
  publishChatActionResolvedSafely$,
  publishChatThreadDetailChangedSafely$,
  publishRemoteDevicesChangedSafely$,
} from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  createChatAction$,
  loadChatAction$,
  type ActionReview,
  type LoadedChatAction,
} from "../services/chat-actions";
import { commitConnectorGrant$ } from "../services/chat-action-grants";
import { approveRemoteBatch$ } from "../services/remote-batch-approval";
import { consumePersonalCodexRateLimitResetCredit$ } from "../services/model-provider-subscription-usage.service";
import { notifyDesktopHostsAccessChanged$ } from "./remote-devices";

const missing = notFound("Approval not found");
const changed = conflict(
  "The request or policy changed. Review the current options.",
);
const ownerAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

const create$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const body = await get(bodyResultOf(chatActionsContract.create));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const result = await set(createChatAction$, body.data, signal);
  return result
    ? { status: 201 as const, body: result }
    : conflict("Cannot create this approval in the current context.");
});
// Workspace and batch Drive actions use member confirmation. Expose their scope
// in the existing client format. Only the Web review can authorize the
// operation, and the decision handler always uses the stored request.
// The action ID is distinct from any later Google challenge.
function publicView(view: ActionReview): ChatActionView {
  const request: ChatActionView["request"] =
    view.request.actionType === "google.workspace" ||
    view.request.actionType === "drive.upload"
      ? {
          actionType: "mcp.elicitation",
          arguments: {
            elicitationId: view.actionId,
            payload: { v: 1, confirmation: "member" },
          },
        }
      : view.request;
  const actions = view.dialog.actions.filter((action) => {
    return action.id !== "workspace";
  });
  return { ...view, request, dialog: { ...view.dialog, actions } };
}

const readWorkspaceAccess$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const { actionId } = get(pathParamsOf(chatActionsContract.workspaceAccess));
    const current = await set(
      loadChatAction$,
      get(organizationAuthContext$),
      actionId,
      signal,
    );
    signal.throwIfAborted();
    if (
      current?.view.request.actionType !== "google.workspace" ||
      current.view.status !== "pending"
    ) {
      return missing;
    }
    const access = reviewAccess(current.view.dialog);
    return access &&
      access.accountBinding === reviewAccess(current.row.dialog)?.accountBinding
      ? { status: 200 as const, body: access }
      : missing;
  },
);

const read$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const { actionId } = get(pathParamsOf(chatActionsContract.get));
  const result = await set(
    loadChatAction$,
    get(organizationAuthContext$),
    actionId,
    signal,
    get(queryOf(chatActionsContract.get)).details === "grouped",
  );
  return actionResponse(result);
});

function actionResponse(result: LoadedChatAction | undefined) {
  return result
    ? { status: 200 as const, body: publicView(result.view) }
    : missing;
}

const readToolConfirmation$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    set(setResHeader$, "Cache-Control", "private, no-store");
    const { actionId } = get(
      pathParamsOf(chatActionsContract.toolConfirmation),
    );
    const owner = get(organizationAuthContext$);
    const action = await set(loadChatAction$, owner, actionId, signal);
    signal.throwIfAborted();
    if (
      !action?.row.chatThreadId ||
      action.view.status !== "pending" ||
      action.view.request.actionType !== "mcp.elicitation" ||
      !("confirmation" in action.view.request.arguments.payload)
    ) {
      return missing;
    }
    return set(
      readToolForm$,
      { ...owner, chatThreadId: action.row.chatThreadId },
      action.view.request.arguments.elicitationId,
      signal,
    );
  },
);

function validChoice(view: ActionReview, decision: ChatActionDecision) {
  const option = view.dialog.actions.find((item) => {
    return item.id === decision.choice;
  });
  if (!option) {
    return false;
  }
  if (decision.choice === "continue" && decision.authorizedConnectionId) {
    return view.request.actionType === "gmail.attachment";
  }
  if (option.id === "approve" && decision.choice === "approve") {
    return decision.duration
      ? option.durations.includes(decision.duration)
      : option.durations.length === 0;
  }
  return true;
}

const commit$ = command(
  async (
    { set },
    row: ActionRow,
    view: ActionReview,
    decision: ChatActionDecision,
    signal: AbortSignal,
  ) => {
    const owner = { orgId: row.orgId, userId: row.userId };
    const request = view.request;
    if (
      decision.choice === "approve" &&
      request.actionType === "remote.access"
    ) {
      if (!decision.duration) {
        return false;
      }
      const devices = await set(
        approveRemoteBatch$,
        owner,
        {
          row,
          decision,
          items: request.arguments.items,
          expiresIn: decision.duration,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!devices) {
        return false;
      }
      for (const device of devices) {
        await set(
          notifyDesktopHostsAccessChanged$,
          {
            owner: { orgId: owner.orgId, userId: device.ownerId },
            deviceId: device.id,
          },
          signal,
        );
        signal.throwIfAborted();
      }
      await set(publishRemoteDevicesChangedSafely$, owner);
      signal.throwIfAborted();
      return true;
    }
    const write = await set(decisionWrite$, row, decision, signal);
    signal.throwIfAborted();
    if (!write) {
      return false;
    }
    if (decision.choice === "approve") {
      switch (request.actionType) {
        case "connector.account":
        case "connector.permission": {
          return decision.duration
            ? set(
                commitConnectorGrant$,
                owner,
                request,
                { write, duration: decision.duration },
                signal,
              )
            : false;
        }
        case "browser.authorize": {
          break;
        }
        case "subscription.reset": {
          break;
        }
        default: {
          return false;
        }
      }
    }
    // A cancellation can only beat the first approval, never an accepted transfer.
    let resource = sql`(${chatActionRequests.actionType} <> 'drive.upload' OR ${chatActionRequests.openedAt} IS NULL)`;
    if (decision.choice === "continue") {
      if (
        request.actionType !== "bank.access" ||
        !(await set(bankingEnabled$))
      ) {
        return false;
      }
      signal.throwIfAborted();
      resource = sql`EXISTS (SELECT 1 FROM ${bankingAgentEnablements} g JOIN ${bankingConnections} ON ${bankingConnections.id}=g.connection_id
  WHERE ${bankingConnectionCondition(owner)} AND ${bankingConnections.status}='active'
  AND g.user_id=${owner.userId} AND g.org_id=${owner.orgId} AND g.purpose=${request.arguments.reason}
  AND g.updated_at>=${chatActionRequests.createdAt} AND g.revoked_at IS NULL
  AND (g.expires_at IS NULL OR g.expires_at>statement_timestamp()) AND jsonb_array_length(g.account_provider_ids)>0)`;
    }
    const [claimed] = parseRawRows(
      object({ id: uuid() }),
      await set(writeDb$).execute(
        sql`WITH claimed AS (${write.claim(resource)})${write.continuation} SELECT id FROM claimed`,
      ),
    );
    if (!claimed) {
      return false;
    }
    if (
      decision.choice === "approve" &&
      request.actionType === "subscription.reset"
    ) {
      const result = await set(
        consumePersonalCodexRateLimitResetCredit$,
        {
          ...owner,
          modelProviderAccountId: request.arguments.accountId,
          idempotencyKey: row.id,
        },
        signal,
      );
      signal.throwIfAborted();
      if (!("outcome" in result)) {
        return false;
      }
      await set(writeDb$)
        .update(chatActionRequests)
        .set({ outcome: "completed", result: { receipt: result.outcome } })
        .where(ownerCondition(owner, row.id));
    }
    return true;
  },
);
const checkApproval$ = command(
  async (
    { set },
    row: ActionRow,
    view: ActionReview,
    decision: ChatActionDecision,
    signal: AbortSignal,
  ) => {
    if (
      view.request.actionType === "remote.access" &&
      decision.choice === "approve"
    ) {
      const original = row.dialog.actions.find((item) => {
        return item.id === "approve";
      });
      const current = view.dialog.actions.find((item) => {
        return item.id === "approve";
      });
      if (
        !original ||
        !current ||
        (decision.reviewedPolicy ?? original.durations.join(",")) !==
          current.durations.join(",")
      ) {
        return changed;
      }
    }
    if (decision.choice === "approve") {
      const type = view.request.actionType;
      const operation =
        type === "remote.access"
          ? "serviceAccess"
          : type === "connector.account"
            ? "accountAccess"
            : type === "connector.permission"
              ? "connectorPermissions"
              : null;
      if (operation) {
        const denied = await set(checkReverification$, operation);
        signal.throwIfAborted();
        if (denied) {
          return denied;
        }
      }
    }
    return undefined;
  },
);
const openAction$ = command(
  async (
    { get, set },
    { row, view, authorization }: LoadedChatAction,
    signal: AbortSignal,
  ) => {
    const owner = get(organizationAuthContext$);
    if (view.request.actionType === "connector.authorize") {
      if (!authorization) {
        return changed;
      }
      const result = await set(
        openConnectorAction$,
        view.request.arguments.attemptId,
        authorization,
        signal,
      );
      signal.throwIfAborted();
      return result.status === 200
        ? { status: 202 as const, body: { url: result.body.authorizationUrl } }
        : result;
    }
    if (view.request.actionType === "channel.connect") {
      const url = await set(
        openChannelAction$,
        row,
        view.request.arguments.channel,
        signal,
      );
      signal.throwIfAborted();
      return url ? { status: 202 as const, body: { url } } : changed;
    }
    if (view.request.actionType === "wallet.connect") {
      const result = await settle(
        set(startWalletOAuth$, owner, signal, row.id),
        signal,
      );
      signal.throwIfAborted();
      if (!result.ok) {
        if (
          result.error instanceof LinkWalletError &&
          result.error.status === 409
        ) {
          return conflict(result.error.message);
        }
        throw result.error;
      }
      return { status: 202 as const, body: { url: result.value.url } };
    }
    if (
      view.request.actionType !== "wallet.approval" ||
      row.id !== view.request.arguments.requestId
    ) {
      return changed;
    }
    const spend = await set(getWalletSpend$, owner, row.id, false, signal);
    signal.throwIfAborted();
    const url = spend.approvalUrl ?? spend.action?.url;
    return url
      ? { status: 202 as const, body: { url: linkActionUrl(url) } }
      : changed;
  },
);
const respondAction$ = command(
  async (
    { get, set },
    row: ActionRow,
    view: ActionReview,
    decision: Extract<ChatActionDecision, { choice: "respond" }>,
    signal: AbortSignal,
  ) => {
    const owner = get(organizationAuthContext$);
    if (view.request.actionType !== "mcp.elicitation" || !row.chatThreadId) {
      return changed;
    }
    const { payload, elicitationId } = view.request.arguments;
    const { answer, token } = decision;
    if ("confirmation" in payload) {
      if (!token) {
        return changed;
      }
      const result = await set(
        answerToolForm$,
        {
          orgId: owner.orgId,
          userId: owner.userId,
          chatThreadId: row.chatThreadId,
        },
        {
          requestId: elicitationId,
          grant: payload.grant,
          token,
          answer,
        },
        signal,
        row,
      );
      signal.throwIfAborted();
      if (result.status === 403 || result.status === 400) {
        return result;
      }
      return result.status === 200;
    }
    if (
      answer.action === "accept" &&
      !validateElicitationContent(payload.requestedSchema, answer.content).valid
    ) {
      return changed;
    }
    const resumePrompt = formatElicitationIntentMessage({
      ...answer,
      elicitationId,
      title: payload.title,
      source: payload.source,
      requestedSchema: payload.requestedSchema,
    });
    const write = await set(
      decisionWrite$,
      { ...row, resumePrompt },
      { choice: "respond", answer },
      signal,
    );
    signal.throwIfAborted();
    if (!write) {
      return changed;
    }
    const guard = sql`EXISTS (SELECT 1 FROM ${mcpElicitations} WHERE id=${elicitationId} AND chat_thread_id=${row.chatThreadId} AND user_id=${owner.userId} AND org_id=${owner.orgId} AND expires_at>statement_timestamp())`;
    return (
      parseRawRows(
        object({ id: uuid() }),
        await set(writeDb$).execute(
          sql`WITH claimed AS (${write.claim(guard)})${write.continuation} SELECT id FROM claimed`,
        ),
      ).length === 1
    );
  },
);
const submitBatch$ = command(
  async (
    { set },
    current: LoadedChatAction,
    decision: Extract<ChatActionDecision, { choice: "respond" }>,
    signal: AbortSignal,
  ) => {
    const submitted = await set(submitDriveUpload$, current, decision, signal);
    signal.throwIfAborted();
    if (!submitted) {
      return changed;
    }
    const accepted = await set(
      loadChatAction$,
      current.row,
      current.row.id,
      signal,
    );
    signal.throwIfAborted();
    return actionResponse(accepted);
  },
);

const continueAttachmentAction$ = command(
  async (
    { set },
    row: ActionRow,
    authorizedConnectionId: string | undefined,
    signal: AbortSignal,
  ) => {
    if (!row.chatThreadId) {
      return changed;
    }
    const result = await set(
      submitAttachments$,
      { threadId: row.chatThreadId, sourceEventId: row.id },
      { authorizedConnectionId },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === 200) {
      // Reading the requested message may reveal that consent was revoked.
      return httpError(
        409,
        "GMAIL_CONNECTION_REQUIRED",
        "Connect the requested Gmail account to continue.",
      );
    }
    // The installed decision clients support permission and conflict errors.
    // Preserve the cause without expanding their set of response statuses.
    if (result.status === 402 || result.status === 503) {
      const { code, message } = result.body.error;
      return httpError(result.status === 402 ? 403 : 409, code, message);
    }
    if (result.status !== 201) {
      return result;
    }
    // The attachment service already committed and dispatched the file input.
    const saved = await set(loadChatAction$, row, row.id, signal);
    if (saved?.view.status === "approved") {
      await set(publishChatActionResolvedSafely$, row, {
        actionId: row.id,
        status: saved.view.status,
      });
      signal.throwIfAborted();
      return { status: 200 as const, body: publicView(saved.view) };
    }
    return changed;
  },
);

const publishDecision$ = command(
  async ({ set }, { row, view }: LoadedChatAction, signal: AbortSignal) => {
    await set(publishChatActionResolvedSafely$, row, {
      actionId: row.id,
      status: view.status,
    });
    signal.throwIfAborted();
    if (!row.chatThreadId) {
      return;
    }
    if (view.continued) {
      await set(dispatchChatAction$, row.orgId, row.chatThreadId, signal);
      signal.throwIfAborted();
    }
    if (row.actionType === "drive.upload") {
      await set(notifyDriveUpload$, row, row.id);
    } else {
      await set(publishChatThreadDetailChangedSafely$, row, row.chatThreadId);
    }
  },
);

const decide$ = command(async ({ get, set }, signal: AbortSignal) => {
  set(setResHeader$, "Cache-Control", "no-store");
  const { actionId } = get(pathParamsOf(chatActionsContract.decide));
  const body = await get(bodyResultOf(chatActionsContract.decide));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const owner = get(organizationAuthContext$);
  const current = await set(loadChatAction$, owner, actionId, signal);
  signal.throwIfAborted();
  if (!current) {
    return missing;
  }
  const { row, view } = current;
  const decision = body.data;
  if (row.outcome) {
    return { status: 200 as const, body: publicView(view) };
  }
  if (!validChoice(view, decision)) {
    return changed;
  }
  if (decision.choice === "approve") {
    const denied = await set(checkApproval$, row, view, decision, signal);
    signal.throwIfAborted();
    if (denied) {
      return denied;
    }
  }
  if (decision.choice === "open") {
    return set(openAction$, current, signal);
  }
  if (
    decision.choice === "continue" &&
    view.request.actionType === "gmail.attachment"
  ) {
    return set(
      continueAttachmentAction$,
      row,
      decision.authorizedConnectionId,
      signal,
    );
  }
  if (decision.choice === "respond" && row.actionType === "drive.upload") {
    return set(submitBatch$, current, decision, signal);
  }
  const won =
    decision.choice === "workspace" &&
    view.request.actionType === "google.workspace"
      ? await set(
          approveWorkspace$,
          row,
          { request: view.request, dialog: view.dialog },
          decision,
          signal,
        )
      : decision.choice === "respond"
        ? await set(respondAction$, row, view, decision, signal)
        : await set(commit$, row, view, decision, signal);
  if (typeof won !== "boolean") {
    return won;
  }
  signal.throwIfAborted();
  const final = await set(loadChatAction$, owner, actionId, signal);
  signal.throwIfAborted();
  if (!final?.row.outcome) {
    return changed;
  }
  if (won) {
    await set(publishDecision$, final, signal);
  }
  return { status: 200 as const, body: publicView(final.view) };
});

export const chatActionsRoutes: readonly RouteEntry[] = [
  {
    route: chatActionsContract.create,
    handler: authRoute(
      {
        ...ownerAuth,
        agentAccess: true,
        acceptAnySandboxCapability: true,
        accept: ["session", "agent", "sandbox", "pat"],
      },
      create$,
    ),
  },
  {
    route: chatActionsContract.workspaceAccess,
    handler: authRoute(ownerAuth, readWorkspaceAccess$),
  },
  {
    route: chatActionsContract.toolConfirmation,
    handler: authRoute(ownerAuth, readToolConfirmation$),
  },
  { route: chatActionsContract.get, handler: authRoute(ownerAuth, read$) },
  { route: chatActionsContract.decide, handler: authRoute(ownerAuth, decide$) },
];
