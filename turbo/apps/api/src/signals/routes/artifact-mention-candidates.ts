import { computed } from "ccstate";
import { artifactMentionCandidatesContract } from "@okouai/api-contracts/contracts/artifact-mention-candidates";
import { authRoute } from "../auth/auth-route";
import { queryOf } from "../context/request";
import type { RouteEntry } from "../route-entry";

// Keep the session-only contract for installed iOS builds.
const search$ = computed((get) => {
  get(queryOf(artifactMentionCandidatesContract.search));
  return { status: 200 as const, body: { artifacts: [] } };
});

export const artifactMentionCandidatesRoutes: readonly RouteEntry[] = [
  {
    route: artifactMentionCandidatesContract.search,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["session"],
      },
      search$,
    ),
  },
];
