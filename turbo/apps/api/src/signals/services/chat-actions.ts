import { driveUploadDialog$, currentDriveDialog$ } from "./drive-upload-action";
import {
  historyDialog,
  triggerSummary,
  permissionWarning,
  channelName,
} from "./chat-action-receipt";
import { approvalCopy, type ApprovalCopy } from "./chat-action-copy";
import { orgMembersMetadata } from "@okouai/db/runtime/org-members-metadata";
import { orgCustomConnectors } from "@okouai/db/schema/org-custom-connector";
import { workspaceReview$, admittedWorkspaceAction$ } from "./workspace-review";
import type { PendingConnectorAuthorization } from "@okouai/api-contracts/contracts/connector-accounts";
import { isDeepStrictEqual } from "node:util";
import { mcpElicitationInvocationSchema } from "@okouai/api-contracts/contracts/mcp-elicitation-schemas";
import { decryptPersistentSecretValue } from "./crypto.utils";
import { teamsFileActionTarget$ } from "./teams-custom-connector.service";
import { previewConnectorAuthorization$ } from "./connector-oauth-confirmation.service";
import { v5 as uuidv5 } from "uuid";
import { canonicalJsonString } from "../../lib/canonical-json";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { linkWalletSpends } from "@okouai/db/schema/link-wallet";
import { command } from "ccstate";
import { and, desc, eq, inArray, isNull, sql, type SQL } from "drizzle-orm";
import { boolean, coerce, object, uuid } from "zod";
import {
  chatActionSchema,
  chatActionDialogSchema,
  type ChatAction,
  type ChatActionDialog,
  type ChatActionView,
  type CreateChatAction,
} from "@okouai/api-contracts/contracts/chat-actions";
import { userPermissionGrantExpiresInSchema } from "@okouai/api-contracts/validators/user-permission-grants";
import {
  matchesRemoteScope,
  remoteApprovalScope,
} from "@okouai/api-contracts/validators/remote-device-approval";
import type { ComputerAccessDuration } from "@okouai/api-contracts/validators/computer-access";
import type { ActionArguments } from "@okouai/db/jsonb-contracts/chat-action-request";
import { chatActionRequests as actions } from "@okouai/db/schema/chat-action-request";
import { activeAgentRuns as runs } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { connectors } from "@okouai/db/runtime/connector";
import { mailDrafts, mailDraftBatches } from "@okouai/db/schema/mail-draft";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import type { AuthContext } from "../../types/auth";
import { env } from "../../lib/env";
import { now } from "../../lib/time";
import { parseRawRows } from "../../lib/db-raw-rows";
import { db$, writeDb$ } from "../external/db";
import { publishChatActionCreatedSafely$ } from "../external/realtime";
import { organizationAuthContext$ } from "../auth/auth-context";
import { activeAgentRun$ } from "../auth/remote";
import {
  addApprovalContext,
  remoteDetails,
  permissionGroups,
} from "./chat-action-groups";
import { readRemoteDeviceDirectory$ } from "./remote-device-directory";
import { computerAccessPolicy$ } from "./computer-access-limit";
import { readPersonalSubscriptions$ } from "./personal-subscription-read";
import { accountGuard, checkPermissions$ } from "./chat-action-grants";
import {
  ownerCondition,
  sourceQuery,
  supportsActionContinuation,
  type ActionOwner,
  type ActionRow,
} from "./chat-action-continuation";

function approval(
  title: string,
  description: string,
  details: string[],
  durations: ComputerAccessDuration[] = [],
  reviewRequired = false,
): ChatActionDialog {
  return {
    title,
    description,
    details,
    reviewRequired,
    actions: [{ id: "approve", durations }, { id: "deny" }],
  };
}
function review(title: string, description: string): ChatActionDialog {
  return { title, description, details: [], reviewRequired: true, actions: [] };
}
const memberDurations = userPermissionGrantExpiresInSchema.options;

const remoteAccessDialog$ = command(
  async (
    { get, set },
    owner: ActionOwner,
    request: Extract<ChatAction, { actionType: "remote.access" }>,
    signal: AbortSignal,
    {
      grouped,
      copy = approvalCopy(),
    }: { grouped?: boolean; copy?: ApprovalCopy },
  ): Promise<ChatActionDialog | undefined> => {
    const directory = await set(
      readRemoteDeviceDirectory$,
      owner,
      undefined,
      signal,
    );
    signal.throwIfAborted();
    const devices = new Map<string, (typeof directory)[number]>();
    const items = request.arguments.items;
    for (const item of items) {
      const device = directory.find((d) => {
        return d.id === item.deviceId;
      });
      const scope = device && remoteApprovalScope(device, item.service);
      if (
        !device ||
        !scope ||
        !matchesRemoteScope(item, scope.services) ||
        scope.services.some((p) => {
          return p.action === "deny";
        })
      ) {
        return;
      }
      devices.set(device.id, device);
    }
    const { durations } = await get(computerAccessPolicy$);
    signal.throwIfAborted();
    const scope = remoteDetails(items, devices, copy);
    // Store one display name per request item. History never consults the live directory.
    const details: string[] = grouped ? [copy.scope] : [];
    if (!grouped) {
      for (const item of items) {
        details.push(devices.get(item.deviceId)!.displayName);
      }
    }
    return {
      ...approval(scope.title, scope.description, details, durations, true),
      ...(grouped ? { groups: scope.groups } : {}),
    };
  },
);

const connectorPermissionDialog$ = command(
  async (
    { set },
    owner: ActionOwner,
    request: Extract<ChatAction, { actionType: "connector.permission" }>,
    signal: AbortSignal,
    grouped?: boolean,
  ): Promise<ChatActionDialog | undefined> => {
    if (!(await set(checkPermissions$, owner, request, signal))) {
      return;
    }
    const details = request.arguments.items.map((i) => {
      return `${i.connectorSlug} · ${i.permission}`;
    });
    const batch = request.arguments.items.length > 1;
    const warnings = permissionWarning(request.arguments.items);
    const dialog = approval(
      batch
        ? "Allow " + details.length + " connector permissions together?"
        : "Allow " + details[0] + "?",
      "Applies across all chats and accounts for each connector.",
      [...warnings, ...(batch && !grouped ? details : [])],
      memberDurations,
      true,
    );
    if (grouped && batch) {
      dialog.groups = permissionGroups(request.arguments.items);
    }
    return dialog;
  },
);

const connectorAccountDialog$ = command(
  async (
    { get },
    owner: ActionOwner,
    request: Extract<ChatAction, { actionType: "connector.account" }>,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    const [account] = await get(db$)
      .select({
        name: connectors.displayName,
        slug: connectors.connectorSlug,
        username: connectors.externalUsername,
        custom: orgCustomConnectors.displayName,
      })
      .from(connectors)
      .leftJoin(
        orgCustomConnectors,
        and(
          eq(orgCustomConnectors.id, connectors.customConnectorId),
          eq(orgCustomConnectors.orgId, owner.orgId),
        ),
      )
      .where(accountGuard(owner, request));
    signal.throwIfAborted();
    if (!account) {
      return;
    }
    return approval(
      "Allow access to " +
        (account.slug ?? account.custom ?? "this service") +
        "?",
      "Account access applies to all chats. Switching accounts is separate.",
      [
        ...new Set(
          [account.name, account.username].filter((name): name is string => {
            return Boolean(name);
          }),
        ),
      ],
      memberDurations,
      true,
    );
  },
);

// A deleted draft closes review, but only the send receipt can report success
// or queue a continuation. Never infer a send from a missing draft.
const emailReviewDialog$ = command(
  async (
    { get },
    owner: ActionOwner,
    request: Extract<ChatAction, { actionType: "email.review" }>,
    {
      threadId,
      includeProgress,
    }: { threadId: string | null; includeProgress?: boolean },
    signal: AbortSignal,
  ): Promise<{ dialog: ChatActionDialog; closed: boolean } | undefined> => {
    const owned = and(
      eq(chatThreads.userId, owner.userId),
      eq(chatThreads.orgId, owner.orgId),
      eq(chatThreads.archived, false),
      threadId ? eq(chatThreads.id, threadId) : undefined,
    );
    const args = request.arguments;
    if ("batchId" in args) {
      const [batch] = await get(db$)
        .select({
          title: mailDraftBatches.title,
          ids: mailDraftBatches.mailDraftIds,
          thread: mailDraftBatches.chatThreadId,
        })
        .from(mailDraftBatches)
        .innerJoin(
          chatThreads,
          eq(chatThreads.id, mailDraftBatches.chatThreadId),
        )
        .where(and(eq(mailDraftBatches.id, args.batchId), owned));
      signal.throwIfAborted();
      if (!batch) {
        return;
      }
      const summary = batch.title + " · " + batch.ids.length + " drafts";
      const dialog = review("Review email drafts", summary);
      let closed = false;
      if (includeProgress) {
        const drafts = await get(db$)
          .select({ status: mailDrafts.status })
          .from(mailDrafts)
          .where(
            and(
              eq(mailDrafts.chatThreadId, batch.thread),
              inArray(mailDrafts.id, batch.ids),
            ),
          );
        signal.throwIfAborted();
        let sent = 0;
        let removed = 0;
        for (const draft of drafts) {
          if (draft.status === "sent") {
            sent++;
          }
          if (draft.status === "deleted" || draft.status === "trashed") {
            removed++;
          }
        }
        const remaining = batch.ids.length - sent - removed;
        if (removed > 0 && remaining === 0) {
          closed = true;
          dialog.title = "Email review closed";
        }
        if (sent || removed) {
          dialog.description =
            summary +
            " · " +
            sent +
            " sent · " +
            removed +
            " removed · " +
            remaining +
            " unresolved";
        }
      }
      return { dialog, closed };
    }
    const [draft] = await get(db$)
      .select({
        subject: mailDrafts.subject,
        provider: mailDrafts.provider,
        status: mailDrafts.status,
      })
      .from(mailDrafts)
      .innerJoin(chatThreads, eq(chatThreads.id, mailDrafts.chatThreadId))
      .where(and(eq(mailDrafts.id, args.draftId), owned));
    signal.throwIfAborted();
    if (!draft) {
      return;
    }
    const closed = draft.status === "deleted" || draft.status === "trashed";
    return {
      closed,
      dialog: review(
        closed ? "Email draft removed" : "Review email draft",
        [draft.provider === "gmail" ? "Gmail" : "Outlook", draft.subject]
          .filter(Boolean)
          .join(" · "),
      ),
    };
  },
);

function connectorAuthorizeDialog(
  pending?: PendingConnectorAuthorization,
): ChatActionDialog | undefined {
  if (!pending) {
    return;
  }
  return {
    ...review(
      "Connect account",
      "Verify the account and requested scopes before continuing.",
    ),
    connectorTarget: pending.target,
    details: [pending.connector, ...pending.scopes],
    actions: [{ id: "open" }],
  };
}

const connectorConnectDialog$ = command(
  async (
    { get },
    owner: ActionOwner,
    request: Extract<ChatAction, { actionType: "connector.connect" }>,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    const { connectorSlug, connectionId } = request.arguments;
    if (connectorSlug.startsWith("custom:") && !connectionId) {
      return;
    }
    let label = connectorSlug;
    if (connectionId) {
      const [account] = await get(db$)
        .select({
          name: connectors.displayName,
          username: connectors.externalUsername,
          custom: orgCustomConnectors.displayName,
        })
        .from(connectors)
        .leftJoin(
          orgCustomConnectors,
          and(
            eq(orgCustomConnectors.id, connectors.customConnectorId),
            eq(orgCustomConnectors.orgId, owner.orgId),
          ),
        )
        .where(
          and(
            eq(connectors.id, connectionId),
            eq(connectors.userId, owner.userId),
            eq(connectors.orgId, owner.orgId),
            connectorSlug.startsWith("custom:")
              ? eq(connectors.customConnectorId, connectorSlug.slice(7))
              : eq(connectors.connectorSlug, connectorSlug),
          ),
        );
      signal.throwIfAborted();
      if (!account) {
        return;
      }
      label = [
        account.custom ??
          (connectorSlug.startsWith("custom:")
            ? "Custom connector"
            : connectorSlug),
        account.name,
        account.username,
      ]
        .filter(Boolean)
        .join(" · ");
    }
    return review(
      (connectionId ? "Reconnect " : "Connect ") + label,
      "Review the account and complete sign-in.",
    );
  },
);

const mcpElicitationDialog$ = command(
  async (
    { get },
    owner: ActionOwner,
    request: Extract<ChatAction, { actionType: "mcp.elicitation" }>,
    threadId: string | null,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    if (!threadId) {
      return;
    }
    const [row] = await get(db$)
      .select({ encryptedInvocation: mcpElicitations.encryptedInvocation })
      .from(mcpElicitations)
      .where(
        and(
          sql`${mcpElicitations.expiresAt}>statement_timestamp()`,
          eq(mcpElicitations.id, request.arguments.elicitationId),
          eq(mcpElicitations.chatThreadId, threadId),
          eq(mcpElicitations.orgId, owner.orgId),
          eq(mcpElicitations.userId, owner.userId),
        ),
      );
    signal.throwIfAborted();
    const { payload } = request.arguments;
    if (row && !("confirmation" in payload)) {
      const plaintext = await decryptPersistentSecretValue(
        row.encryptedInvocation,
        owner,
      );
      signal.throwIfAborted();
      const invocation = mcpElicitationInvocationSchema.safeParse(
        JSON.parse(plaintext),
      ).data;
      if (
        !invocation ||
        invocation.title !== payload.title ||
        invocation.message !== payload.message ||
        !isDeepStrictEqual(invocation.requestedSchema, payload.requestedSchema)
      ) {
        return;
      }
    }
    return row
      ? {
          ...review(
            "confirmation" in payload
              ? "Review tool access"
              : "Review tool input",
            "confirmation" in payload
              ? payload.grant
                ? payload.grant.slug +
                  " · " +
                  payload.grant.toolName +
                  " · All accounts and chats in this workspace"
                : "Review the provider's request before continuing."
              : [payload.source, payload.title ?? payload.message]
                  .filter(Boolean)
                  .join(" · "),
          ),
          actions: [{ id: "respond" }],
        }
      : undefined;
  },
);

const subscriptionResetDialog$ = command(
  async (
    { set },
    owner: ActionOwner,
    request: Extract<ChatAction, { actionType: "subscription.reset" }>,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    const { modelProviders } = await set(
      readPersonalSubscriptions$,
      { ...owner, accountId: request.arguments.accountId },
      signal,
    );
    signal.throwIfAborted();
    const account = modelProviders.find((a) => {
      return a.id === request.arguments.accountId;
    });
    if (
      account?.type !== "codex-oauth-token" ||
      account.needsReconnect ||
      !account.subscriptionResetSupported ||
      !account.subscriptionResetCredits
    ) {
      return;
    }
    const details = ["Remaining resets: " + account.subscriptionResetCredits];
    if (!account.hideAccountIdentity) {
      if (account.accountEmail) {
        details.unshift(account.accountEmail);
      }
      if (account.workspaceName) {
        details.push(account.workspaceName);
      }
    }
    for (const [name, window] of [
      ["5h", account.subscriptionUsage?.fiveHour],
      ["Weekly", account.subscriptionUsage?.weekly],
    ] as const) {
      if (typeof window?.remainingPercent === "number") {
        details.push(name + " remaining: " + window.remainingPercent + "%");
      }
      if (window?.resetAt) {
        details.push(name + " renews: " + window.resetAt);
      }
    }
    if (account.subscriptionResetCreditsNextExpiresAt) {
      details.push(
        "Next reset credit expires: " +
          account.subscriptionResetCreditsNextExpiresAt,
      );
    }
    return approval(
      "Reset Codex usage?",
      "This uses one reset credit.",
      details,
      [],
      true,
    );
  },
);

const walletApprovalDialog$ = command(
  async (
    { get },
    owner: ActionOwner,
    request: Extract<ChatAction, { actionType: "wallet.approval" }>,
    threadId: string | null,
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    if (!threadId) {
      return;
    }
    const [spend] = await get(db$)
      .select()
      .from(linkWalletSpends)
      .where(
        and(
          eq(linkWalletSpends.id, request.arguments.requestId),
          eq(linkWalletSpends.orgId, owner.orgId),
          eq(linkWalletSpends.userId, owner.userId),
        ),
      );
    signal.throwIfAborted();
    if (
      !spend ||
      (spend.approvalThreadId && spend.approvalThreadId !== threadId)
    ) {
      return;
    }
    return {
      ...review(
        "Review " + (spend.test ? "test " : "") + "purchase on Link",
        (spend.amount / 100).toFixed(2) +
          " " +
          spend.currency.toUpperCase() +
          " · " +
          spend.merchantName,
      ),
      details: [spend.merchantUrl, "Approval does not confirm payment."],
      actions: [{ id: "open" }],
    };
  },
);

function threadDialog(
  request: Extract<
    ChatAction,
    { actionType: "gmail.attachment" | "gmail.trigger" | "wallet.connect" }
  >,
  threadId: string | null,
  grouped?: boolean,
): ChatActionDialog | undefined {
  switch (request.actionType) {
    case "gmail.attachment": {
      if (!threadId) {
        return;
      }
      const { filenames, sender } = request.arguments;
      const dialog: ChatActionDialog = {
        ...review(
          "Review Gmail attachments",
          grouped ? "From " + sender : filenames.join(", "),
        ),
        actions: [{ id: "continue" }],
      };
      if (!grouped) {
        return dialog;
      }
      return {
        ...dialog,
        groups: [
          {
            type: "group",
            title:
              filenames.length === 1
                ? "1 attachment"
                : filenames.length + " attachments",
            icon: "file",
            previewCount: 4,
            items: filenames.map((label) => {
              return { label };
            }),
          },
        ],
      };
    }
    case "gmail.trigger": {
      return threadId
        ? review(
            "Review recurring Gmail automation",
            triggerSummary(request.arguments),
          )
        : undefined;
    }
    case "wallet.connect": {
      return threadId
        ? {
            ...review(
              "Connect Link wallet",
              "Wallet connection only. Each purchase requires separate approval.",
            ),
            actions: [{ id: "open" }],
          }
        : undefined;
    }
  }
}

const actionDialog$ = command(
  async (
    { set },
    owner: ActionOwner,
    request: ChatAction,
    {
      threadId,
      grouped,
      copy,
      authorization,
    }: {
      threadId: string | null;
      grouped?: boolean;
      copy?: ApprovalCopy;
      authorization?: PendingConnectorAuthorization;
    },
    signal: AbortSignal,
  ): Promise<ChatActionDialog | undefined> => {
    switch (request.actionType) {
      case "remote.access": {
        return set(remoteAccessDialog$, owner, request, signal, {
          grouped,
          copy,
        });
      }
      case "connector.permission": {
        return set(connectorPermissionDialog$, owner, request, signal, grouped);
      }
      case "connector.account": {
        return set(connectorAccountDialog$, owner, request, signal);
      }
      case "browser.authorize": {
        return threadId
          ? approval(
              "Allow cloud browser access?",
              "Use the cloud browser in this chat.",
              [],
            )
          : undefined;
      }
      case "drive.upload": {
        return set(
          driveUploadDialog$,
          owner,
          request.arguments,
          threadId,
          signal,
        );
      }
      case "email.review": {
        const mail = await set(
          emailReviewDialog$,
          owner,
          request,
          { threadId },
          signal,
        );
        signal.throwIfAborted();
        return mail?.dialog;
      }
      case "connector.authorize": {
        return connectorAuthorizeDialog(authorization);
      }
      case "connector.connect": {
        return set(connectorConnectDialog$, owner, request, signal);
      }
      case "channel.connect": {
        return {
          ...review(
            "Connect " + channelName(request.arguments.channel),
            "Open settings and confirm the connection to continue.",
          ),
          actions: [{ id: "open" }],
        };
      }
      case "bank.access": {
        return threadId
          ? {
              ...review(
                "Review read-only bank access",
                request.arguments.reason,
              ),
              details: [
                "Choose accounts and a duration, then continue the task.",
              ],
              actions: [{ id: "continue" }],
            }
          : undefined;
      }
      case "mcp.elicitation": {
        return set(mcpElicitationDialog$, owner, request, threadId, signal);
      }
      case "subscription.reset": {
        return set(subscriptionResetDialog$, owner, request, signal);
      }
      case "google.workspace": {
        return set(workspaceReview$, owner, threadId, request, signal);
      }
      case "wallet.approval": {
        return set(walletApprovalDialog$, owner, request, threadId, signal);
      }
      default: {
        return threadDialog(request, threadId, grouped);
      }
    }
  },
);

const actionSource$ = command(
  async ({ get }, owner: ActionOwner, runId: string, signal: AbortSignal) => {
    const [source] = await get(db$)
      .select({
        chatThreadId: chatEvents.chatThreadId,
        sourceInputEventId: chatEvents.id,
        contextType: chatEvents.contextType,
      })
      .from(runs)
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.runId, runs.runId),
          eq(chatEvents.chatThreadId, runs.chatThreadId),
        ),
      )
      .where(
        and(
          eq(runs.runId, runId),
          eq(runs.orgId, owner.orgId),
          eq(runs.userId, owner.userId),
          eq(runs.status, "running"),
          eq(chatEvents.orgId, owner.orgId),
          eq(chatEvents.userId, owner.userId),
          inArray(chatEvents.eventType, [
            "input.prompt",
            "input.automation",
            "input.budget",
          ]),
        ),
      )
      .orderBy(desc(chatEvents.seqId))
      .limit(1);
    signal.throwIfAborted();
    return source;
  },
);

type Source = Pick<ActionRow, "chatThreadId" | "sourceInputEventId">;
type Spend = { id: string; expiresAt: string; autoContinue: boolean };
function continuationPlan(
  source: Source,
  input: CreateChatAction,
  spend?: Spend,
) {
  const { request } = input;
  if (request.actionType === "google.workspace") {
    return { resume: false, mode: "explicit" };
  }
  const resume =
    source.chatThreadId &&
    request.actionType !== "subscription.reset" &&
    (input.resumePrompt ||
      request.actionType === "remote.access" ||
      request.actionType === "browser.authorize" ||
      request.actionType === "bank.access");
  const mode = spend
    ? spend.autoContinue
      ? "approved"
      : "never"
    : request.actionType.startsWith("gmail.")
      ? "approved"
      : request.actionType === "mcp.elicitation"
        ? "decided"
        : !resume
          ? "never"
          : request.actionType === "bank.access"
            ? "explicit"
            : "approved";
  return { resume, mode };
}

// A tool invocation has exactly one form. Repeating mail link generation
// for the same source reuses an active review. After expiry a new explicit
// request has a different identity and cannot revive the previous URL.
const issuanceKey$ = command(
  async (
    { get },
    owner: ActionOwner,
    input: CreateChatAction,
    source: Source,
    signal: AbortSignal,
  ) => {
    const { request, resumePrompt } = input;
    if (request.actionType === "mcp.elicitation") {
      return uuidv5("mcp.elicitation", request.arguments.elicitationId);
    }
    if (
      request.actionType === "google.workspace" &&
      source.sourceInputEventId
    ) {
      return uuidv5(canonicalJsonString(request), source.sourceInputEventId);
    }
    if (request.actionType !== "email.review") {
      return;
    }
    const review = request.arguments;
    const sourceId = resumePrompt ? source.sourceInputEventId : null;
    const [previous] = await get(db$)
      .select({ id: actions.id })
      .from(actions)
      .where(
        and(
          eq(actions.orgId, owner.orgId),
          eq(actions.userId, owner.userId),
          eq(actions.actionType, "email.review"),
          eq(actions.arguments, review),
          sourceId ? eq(actions.sourceInputEventId, sourceId) : undefined,
          resumePrompt
            ? eq(actions.resumePrompt, resumePrompt)
            : isNull(actions.resumePrompt),
          sql`${actions.expiresAt} <= statement_timestamp()`,
        ),
      )
      .orderBy(desc(actions.expiresAt))
      .limit(1);
    signal.throwIfAborted();
    return uuidv5(
      JSON.stringify([
        "email.review",
        owner.orgId,
        owner.userId,
        resumePrompt ?? null,
        sourceId,
        previous?.id ?? null,
      ]),
      "draftId" in review ? review.draftId : review.batchId,
    );
  },
);
function issuanceConflictClause(actionType: ChatAction["actionType"]) {
  return actionType === "email.review" || actionType === "google.workspace"
    ? sql`DO UPDATE SET id=excluded.id
    WHERE chat_action_requests.org_id=excluded.org_id AND chat_action_requests.user_id=excluded.user_id
    AND chat_action_requests.arguments=excluded.arguments AND chat_action_requests.action_type=excluded.action_type
    AND (excluded.action_type='email.review' OR (chat_action_requests.source_input_event_id=excluded.source_input_event_id AND chat_action_requests.outcome IS NULL))
    AND chat_action_requests.schema_version=1 AND chat_action_requests.expires_at>statement_timestamp()`
    : sql`DO NOTHING`;
}

export const issueChatAction$ = command(
  async (
    { set },
    owner: ActionOwner,
    input: CreateChatAction,
    { source, active, spend }: { source: Source; active: SQL; spend?: Spend },
    signal: AbortSignal,
  ) => {
    let request = input.request;
    let storedArguments: ActionArguments = request.arguments;
    if (request.actionType === "connector.connect") {
      const files = await set(
        teamsFileActionTarget$,
        owner,
        request.arguments,
        signal,
      );
      if (files) {
        request = {
          actionType: "channel.connect",
          arguments: { channel: "teams" },
        };
        storedArguments = { ...request.arguments, teamsFiles: files };
      }
    }
    const dialog = await set(
      actionDialog$,
      owner,
      request,
      { threadId: source.chatThreadId },
      signal,
    );
    signal.throwIfAborted();
    if (!dialog) {
      return;
    }
    // Older APIs validate the issued dialog strictly. Keep agent-authored
    // context separate from the snapshot used to authorize this request.
    const presentation =
      input.presentation && source.chatThreadId ? input.presentation : null;
    const { resume, mode } = continuationPlan(source, input, spend);
    const scope = source.chatThreadId
      ? sql`EXISTS (${sourceQuery({ ...source, ...owner })})`
      : sql`TRUE`;
    const ttl = [
      "browser.authorize",
      "google.workspace",
      "mcp.elicitation",
    ].includes(request.actionType)
      ? 1
      : 24;
    const identity = await set(issuanceKey$, owner, input, source, signal);
    signal.throwIfAborted();
    const conflict = issuanceConflictClause(request.actionType);
    const created = new Date(now()).toISOString();
    const [row] = parseRawRows(
      object({ id: uuid(), inserted: boolean(), expires_at: coerce.date() }),
      await set(writeDb$).execute(sql`
 INSERT INTO ${actions} (id,org_id,user_id,chat_thread_id,source_input_event_id,action_type,arguments,dialog,presentation,resume_on,resume_prompt,created_at,expires_at)
 SELECT coalesce(${spend?.id ?? identity ?? null}::uuid,gen_random_uuid()),${owner.orgId},${owner.userId},${source.chatThreadId}::uuid,${source.sourceInputEventId}::uuid,${request.actionType},${JSON.stringify(storedArguments)}::jsonb,${JSON.stringify(dialog)}::jsonb,${presentation ? JSON.stringify(presentation) : null}::jsonb,${mode},${resume ? (input.resumePrompt ?? null) : null},${created}::timestamptz,coalesce(${spend?.expiresAt ?? null}::timestamptz,${created}::timestamptz+${ttl}::int*interval '1 hour')
 WHERE ${active} AND ${scope} ON CONFLICT (id) ${conflict} RETURNING id, (xmax = 0) AS inserted, expires_at`),
    );
    signal.throwIfAborted();
    if (row?.inserted) {
      await set(publishChatActionCreatedSafely$, owner, {
        actionId: row.id,
        actionType: request.actionType,
        threadId: source.chatThreadId,
        expiresAt: row.expires_at.toISOString(),
      });
    }
    return row
      ? {
          actionId: row.id,
          url: new URL("/actions/" + row.id, env("APP_URL")).href,
        }
      : undefined;
  },
);

function restricted(
  input: CreateChatAction,
  internal: boolean,
  auth: AuthContext & ActionOwner,
) {
  if (input.request.actionType === "drive.upload") {
    return auth.tokenType !== "agent";
  }
  if (input.request.actionType === "remote.access") {
    return (
      auth.tokenType !== "agent" ||
      !auth.capabilities.includes("computer-use:write")
    );
  }
  if (input.request.actionType === "connector.authorize") {
    return true;
  }
  if (input.request.actionType.startsWith("wallet.") && !internal) {
    return true;
  }
  if (
    input.request.actionType === "mcp.elicitation" &&
    "confirmation" in input.request.arguments.payload &&
    !internal
  ) {
    return true;
  }
  return false;
}
export const createChatAction$ = command(
  async (
    { get, set },
    input: CreateChatAction,
    signal: AbortSignal,
    internal?: boolean,
    spend?: { id: string; expiresAt: string; autoContinue: boolean },
  ) => {
    const auth = get(organizationAuthContext$);
    if (restricted(input, internal === true, auth)) {
      return;
    }
    const owner = { orgId: auth.orgId, userId: auth.userId };
    const runId =
      auth.tokenType === "agent" || auth.tokenType === "sandbox"
        ? auth.runId
        : undefined;
    const source = runId
      ? await set(actionSource$, owner, runId, signal)
      : undefined;
    signal.throwIfAborted();
    if (runId && !source) {
      return;
    }
    if (input.request.actionType === "google.workspace") {
      if (
        auth.tokenType !== "agent" ||
        source?.contextType !== "web" ||
        input.resumePrompt
      ) {
        return;
      }
      const admitted = await set(
        admittedWorkspaceAction$,
        input.request,
        signal,
      );
      signal.throwIfAborted();
      if (!admitted) {
        return;
      }
    }
    // A batch can finish writing originals before the callback is queued.
    // Reject an unsupported continuation before offering that delivery.
    if (
      input.resumePrompt &&
      (!source ||
        (input.request.actionType === "drive.upload" &&
          !supportsActionContinuation(source.contextType)))
    ) {
      return;
    }
    return set(
      issueChatAction$,
      owner,
      input,
      {
        source: source ?? { chatThreadId: null, sourceInputEventId: null },
        active: get(activeAgentRun$) ?? sql`TRUE`,
        spend,
      },
      signal,
    );
  },
);

function applyCurrentPolicy(
  status: ChatActionView["status"],
  row: ActionRow,
  request: ChatAction,
  {
    issued,
    dialog,
    copy,
    grouped,
  }: {
    grouped?: boolean;
    issued: ChatActionDialog;
    dialog: ChatActionDialog;
    copy: ApprovalCopy;
  },
) {
  if (status === "pending" && request.actionType === "remote.access") {
    const original = issued.actions.find((item) => {
      return item.id === "approve";
    });
    const current = dialog.actions.find((item) => {
      return item.id === "approve";
    });
    if (!current || !original) {
      return;
    }
    current.durations = current.durations.filter((duration) => {
      return original.durations.includes(duration);
    });
    if (current.durations.length === 0) {
      return;
    }
  }
  if (status !== "pending") {
    historyDialog(row, request, dialog, status, copy);
    dialog.actions = [];
  }
  if (
    status === "pending" &&
    JSON.stringify(dialog.actions) !== JSON.stringify(issued.actions)
  ) {
    dialog.reviewRequired = true;
  }
  if (request.actionType === "remote.access" && !row.chatThreadId) {
    dialog.details.push(copy.external);
  }
  if ((grouped || status !== "pending") && row.presentation !== null) {
    addApprovalContext(dialog, row.presentation, copy.context);
    if (status === "pending" && dialog.groups?.length) {
      dialog.reviewRequired = true;
    }
  }
  return true;
}

function parseIssuedAction(row: ActionRow) {
  const request = chatActionSchema.safeParse({
    actionType: row.actionType,
    arguments:
      row.actionType === "channel.connect" && "teamsFiles" in row.arguments
        ? { channel: row.arguments.channel }
        : row.arguments,
  }).data;
  const issued = chatActionDialogSchema.safeParse(row.dialog).data;
  if (
    !request ||
    !issued ||
    (request.actionType === "connector.authorize" &&
      request.arguments.attemptId !== row.providerAttemptId)
  ) {
    return;
  }
  return { request, issued };
}

// A Link decision can precede settlement. Read the last verified status for
// this purchase without polling Link or re-opening the approval.
const receiptForDisplay$ = command(
  async (
    { get },
    row: ActionRow,
    request: ChatAction,
    signal: AbortSignal,
  ): Promise<ActionRow> => {
    if (
      request.actionType !== "wallet.approval" ||
      row.outcome !== "completed" ||
      request.arguments.requestId !== row.id ||
      !row.result ||
      !("receipt" in row.result) ||
      !["approved", "submitted"].includes(row.result.receipt)
    ) {
      return row;
    }
    const [spend] = await get(db$)
      .select({ status: linkWalletSpends.status })
      .from(linkWalletSpends)
      .where(
        and(
          eq(linkWalletSpends.id, row.id),
          eq(linkWalletSpends.orgId, row.orgId),
          eq(linkWalletSpends.userId, row.userId),
        ),
      );
    signal.throwIfAborted();
    if (
      !spend ||
      ![
        "submitted",
        "succeeded",
        "failed",
        "canceled",
        "expired",
        "denied",
      ].includes(spend.status)
    ) {
      return row;
    }
    return { ...row, result: { receipt: spend.status } };
  },
);
export interface LoadedChatAction {
  readonly row: ActionRow;
  readonly view: ActionReview;
  readonly authorization?: PendingConnectorAuthorization;
}

export type ActionReview = Omit<ChatActionView, "request" | "dialog"> & {
  request: ChatAction;
  dialog: ChatActionDialog;
};

export const loadChatAction$ = command(
  async (
    { get, set },
    owner: ActionOwner,
    id: string,
    signal: AbortSignal,
    grouped?: boolean,
  ): Promise<LoadedChatAction | undefined> => {
    const [loaded] = await get(db$)
      .select({ action: actions, locale: orgMembersMetadata.locale })
      .from(actions)
      .leftJoin(
        orgMembersMetadata,
        and(
          eq(orgMembersMetadata.userId, actions.userId),
          eq(orgMembersMetadata.orgId, actions.orgId),
        ),
      )
      .where(ownerCondition(owner, id));
    signal.throwIfAborted();
    if (!loaded || loaded.action.schemaVersion !== 1) {
      return;
    }
    const row = loaded.action;
    const copy = approvalCopy(loaded.locale);
    const parsed = parseIssuedAction(row);
    if (!parsed) {
      return;
    }
    const { request, issued } = parsed;
    if (row.chatThreadId) {
      const [source] = await get(db$)
        .select({ id: chatEvents.id })
        .from(chatEvents)
        .where(
          and(
            eq(chatEvents.id, row.sourceInputEventId ?? ""),
            sql`EXISTS (${sourceQuery(row)})`,
          ),
        );
      signal.throwIfAborted();
      if (!source) {
        return;
      }
    }
    const status =
      row.outcome ?? (row.expiresAt.getTime() <= now() ? "expired" : "pending");
    // Keep the verified attempt on the server for the decision. Only the
    // display target belongs in the public dialog.
    const authorization =
      status === "pending" && request.actionType === "connector.authorize"
        ? await set(
            previewConnectorAuthorization$,
            request.arguments.attemptId,
            signal,
          )
        : undefined;
    signal.throwIfAborted();
    let dialog = issued;
    let closed = false;
    if (request.actionType === "drive.upload") {
      const drive = await set(currentDriveDialog$, row, issued, signal);
      signal.throwIfAborted();
      if (!drive) {
        return;
      }
      dialog = drive;
    } else if (status === "pending") {
      if (request.actionType === "email.review") {
        const mail = await set(
          emailReviewDialog$,
          owner,
          request,
          { threadId: row.chatThreadId, includeProgress: true },
          signal,
        );
        signal.throwIfAborted();
        if (!mail) {
          return;
        }
        dialog = mail.dialog;
        closed = mail.closed;
      } else {
        const live = await set(
          actionDialog$,
          owner,
          request,
          {
            threadId: row.chatThreadId,
            grouped: grouped || request.actionType === "remote.access",
            copy,
            authorization,
          },
          signal,
        );
        signal.throwIfAborted();
        if (!live) {
          return;
        }
        dialog = live;
      }
    }
    const displayRow = await set(receiptForDisplay$, row, request, signal);
    signal.throwIfAborted();
    if (
      !applyCurrentPolicy(status, displayRow, request, {
        issued,
        dialog,
        copy,
        grouped,
      })
    ) {
      return;
    }
    return {
      row,
      authorization,
      view: {
        actionId: id,
        request,
        schemaVersion: 1,
        threadId: row.chatThreadId,
        expiresAt: row.expiresAt.toISOString(),
        status: closed ? "cancelled" : status,
        continued: row.continuationEventId !== null,
        dialog,
      },
    };
  },
);
