import { command } from "ccstate";
import { array, object, string } from "zod";
import { v5 as uuidv5 } from "uuid";
import { isGmailConnector } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import {
  gmailForwardArgumentsSchema,
  toolConfirmationPayloadSchema,
  toolResultSchema,
  type ToolRequest,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { AGENT_EXECUTION_TIMEOUT_SECONDS } from "@okouai/api-contracts/contracts/runners";
import { isSingleSelectEnumField } from "@okouai/api-contracts/validators/mcp-elicitation";
import { mcpElicitations } from "@okouai/db/schema/mcp-elicitation";
import { conflict, notFound, resourceUnavailable } from "../../lib/error";
import { nowDate } from "../../lib/time";
import { writeDb$ } from "../external/db";
import { safeSync, settle } from "../utils";
import {
  runningToolAccount$,
  toolApprovalMatches$,
  type ToolRun,
  type ToolView,
} from "./connector-tool-access.service";
import {
  consumeToolForm$,
  refused,
  saveToolForm$,
} from "./connector-tool-form.service";
import { canForwardGmail } from "./google-workspace-access";
import { encryptPersistentSecretValue } from "./crypto.utils";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { callGmailMcp } from "./gmail-mcp";
import { decodedResult, workspacePromptSchema } from "./google-workspace-mcp";
import { gmailForwardAccess$ } from "./mail-draft.service";

type Forward = Extract<ToolRequest, { action: "forward" }>;
// https://developers.google.com/workspace/guides/mcp-elicitation
// Google only emits structured error metadata in some environments.
const errorInfo = object({
  "google.com/error": object({
    details: array(object({ reason: string().optional() })),
  }),
});
const errorContent = array(object({ text: string().optional() }));
function rejectedForward(result: Record<string, unknown>) {
  const details = errorInfo.safeParse(result._meta).data?.["google.com/error"]
    .details;
  const reason = details?.find((item) => {
    return (
      item.reason === "AdminPolicyBlock" || item.reason === "UserDeniedAction"
    );
  })?.reason;
  const message = errorContent.safeParse(result.content).data?.[0]?.text ?? "";
  if (
    reason === "UserDeniedAction" ||
    (!reason && /user declined the confirmation/iu.test(message))
  ) {
    return { status: 200 as const, body: { kind: "refused" as const } };
  }
  if (
    reason === "AdminPolicyBlock" ||
    /administrator.*blocked|blocked by administrator/iu.test(message)
  ) {
    return resourceUnavailable(
      "Your Google Workspace administrator blocked this forward. Do not retry or use another tool.",
    );
  }
  return resourceUnavailable(
    "Google rejected the forward. Stop without retrying or using another tool.",
  );
}
const unavailable = notFound(
  "Gmail forwarding is unavailable for this account and Chat.",
);
const stale = conflict(
  "Gmail confirmation expired or is no longer available. Do not retry.",
);
const uncertain = conflict(
  "Forwarding outcome unknown. Check Gmail before any further action. Do not retry.",
);

// Google forward is non-idempotent. Claim each delivery before contacting
// Google, including when it may execute without elicitation. Keep only an
// opaque receipt for the lifetime of the Run, even on a lost response.
const claimForward$ = command(
  async (
    { set },
    owner: ToolRun,
    chatThreadId: string,
    input: Forward["arguments"],
    signal: AbortSignal,
  ) => {
    const { orgId, userId, connectionId, runId } = owner;
    const recipients = [
      ...(input.to ?? []),
      ...(input.cc ?? []),
      ...(input.bcc ?? []),
    ].map((address) => {
      return address.toLowerCase();
    });
    const id = uuidv5(
      JSON.stringify([
        "gmail-forward",
        connectionId,
        input.messageId,
        [...new Set(recipients)].sort(),
      ]),
      runId,
    );
    const encryptedInvocation = await encryptPersistentSecretValue(
      JSON.stringify({ kind: "gmail-forward-started" }),
      owner,
      signal,
    );
    signal.throwIfAborted();
    const [claimed] = await set(writeDb$)
      .insert(mcpElicitations)
      .values({
        id,
        orgId,
        userId,
        connectionId,
        chatThreadId,
        encryptedInvocation,
        expiresAt: new Date(
          nowDate().getTime() + AGENT_EXECUTION_TIMEOUT_SECONDS * 1000,
        ),
      })
      .onConflictDoNothing({ target: mcpElicitations.id })
      .returning({ id: mcpElicitations.id });
    signal.throwIfAborted();
    return !!claimed;
  },
);

function googleConfirmation(
  result: unknown,
  slug: string,
  server: string,
  account: string,
) {
  const challenge = workspacePromptSchema.safeParse(result);
  if (!challenge.success) {
    return null;
  }
  const { requestState, inputRequests } = challenge.data;
  const { message, requestedSchema } = inputRequests.approval_choice.params;
  const payload = toolConfirmationPayloadSchema.safeParse({
    // Use the Workspace card's canonical Gmail identity for both account types.
    v: 1,
    source: "gmail",
    message,
    requestedSchema,
    toolContext: [slug, "forward", server, account].join(" · "),
  });
  if (!payload.success) {
    return null;
  }
  const { properties, required } = payload.data.requestedSchema;
  const field = properties.approval_choice;
  if (
    !field ||
    !isSingleSelectEnumField(field) ||
    Object.keys(properties).length !== 1 ||
    !required?.includes("approval_choice")
  ) {
    return null;
  }
  return {
    kind: "provider" as const,
    key: "approval_choice",
    state: requestState,
    payload: payload.data,
  };
}

interface ForwardAccount {
  chat: { orgId: string; userId: string; chatThreadId: string };
  view: ToolView;
  server: string;
  email: string | null;
}

const forwardAccount$ = command(
  async (
    { set },
    owner: ToolRun,
    expected: ForwardAccount | undefined,
    signal: AbortSignal,
  ) => {
    const { orgId, userId, slug } = owner;
    const features = await set(
      loadUserFeatureSwitchContext$,
      orgId,
      userId,
      signal,
    );
    signal.throwIfAborted();
    const run = await set(runningToolAccount$, owner, "forward", signal);
    signal.throwIfAborted();
    if (!run?.chatThreadId) {
      return null;
    }
    const { view, grant, chatThreadId } = run;
    const chat = { orgId, userId, chatThreadId };
    const target = view.servers.find((server) => {
      return canForwardGmail(
        slug,
        server,
        features,
        grant ? { [grant.permission]: grant.action } : undefined,
      );
    });
    if (!target) {
      return null;
    }
    if (expected) {
      if (
        expected.chat.chatThreadId !== chatThreadId ||
        expected.server !== target.id
      ) {
        return null;
      }
      const matches = await set(
        toolApprovalMatches$,
        slug,
        expected.view,
        view,
        signal,
      );
      if (!matches) {
        return null;
      }
    }
    return { chat, view, server: target.id, email: run.email };
  },
);

// Only Google may supply a prompt. Neither its binding nor the member's
// answer passes through the sandbox, even on continuation.
export const runGmailForward$ = command(
  async (
    { set },
    owner: ToolRun,
    request: Forward | Extract<ToolRequest, { action: "resume" }>,
    signal: AbortSignal,
  ) => {
    const { slug, connectionId } = owner;
    if (!isGmailConnector(slug)) {
      return unavailable;
    }
    const account = await set(forwardAccount$, owner, undefined, signal);
    if (
      !account ||
      (request.action === "forward" && request.server !== account.server)
    ) {
      return unavailable;
    }
    const { chat, view, server, email } = account;
    let needClaim = true;
    let input: Forward["arguments"];
    let replay = {};
    if (request.action === "resume") {
      const prior = await set(
        consumeToolForm$,
        chat,
        { ...request, view },
        ({ state }) => {
          return (
            !!state.forwardRunId &&
            state.server === server &&
            state.prompt.kind === "provider" &&
            state.prompt.key === "approval_choice"
          );
        },
        signal,
      );
      if (
        !prior ||
        prior.state.prompt.kind !== "provider" ||
        !prior.state.prompt.state
      ) {
        return stale;
      }
      if (refused(prior.answer)) {
        return { status: 200 as const, body: { kind: "refused" as const } };
      }
      needClaim = prior.state.forwardRunId !== owner.runId;
      input = gmailForwardArgumentsSchema.parse(prior.state.arguments);
      replay = {
        requestState: prior.state.prompt.state,
        inputResponses: { approval_choice: prior.answer },
      };
    } else {
      input = request.arguments;
    }
    const accessToken = await set(
      gmailForwardAccess$,
      { ...owner, slug },
      signal,
    );
    if (!accessToken) {
      return unavailable;
    }
    if (
      needClaim &&
      !(await set(claimForward$, owner, chat.chatThreadId, input, signal))
    ) {
      return conflict(
        "This forward has already been attempted. Check Gmail and do not retry.",
      );
    }
    signal.throwIfAborted();
    // Refresh may change scopes. Also honor revocation during the handoff.
    if (!(await set(forwardAccount$, owner, account, signal))) {
      return unavailable;
    }
    signal.throwIfAborted();
    const outcome = await settle(
      callGmailMcp(accessToken, "forward", input, replay, signal),
      signal,
    );
    if (!outcome.ok) {
      return uncertain;
    }
    const result = outcome.value;
    if (result.isError === true) {
      return rejectedForward(result);
    }
    if (result.resultType === "input_required") {
      if (request.action === "resume") {
        return stale;
      }
      const prompt = googleConfirmation(
        result,
        slug,
        server,
        email ?? connectionId,
      );
      if (!prompt) {
        return resourceUnavailable(
          "Unsupported Gmail confirmation. Do not retry.",
        );
      }
      return set(
        saveToolForm$,
        chat,
        {
          slug,
          connectionId,
          forwardRunId: owner.runId,
          toolName: "forward",
          server,
          arguments: input,
          binding: view.binding,
          catalogHash: view.catalogHash,
          prompt,
        },
        signal,
        request.presentation,
      );
    }
    return completedForward(result, input.messageId);
  },
);

function completedForward(result: Record<string, unknown>, messageId: string) {
  if (result.resultType !== "complete" || result.inputRequests !== undefined) {
    return uncertain;
  }
  const completed = safeSync(() => {
    return toolResultSchema.parse({
      kind: "forwarded",
      message: decodedResult(result),
    });
  });
  if (
    "error" in completed ||
    completed.ok.kind !== "forwarded" ||
    completed.ok.message.originalMessageId !== messageId
  ) {
    return uncertain;
  }
  return { status: 200 as const, body: completed.ok };
}
