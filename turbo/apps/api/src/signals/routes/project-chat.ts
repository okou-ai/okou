import { command, computed } from "ccstate";
import { projectChatContract } from "@okouai/api-contracts/contracts/project-chat";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFreshProjectOperation } from "@okouai/core/project-operation-id";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { personalProjectAccess$ } from "./projects";
import { sendValidatedChatEvent$ } from "./chat-events";
import {
  chatThreadDraft,
  updateChatThreadDraft$,
} from "../services/chat-thread.service";
import { loadUserFeatureSwitchContext$ } from "../services/feature-switches.service";
import { readProjectFirstInputReceipt$ } from "../services/project-first-input.service";
import { conflict, notFound, resourceUnavailable } from "../../lib/error";
import { now } from "../../lib/time";
import type { RouteEntry } from "../route-entry";

const missing = notFound("Project or conversation not found");
const firstInput$ = command(async ({ get, set }, signal: AbortSignal) => {
  const parsed = await get(bodyResultOf(projectChatContract.firstInput));
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  const data = parsed.data;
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
  const auth = get(organizationAuthContext$);
  const accepted = await set(readProjectFirstInputReceipt$, auth, data, signal);
  if (accepted) {
    return accepted;
  }
  const features = await set(
    loadUserFeatureSwitchContext$,
    auth.orgId,
    auth.userId,
    signal,
  );
  const result = isFeatureEnabled(
    FeatureSwitchKey.ChatComposerProjectDestination,
    features,
  )
    ? await set(
        sendValidatedChatEvent$,
        { data, firstInputDestination: destination },
        signal,
      )
    : resourceUnavailable("Project destination selection is unavailable");
  if (result.status === 201) {
    return result;
  }
  // A competing request can publish the exact submission after the first read.
  return (
    (await set(readProjectFirstInputReceipt$, auth, data, signal)) ?? result
  );
});

const send$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(personalProjectAccess$)) {
    return missing;
  }
  const body = await get(bodyResultOf(projectChatContract.send));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  return await set(sendValidatedChatEvent$, { data: body.data }, signal);
});
const draft$ = computed(async (get) => {
  if (!get(personalProjectAccess$)) {
    return missing;
  }
  const id = get(pathParamsOf(projectChatContract.draft)).id;
  const draft = await get(
    chatThreadDraft({
      threadId: id,
      orgId: get(organizationAuthContext$).orgId,
      userId: get(organizationAuthContext$).userId,
    }),
  );
  if (!draft) {
    return missing;
  }
  return { status: 200 as const, body: draft };
});
const saveDraft$ = command(async ({ get, set }, signal: AbortSignal) => {
  if (!get(personalProjectAccess$)) {
    return missing;
  }
  const id = get(pathParamsOf(projectChatContract.saveDraft)).id;
  const body = await get(bodyResultOf(projectChatContract.saveDraft));
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const saved = await set(
    updateChatThreadDraft$,
    {
      threadId: id,
      orgId: get(organizationAuthContext$).orgId,
      userId: get(organizationAuthContext$).userId,
      ...body.data,
    },
    signal,
  );
  if (!saved) {
    return missing;
  }
  return { status: 204 as const, body: undefined };
});
export const projectChatRoutes: readonly RouteEntry[] = [
  {
    route: projectChatContract.firstInput,
    handler: authRoute(
      {
        requireOrganization: true,
        accept: ["session"],
        requiredCapability: "chat-event:write",
      },
      firstInput$,
    ),
  },
  {
    route: projectChatContract.send,
    handler: authRoute(
      {
        requireOrganization: true,
        requiredCapability: "chat-event:write",
        oauthScope: "okou:chat:send",
      },
      send$,
    ),
  },
  {
    route: projectChatContract.draft,
    handler: authRoute(
      { requireOrganization: true, requiredCapability: "chat-thread:read" },
      draft$,
    ),
  },
  {
    route: projectChatContract.saveDraft,
    handler: authRoute(
      { requireOrganization: true, requiredCapability: "chat-thread:write" },
      saveDraft$,
    ),
  },
];
