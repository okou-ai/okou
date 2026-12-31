import { completeGmailAction$ } from "../services/gmail-actions";
import { pinGmailAutomations$ } from "../services/gmail-automation-account.service";
import { GMAIL_MAILBOX_REQUIRED } from "@okouai/api-contracts/validators/gmail-trigger";
import {
  gmailTriggerInput,
  loadGmailTriggerCard$,
  triggerMailboxAddress,
} from "./gmail-trigger-card";
import { gmailTriggerAccounts$ } from "../services/gmail-trigger-mailbox.service";
import { setResHeader$ } from "../context/hono";
import { command } from "ccstate";
import {
  GMAIL_LABEL_NOT_FOUND_ERROR_CODE,
  workflowAutomationsContract,
} from "@okouai/api-contracts/contracts/workflows";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { workflows } from "@okouai/db/schema/workflow";
import { and, eq, isNotNull } from "drizzle-orm";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { workflowRoute, workflowAsSkills$ } from "./workflow-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { db$ } from "../external/db";
import {
  autonomyBudgetExhausted,
  badRequestMessage,
  conflict,
  notFound,
  teamRequired,
} from "../../lib/error";
import { maxAutonomyBudget$ } from "../autonomy-budget-limit";
import { childAutonomyBudget } from "../services/autonomy-budget.service";
import type { WorkflowMember } from "../services/workflow-data.service";
import { visibleWorkflowCondition } from "../services/workflow-visibility";
import {
  createWorkflowAutomation$,
  deleteWorkflowAutomation$,
  disableWorkflowAutomation$,
  enableWorkflowAutomation$,
  getWorkflowAutomation$,
  listThreadBoundWorkflowAutomations$,
  listWorkspaceWorkflowAutomations$,
  loadWorkflowAutomations$,
  publishThreadBoundWorkflowAutomationChanged$,
  revealWorkflowWebhookSecret$,
  updateWorkflowAutomation$,
  type AutomationResult,
} from "../services/workflow-automation.service";
import { runOwnedWorkflowAutomationNow$ } from "../services/workflow-automation-manual-run.service";
import type { RouteEntry, SignalRouteHandler } from "../route-entry";

function memberFromAuth(auth: {
  readonly userId: string;
  readonly orgRole?: string | null;
}): WorkflowMember {
  return { userId: auth.userId, role: auth.orgRole ?? "member" };
}

function forbidden(message: string) {
  return {
    status: 403 as const,
    body: { error: { message, code: "FORBIDDEN" as const } },
  };
}

function automationErrorResponse(
  result: AutomationResult,
  notFoundMessage = "Workflow automation not found",
) {
  switch (result.kind) {
    case "not-found": {
      return notFound(notFoundMessage);
    }
    case "forbidden": {
      return forbidden(result.message);
    }
    case "conflict": {
      return conflict(result.message);
    }
    case "team-required": {
      return teamRequired(result.message);
    }
    case "bad-request": {
      return badRequestMessage(result.message);
    }
    case "gmail-mailbox-required": {
      return {
        status: 400 as const,
        body: {
          error: { code: GMAIL_MAILBOX_REQUIRED, message: result.message },
        },
      };
    }
    case "gmail-label-not-found": {
      return {
        status: 400 as const,
        body: {
          error: {
            code: GMAIL_LABEL_NOT_FOUND_ERROR_CODE,
            message:
              "Label not found in the connected Gmail account. Check the label name and connected account.",
          },
        },
      };
    }
    default: {
      throw new Error(`Unexpected automation result: ${result.kind}`);
    }
  }
}

const createAutomationBody$ = bodyResultOf(workflowAutomationsContract.create);
const updateAutomationBody$ = bodyResultOf(workflowAutomationsContract.update);

const listWorkspaceAutomationsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const entries = await set(
      listWorkspaceWorkflowAutomations$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
      },
      signal,
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: [...entries] };
  },
);

const listChatThreadAutomationsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(
      pathParamsOf(workflowAutomationsContract.listForChatThread),
    );

    const automations = await set(
      listThreadBoundWorkflowAutomations$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        threadId: params.threadId,
      },
      signal,
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: [...automations] };
  },
);

const listAutomationsInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowAutomationsContract.list));
    const db = get(db$);
    const [visible] = await db
      .select({
        id: workflows.id,
        officialDefinitionName: workflows.officialDefinitionName,
      })
      .from(workflows)
      .where(
        and(
          eq(workflows.orgId, auth.orgId),
          eq(workflows.id, params.workflowId),
          visibleWorkflowCondition(auth.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!visible) {
      return notFound(`Workflow not found: ${params.workflowId}`);
    }
    const automations = await set(
      loadWorkflowAutomations$,
      {
        orgId: auth.orgId,
        workflowId: visible.id,
        officialDefinitionName: visible.officialDefinitionName,
        userId: auth.userId,
      },
      signal,
    );
    signal.throwIfAborted();
    return { status: 200 as const, body: [...automations] };
  },
);

const gmailMailboxes$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  set(setResHeader$, "Cache-Control", "private, no-store");
  const accounts = await set(gmailTriggerAccounts$, auth, signal);
  if (!accounts) {
    return notFound("Gmail trigger mailboxes unavailable");
  }
  if (!accounts.mailboxes.length && accounts.rows.length) {
    return forbidden("No available Gmail trigger account");
  }
  return { status: 200 as const, body: { mailboxes: accounts.mailboxes } };
});

const createForMailboxBody$ = bodyResultOf(
  workflowAutomationsContract.createForMailbox,
);
function automationCreation(explicitMailbox: boolean) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(
      pathParamsOf(
        explicitMailbox
          ? workflowAutomationsContract.createForMailbox
          : workflowAutomationsContract.create,
      ),
    );
    const bodyResult = explicitMailbox
      ? await get(createForMailboxBody$)
      : await get(createAutomationBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    if (explicitMailbox && !(await set(pinGmailAutomations$, auth, signal))) {
      return notFound("Mailbox-specific Gmail triggers unavailable");
    }
    // A user-created Automation roots a delegation chain at the current limit.
    let autonomyBudget = get(maxAutonomyBudget$);
    const db = get(db$);
    if (auth.tokenType === "agent") {
      const [sourceRun] = await db
        .select({ autonomyBudget: activeAgentRuns.autonomyBudget })
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.runId, auth.runId),
            eq(activeAgentRuns.orgId, auth.orgId),
            eq(activeAgentRuns.userId, auth.userId),
            isNotNull(activeAgentRuns.triggerSource),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      const sourceAutonomyBudget = sourceRun?.autonomyBudget ?? null;
      if (sourceAutonomyBudget === null) {
        return notFound("Source run not found");
      }
      const derived = childAutonomyBudget(sourceAutonomyBudget);
      if (derived.kind === "exhausted") {
        return autonomyBudgetExhausted();
      }
      autonomyBudget = derived.autonomyBudget;
    }

    const input =
      "mailbox" in bodyResult.data
        ? {
            ...gmailTriggerInput(bodyResult.data.eventConfig),
            requestedEmail: bodyResult.data.mailbox,
            enabled: true,
          }
        : bodyResult.data;
    const automationInputBase = {
      orgId: auth.orgId,
      member: memberFromAuth(auth),
      gmailChoice:
        !explicitMailbox && auth.tokenType === "session"
          ? get(queryOf(workflowAutomationsContract.create))
          : undefined,
      workflowId: params.workflowId,
      enabled: input.enabled ?? true,
      autonomyBudget,
    };
    const result = await set(
      createWorkflowAutomation$,
      { ...input, ...automationInputBase },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "ok") {
      return { status: 201 as const, body: result.summary };
    }
    return automationErrorResponse(
      result,
      `Workflow not found: ${params.workflowId}`,
    );
  });
}

const reviewGmailTrigger$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const params = get(
      pathParamsOf(workflowAutomationsContract.reviewGmailTrigger),
    );
    set(setResHeader$, "Cache-Control", "private, no-store");
    const card = await set(loadGmailTriggerCard$, params, signal);
    if (!card) {
      return notFound("Gmail trigger unavailable");
    }
    return { status: 200 as const, body: card.preview };
  },
);

const confirmGmailTriggerBody$ = bodyResultOf(
  workflowAutomationsContract.confirmGmailTrigger,
);
const confirmGmailTrigger$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(
      pathParamsOf(workflowAutomationsContract.confirmGmailTrigger),
    );
    const choice = await get(confirmGmailTriggerBody$);
    signal.throwIfAborted();
    if (!choice.ok) {
      return choice.response;
    }
    const card = await set(loadGmailTriggerCard$, params, signal);
    if (!card || card.preview.sourceUrl !== choice.data.sourceUrl) {
      return notFound("Gmail trigger unavailable");
    }
    const asSkills = card.action && (await get(workflowAsSkills$));
    signal.throwIfAborted();
    const complete = (mailbox?: string | null) => {
      return (
        !card.action ||
        set(
          completeGmailAction$,
          card.action,
          {
            id: card.id,
            message: {
              version: 1,
              parts: [
                {
                  type: "text",
                  text: `Gmail trigger ${card.id} was created. The existing trigger is available via okou ${asSkills ? "skill" : "workflow"} automation show ${card.id}.`,
                },
              ],
            },
            trigger: { mailbox, name: card.preview.workflowName },
          },
          signal,
        )
      );
    };
    if (card.preview.created) {
      if (!(await complete(card.preview.mailbox))) {
        return conflict("Cannot continue this chat");
      }
      return {
        status: 201 as const,
        body: { id: card.id, mailbox: card.preview.mailbox },
      };
    }
    const { gmailConnectionId, gmailSourceId } = choice.data;
    const { mailboxes, mailbox, eventConfig } = card.preview;
    if (
      mailboxes.length &&
      !mailboxes.some((item) => {
        return (
          item.id === (gmailSourceId ?? gmailConnectionId) ||
          item.id === gmailConnectionId
        );
      })
    ) {
      return conflict("Choose an available Gmail mailbox");
    }
    const result = await set(
      createWorkflowAutomation$,
      {
        ...gmailTriggerInput(eventConfig),
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        workflowId: card.workflowId,
        enabled: true,
        autonomyBudget: get(maxAutonomyBudget$),
        gmailChoice: { gmailConnectionId, gmailSourceId },
        requestedEmail: mailbox,
        reviewedTriggerId: card.id,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind !== "ok") {
      return automationErrorResponse(result);
    }
    const confirmedMailbox =
      mailbox ?? triggerMailboxAddress(mailboxes, gmailConnectionId);
    if (result.summary.id !== card.id || !(await complete(confirmedMailbox))) {
      return conflict("Cannot continue this chat");
    }
    return {
      status: 201 as const,
      body: {
        id: result.summary.id,
        mailbox: confirmedMailbox,
      },
    };
  },
);

const getAutomationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowAutomationsContract.get));

    const automation = await set(
      getWorkflowAutomation$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        automationId: params.id,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!automation) {
      return notFound("Workflow automation not found");
    }
    return { status: 200 as const, body: automation };
  },
);

const revealWebhookSecretInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(
      pathParamsOf(workflowAutomationsContract.revealWebhookSecret),
    );

    const secret = await set(
      revealWorkflowWebhookSecret$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        automationId: params.id,
      },
      signal,
    );
    signal.throwIfAborted();
    if (!secret) {
      return notFound("Workflow webhook automation not found");
    }
    return { status: 200 as const, body: secret };
  },
);

const updateAutomationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowAutomationsContract.update));
    const bodyResult = await get(updateAutomationBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const result = await set(
      updateWorkflowAutomation$,
      "schedule" in bodyResult.data
        ? {
            orgId: auth.orgId,
            member: memberFromAuth(auth),
            automationId: params.id,
            schedule: bodyResult.data.schedule,
          }
        : {
            orgId: auth.orgId,
            member: memberFromAuth(auth),
            automationId: params.id,
            eventConfig: bodyResult.data.eventConfig,
          },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "unchanged") {
      return { status: 200 as const, body: result.summary };
    }
    if (result.kind === "ok") {
      await set(
        publishThreadBoundWorkflowAutomationChanged$,
        { userId: result.summary.ownerUserId, orgId: auth.orgId },
        result.summary.chatThreadId,
      );
      signal.throwIfAborted();
      return { status: 200 as const, body: result.summary };
    }
    return automationErrorResponse(result);
  },
);

const deleteAutomationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowAutomationsContract.delete));
    const result = await set(
      deleteWorkflowAutomation$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        automationId: params.id,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "deleted") {
      return { status: 204 as const, body: undefined };
    }
    return automationErrorResponse(result);
  },
);

const enableAutomationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowAutomationsContract.enable));
    let inheritedAutonomyBudget: number | undefined;
    const db = get(db$);
    if (auth.tokenType === "agent") {
      const [sourceRun] = await db
        .select({ autonomyBudget: activeAgentRuns.autonomyBudget })
        .from(activeAgentRuns)
        .where(
          and(
            eq(activeAgentRuns.runId, auth.runId),
            eq(activeAgentRuns.orgId, auth.orgId),
            eq(activeAgentRuns.userId, auth.userId),
            isNotNull(activeAgentRuns.triggerSource),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      const sourceAutonomyBudget = sourceRun?.autonomyBudget ?? null;
      if (sourceAutonomyBudget === null) {
        return notFound("Source run not found");
      }
      const derived = childAutonomyBudget(sourceAutonomyBudget);
      if (derived.kind === "exhausted") {
        return autonomyBudgetExhausted();
      }
      inheritedAutonomyBudget = derived.autonomyBudget;
    }
    const result = await set(
      enableWorkflowAutomation$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        gmailChoice:
          auth.tokenType === "session"
            ? get(queryOf(workflowAutomationsContract.enable))
            : undefined,
        automationId: params.id,
        ...(inheritedAutonomyBudget === undefined
          ? {}
          : { inheritedAutonomyBudget }),
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "ok") {
      return { status: 200 as const, body: result.summary };
    }
    return automationErrorResponse(result);
  },
);

const disableAutomationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowAutomationsContract.disable));
    const result = await set(
      disableWorkflowAutomation$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        automationId: params.id,
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "ok") {
      return { status: 200 as const, body: result.summary };
    }
    return automationErrorResponse(result);
  },
);

const runAutomationInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(pathParamsOf(workflowAutomationsContract.run));
    const result = await set(
      runOwnedWorkflowAutomationNow$,
      {
        orgId: auth.orgId,
        member: memberFromAuth(auth),
        automationId: params.id,
        ...(auth.tokenType === "agent" ? { sourceRunId: auth.runId } : {}),
      },
      signal,
    );
    signal.throwIfAborted();
    if (result.kind === "enqueued") {
      // The pick launches or rejects the run later, in the thread.
      return {
        status: 201 as const,
        body: { runId: null, chatThreadId: result.chatThreadId },
      };
    }
    return automationErrorResponse(result);
  },
);

const gmailSessionAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;

const workflowAutomationRouteHandlers: Readonly<
  Record<keyof typeof workflowAutomationsContract, SignalRouteHandler<unknown>>
> = {
  gmailMailboxes: authRoute(gmailSessionAuth, gmailMailboxes$),
  reviewGmailTrigger: authRoute(gmailSessionAuth, reviewGmailTrigger$),
  confirmGmailTrigger: authRoute(gmailSessionAuth, confirmGmailTrigger$),
  createForMailbox: workflowRoute(automationCreation(true)),
  listWorkspace: workflowRoute(listWorkspaceAutomationsInner$),
  listForChatThread: workflowRoute(listChatThreadAutomationsInner$),
  list: workflowRoute(listAutomationsInner$),
  create: workflowRoute(automationCreation(false)),
  get: workflowRoute(getAutomationInner$),
  update: workflowRoute(updateAutomationInner$),
  delete: workflowRoute(deleteAutomationInner$),
  enable: workflowRoute(enableAutomationInner$),
  disable: workflowRoute(disableAutomationInner$),
  run: workflowRoute(runAutomationInner$),
  revealWebhookSecret: workflowRoute(revealWebhookSecretInner$),
};

export const workflowAutomationsRoutes: readonly RouteEntry[] = [
  {
    route: workflowAutomationsContract.reviewGmailTrigger,
    handler: workflowAutomationRouteHandlers.reviewGmailTrigger,
  },
  {
    route: workflowAutomationsContract.confirmGmailTrigger,
    handler: workflowAutomationRouteHandlers.confirmGmailTrigger,
  },
  {
    route: workflowAutomationsContract.createForMailbox,
    handler: workflowAutomationRouteHandlers.createForMailbox,
  },
  {
    route: workflowAutomationsContract.gmailMailboxes,
    handler: workflowAutomationRouteHandlers.gmailMailboxes,
  },
  {
    route: workflowAutomationsContract.listWorkspace,
    handler: workflowAutomationRouteHandlers.listWorkspace,
  },
  {
    route: workflowAutomationsContract.listForChatThread,
    handler: workflowAutomationRouteHandlers.listForChatThread,
  },
  {
    route: workflowAutomationsContract.list,
    handler: workflowAutomationRouteHandlers.list,
  },
  {
    route: workflowAutomationsContract.create,
    handler: workflowAutomationRouteHandlers.create,
  },
  {
    route: workflowAutomationsContract.get,
    handler: workflowAutomationRouteHandlers.get,
  },
  {
    route: workflowAutomationsContract.update,
    handler: workflowAutomationRouteHandlers.update,
  },
  {
    route: workflowAutomationsContract.delete,
    handler: workflowAutomationRouteHandlers.delete,
  },
  {
    route: workflowAutomationsContract.enable,
    handler: workflowAutomationRouteHandlers.enable,
  },
  {
    route: workflowAutomationsContract.disable,
    handler: workflowAutomationRouteHandlers.disable,
  },
  {
    route: workflowAutomationsContract.run,
    handler: workflowAutomationRouteHandlers.run,
  },
  {
    route: workflowAutomationsContract.revealWebhookSecret,
    handler: workflowAutomationRouteHandlers.revealWebhookSecret,
  },
];
