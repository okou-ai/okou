import { computed } from "ccstate";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { badRequestMessage, notFound } from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { bindOrgAuth } from "../auth/auth-route";
import { pathParamsOf, queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { createArtifactMentionCandidates } from "../services/artifact-mention-candidates.service";
import { canAccessPersonalProjects } from "../services/project-reference.service";

const identity$ = computed((get) => {
  const { orgId, userId } = get(organizationAuthContext$);
  return { orgId, userId };
});
const request$ = computed((get) => {
  return {
    ...get(identity$),
    chatThreadId: get(pathParamsOf(artifactMentionCandidatesContract.list)).id,
    ...get(queryOf(artifactMentionCandidatesContract.list)),
  };
});
const candidates$ = createArtifactMentionCandidates(request$);
const list$ = computed(async (get) => {
  if (!canAccessPersonalProjects(get(organizationAuthContext$))) {
    return notFound("Project not found");
  }
  const result = await get(candidates$);
  if (result.kind === "not_found") {
    return notFound("Chat thread not found");
  }
  if (result.kind === "invalid_cursor") {
    return badRequestMessage(
      "Artifact mention cursor does not match this query",
    );
  }
  return {
    status: 200 as const,
    body: {
      projectId: result.projectId,
      artifacts: result.artifacts,
      nextCursor: result.nextCursor,
    },
  };
});

const listRoute = bindOrgAuth({ requiredCapability: "chat-event:read" });

export const artifactMentionCandidatesRoutes: readonly RouteEntry[] = [
  listRoute(artifactMentionCandidatesContract.list, list$),
];
