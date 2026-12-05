/** Canonical ChatEvent route adapter. */
import type { UserMessageDocument } from "@okouai/api-contracts/contracts/chat-threads";
import type { AuthContext } from "../../types/auth";
import { command } from "ccstate";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  CHAT_SEND_SCOPES,
  chatEventsContract,
  type ChatEventSendBody,
  type ProjectFirstInput,
  type ProjectFirstInputDestination,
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
import { settleIncludingAbort } from "../utils";
import type { RouteEntry } from "../route-entry";
import { measureChatEnqueue } from "../services/chat-enqueue-timing.service";
import {
  handleSendChatEvent$,
  chatEnqueueTiming$,
  startNormalSendBootstrap$,
} from "../services/chat-events.command";
import {
  canAccessPersonalProjects,
  captureProjectReferences,
} from "../services/project-reference.service";
import { userMessageReferences } from "../services/chat-user-message.service";
import {
  artifactMentionResourcesAvailable$,
  canUseArtifactLibraryReferences,
  type ArtifactMentionInput,
} from "../services/artifact-mention.service";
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
} from "../services/agent-suggestions.service";

const sendEventBody$ = bodyResultOf(chatEventsContract.send);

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

interface ValidatedChatEventInput {
  readonly data: ChatEventSendBody;
  readonly projectId?: string;
  readonly firstInputDestination?: ProjectFirstInputDestination;
  readonly requireVisibleThread?: boolean;
}

function hasSendScopes(auth: AuthContext, data: ChatEventSendBody): boolean {
  const requiredScopes =
    typeof data.prompt === "string" ? CHAT_SEND_SCOPES : ["okou:run:cancel"];
  return (
    auth.tokenType !== "oauth" ||
    requiredScopes.every((scope) => {
      return auth.scopes.includes(scope);
    })
  );
}

function referencedProject({
  projectId,
  firstInputDestination,
}: ValidatedChatEventInput) {
  return firstInputDestination?.kind === "project"
    ? { kind: "destination" as const, id: firstInputDestination.projectId }
    : projectId
      ? { kind: "bound" as const, id: projectId }
      : undefined;
}

function prepareArtifactMentions(
  auth: AuthContext & { readonly orgId: string },
  { data, projectId, firstInputDestination }: ValidatedChatEventInput,
  hasBootstrap: boolean,
) {
  const document = data.userMessage;
  if (!document) {
    return null;
  }
  const references = userMessageReferences(document).artifacts;
  if (references.length === 0) {
    return null;
  }
  if (
    !hasBootstrap ||
    firstInputDestination?.kind === "new_project" ||
    !canAccessPersonalProjects(auth) ||
    (auth.tokenType === "agent" && !auth.capabilities.includes("artifact:read"))
  ) {
    return resourceUnavailable("Artifact reference is unavailable");
  }
  const destination = data.threadId
    ? { threadId: data.threadId }
    : {
        projectId:
          firstInputDestination?.kind === "project"
            ? firstInputDestination.projectId
            : (projectId ?? null),
      };
  const input: ArtifactMentionInput = {
    orgId: auth.orgId,
    userId: auth.userId,
    document,
    destination,
  };
  return { references, input };
}

function concurrentRouteEnqueueReads(
  auth: AuthContext,
  input: ValidatedChatEventInput,
): number {
  const project = referencedProject(input);
  const document = input.data.userMessage;
  const hasProjectQuery =
    Boolean(auth.orgId) &&
    (project?.kind === "bound" ||
      Boolean(
        document &&
        userMessageReferences(document).projects.length > 0 &&
        canAccessPersonalProjects(auth),
      ));
  const hasSuggestionQuery =
    auth.tokenType === "session" &&
    Boolean(document && suggestionFeedbacks(document).length > 0);
  return (hasProjectQuery ? 1 : 0) + (hasSuggestionQuery ? 1 : 0);
}

export const sendValidatedChatEvent$ = command(
  async ({ get, set }, input: ValidatedChatEventInput, signal: AbortSignal) => {
    const { data, projectId, firstInputDestination, requireVisibleThread } =
      input;
    signal.throwIfAborted();
    const auth = get(organizationAuthContext$);
    if (!hasSendScopes(auth, data)) {
      return resourceUnavailable("Insufficient scope");
    }
    const timing = get(chatEnqueueTiming$);
    const referenceRead = measureChatEnqueue(timing, "references", () => {
      const project = referencedProject(input);
      return get(captureProjectReferences(auth, data.userMessage, project));
    });
    const bootstrap = set(
      startNormalSendBootstrap$,
      {
        body: data,
        auth,
        requireVisibleThread,
        enqueueTiming: timing,
        concurrentEnqueueReads: concurrentRouteEnqueueReads(auth, input),
      },
      signal,
    );
    const document = data.userMessage;
    const suggestionRead =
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
      const mentions = prepareArtifactMentions(auth, input, !!bootstrap);
      if (mentions && "status" in mentions) {
        return mentions;
      }
      if (mentions && bootstrap) {
        const featureContext = await get(bootstrap.context.featureSwitches$);
        signal.throwIfAborted();
        const libraryReferences = canUseArtifactLibraryReferences(
          auth.tokenType === "session",
          featureContext,
        );
        if (
          !libraryReferences &&
          !isFeatureEnabled(
            FeatureSwitchKey.ProjectArtifactMentions,
            featureContext,
          )
        ) {
          return resourceUnavailable("Artifact reference is unavailable");
        }
        const available = await set(
          artifactMentionResourcesAvailable$,
          { ...mentions.input, allowStandalone: libraryReferences },
          mentions.references,
          signal,
        );
        if (!available) {
          return resourceUnavailable("Artifact reference is unavailable");
        }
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
