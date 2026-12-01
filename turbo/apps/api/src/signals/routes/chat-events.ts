/** Canonical ChatEvent route adapter. */
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import { command } from "ccstate";
import {
  CHAT_SEND_SCOPES,
  chatEventsContract,
  type ChatEventSendBody,
  type ProjectFirstInput,
  type ProjectFirstInputDestination,
  type SuggestionPresetSelection,
} from "@okouai/api-contracts/contracts/chat-event-send";
import { isFreshProjectOperation } from "@okouai/core/project-operation-id";

import { authRoute } from "../auth/auth-route";
import { organizationAuthContext$ } from "../auth/auth-context";
import {
  resourceUnavailable,
  badRequestMessage,
  conflict,
  notFound,
} from "../../lib/error";
import { now } from "../../lib/time";
import { bodyResultOf } from "../context/request";
import { waitUntil } from "../context/wait-until";
import { publishAgentSuggestionsChangedSafely } from "../external/realtime";
import { settleIncludingAbort } from "../utils";
import type { RouteEntry } from "../route-entry";
import { measureChatEnqueue } from "../services/chat-enqueue-timing.service";
import {
  handleSendChatEvent$,
  chatEnqueueTiming$,
  startNormalSendBootstrap$,
} from "../services/chat-events.command";
import { captureProjectReferences } from "../services/project-reference.service";
import {
  projectDestinationUnavailable,
  readProjectFirstInputReceipt$,
} from "../services/project-first-input.service";
import {
  hasEmptySuggestionNote,
  suggestionFeedbacks,
} from "@okouai/api-contracts/contracts/suggestion-context";
import {
  validateSuggestionFollowup$,
  recordAcceptedSuggestionFollowup$,
  suggestionPresetReceipt,
} from "../services/agent-suggestions.service";

const sendEventBody$ = bodyResultOf(chatEventsContract.send);

const replaySuggestionPreset$ = command(
  async (
    { get },
    attempt: {
      readonly preset: SuggestionPresetSelection;
      readonly threadId: string;
      readonly eventId: string;
    },
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const createdAt = await get(
      suggestionPresetReceipt(
        auth,
        attempt.preset,
        attempt.threadId,
        attempt.eventId,
      ),
    );
    signal.throwIfAborted();
    if (!createdAt) {
      return undefined;
    }
    get(chatEnqueueTiming$)?.setOutcome("replayed");
    waitUntil(publishAgentSuggestionsChangedSafely(auth));
    return {
      status: 201 as const,
      body: { threadId: attempt.threadId, createdAt: createdAt.toISOString() },
    };
  },
);

const prepareSuggestionSend$ = command(
  async (
    { get, set },
    data: ChatEventSendBody & { readonly userMessage: UserMessageDocument },
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    const document = data.userMessage;
    const timing = get(chatEnqueueTiming$);
    const { threadId, clientEventId: eventId } = data;
    if (!threadId || !eventId || hasEmptySuggestionNote(document)) {
      return badRequestMessage(
        "Add your question or direction before sending this suggestion.",
      );
    }
    const result = await measureChatEnqueue(
      timing,
      "suggestion_validation",
      () => {
        return set(
          validateSuggestionFollowup$,
          auth,
          { threadId, eventId, document },
          signal,
        );
      },
    );
    signal.throwIfAborted();
    return result && "status" in result
      ? result
      : { eventId, acceptedDocument: result?.acceptedDocument };
  },
);

export const sendValidatedChatEvent$ = command(
  async (
    { get, set },
    {
      data,
      projectId,
      firstInputDestination,
      requireVisibleThread,
    }: {
      readonly data: ChatEventSendBody;
      readonly projectId?: string;
      readonly firstInputDestination?: ProjectFirstInputDestination;
      readonly requireVisibleThread?: boolean;
    },
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    const auth = get(organizationAuthContext$);
    const requiredScopes =
      typeof data.prompt === "string" ? CHAT_SEND_SCOPES : ["okou:run:cancel"];
    if (
      auth.tokenType === "oauth" &&
      !requiredScopes.every((scope) => {
        return auth.scopes.includes(scope);
      })
    ) {
      return resourceUnavailable("Insufficient scope");
    }
    const preset =
      "suggestionPreset" in data ? data.suggestionPreset : undefined;
    const timing = get(chatEnqueueTiming$);
    const referenceRead = measureChatEnqueue(timing, "references", () => {
      const project =
        firstInputDestination?.kind === "project"
          ? {
              kind: "destination" as const,
              id: firstInputDestination.projectId,
            }
          : projectId
            ? { kind: "bound" as const, id: projectId }
            : undefined;
      return get(captureProjectReferences(auth, data.userMessage, project));
    });
    const bootstrap = set(
      startNormalSendBootstrap$,
      { body: data, auth, requireVisibleThread, enqueueTiming: timing },
      signal,
    );
    const document = data.userMessage;
    const suggestionRead =
      preset === undefined &&
      auth.tokenType === "session" &&
      document &&
      suggestionFeedbacks(document).length
        ? settleIncludingAbort(
            set(
              prepareSuggestionSend$,
              { ...data, userMessage: document },
              signal,
            ),
          )
        : undefined;
    if (suggestionRead) {
      waitUntil(suggestionRead);
    }
    const response = (async () => {
      const projectReferences = await referenceRead;
      signal.throwIfAborted();
      if (projectReferences === "destination_unavailable") {
        return projectDestinationUnavailable;
      }
      if (projectReferences === null) {
        return notFound(
          projectId ? "Project not found" : "Project or conversation not found",
        );
      }
      const checkedSuggestion = await suggestionRead;
      signal.throwIfAborted();
      if (checkedSuggestion && !checkedSuggestion.ok) {
        throw checkedSuggestion.error;
      }
      const suggestion = checkedSuggestion?.value;
      if (suggestion && "status" in suggestion) {
        return suggestion;
      }
      let acceptedDocument = suggestion?.acceptedDocument;
      const result = await set(
        handleSendChatEvent$,
        {
          body: data,
          projectId,
          firstInputDestination,
          projectReferences,
          bootstrap,
          onAcceptedDocument: suggestion
            ? (document) => {
                acceptedDocument = document;
              }
            : undefined,
        },
        signal,
      );
      if (suggestion && result.status === 201) {
        await set(
          recordAcceptedSuggestionFollowup$,
          auth,
          {
            threadId: result.body.threadId,
            eventId: suggestion.eventId,
            acceptedDocument,
          },
          signal,
        );
      }
      return result;
    })();
    const attachments = bootstrap?.attachments;
    return await (attachments
      ? response.finally(attachments.finish)
      : response);
  },
);

const sendSuggestionPreset$ = command(
  async (
    { get, set },
    data: ChatEventSendBody,
    preset: SuggestionPresetSelection,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "session") {
      return resourceUnavailable("Only members can start a suggestion preset");
    }
    const { clientThreadId, clientEventId, threadId, revokesEventId } = data;
    if (
      !clientThreadId ||
      !clientEventId ||
      threadId !== undefined ||
      revokesEventId !== undefined
    ) {
      return badRequestMessage(
        "A suggestion preset requires a new chat and an input identity",
      );
    }
    const attempt = {
      preset,
      threadId: clientThreadId,
      eventId: clientEventId,
    };
    const accepted = await set(replaySuggestionPreset$, attempt, signal);
    signal.throwIfAborted();
    if (accepted) {
      return accepted;
    }
    const result = await set(sendValidatedChatEvent$, { data }, signal);
    if (result.status === 201) {
      waitUntil(publishAgentSuggestionsChangedSafely(auth));
    } else if (result.status === 409) {
      // Both deliveries can miss the receipt before the winning write commits.
      return (await set(replaySuggestionPreset$, attempt, signal)) ?? result;
    }
    return result;
  },
);

const sendProjectFirstInput$ = command(
  async ({ get, set }, data: ProjectFirstInput, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "session") {
      return resourceUnavailable(
        "A session is required to select a chat destination",
      );
    }
    const { clientThreadId, destination } = data;
    const checkedAt = now();
    // A deleted chat must not be recreated after its creation receipt is compacted.
    if (
      !isFreshProjectOperation(clientThreadId, checkedAt) ||
      (destination.kind === "new_project" &&
        !isFreshProjectOperation(destination.projectId, checkedAt))
    ) {
      return conflict("First input identity is invalid or expired");
    }
    const timing = get(chatEnqueueTiming$);
    const accepted = await set(
      readProjectFirstInputReceipt$,
      auth,
      data,
      signal,
    );
    if (accepted) {
      timing?.setOutcome("replayed");
      return accepted;
    }
    const result = await set(
      sendValidatedChatEvent$,
      { data, firstInputDestination: destination },
      signal,
    );
    if (result.status === 201) {
      return result;
    }
    // A competing request can publish the exact submission after the first read.
    const raced = await set(readProjectFirstInputReceipt$, auth, data, signal);
    if (raced) {
      timing?.setOutcome("replayed");
    }
    return raced ?? result;
  },
);

const sendChatEventInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const timing = get(chatEnqueueTiming$);
    timing?.recordAuth(true);
    const body = await measureChatEnqueue(timing, "body", () => {
      return get(sendEventBody$);
    });
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    timing?.setKind(
      typeof body.data.prompt === "string"
        ? "normal"
        : "interruptsRunId" in body.data
          ? "interrupt"
          : "recall",
    );
    timing?.setSendContext(
      get(organizationAuthContext$).tokenType,
      body.data.threadId !== undefined,
    );
    if ("destination" in body.data) {
      return await set(sendProjectFirstInput$, body.data, signal);
    }
    if ("suggestionPreset" in body.data && body.data.suggestionPreset) {
      return await set(
        sendSuggestionPreset$,
        body.data,
        body.data.suggestionPreset,
        signal,
      );
    }
    return await set(sendValidatedChatEvent$, { data: body.data }, signal);
  },
);

const authenticatedSendChatEvent$ = authRoute(
  {
    requireOrganization: true,
    missingOrganizationStatus: 401,
    requiredCapability: "chat-event:write",
    oauthScope: ["okou:chat:send", "okou:run:cancel"],
  },
  sendChatEventInner$,
);

const observedSendChatEvent$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const timing = get(chatEnqueueTiming$);
    if (!timing) {
      throw new Error(
        "Chat enqueue observer requires the canonical send route",
      );
    }
    return await timing.observeResponse(async () => {
      return await set(authenticatedSendChatEvent$, signal);
    }, signal);
  },
);

export const chatEventsRoutes: readonly RouteEntry[] = [
  {
    route: chatEventsContract.send,
    handler: observedSendChatEvent$,
  },
];
