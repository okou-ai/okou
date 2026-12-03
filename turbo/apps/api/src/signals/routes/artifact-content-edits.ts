import { command, type Command } from "ccstate";
import { artifactAccessContract } from "@okouai/api-contracts/contracts/artifact-access";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { authContext$, organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import {
  commitArtifactContentEdit$,
  getEditableArtifactContent$,
  prepareArtifactContentEdit$,
  recordArtifactEditorVisit$,
} from "../services/artifact-content-edits.service";
import type { ArtifactEditorIdentity } from "../services/artifact-editor-access";
import type { RouteEntry } from "../route-entry";

function editorRoute<T>(
  handler: Command<T, [ArtifactEditorIdentity, AbortSignal]>,
  capability: "artifact:read" | "artifact:write",
) {
  return authRoute(
    { requiredCapability: capability },
    command(({ get, set }, signal: AbortSignal) => {
      set(setResHeader$, "Cache-Control", "private, no-store");
      set(setResHeader$, "Referrer-Policy", "no-referrer");
      return set(handler, get(authContext$), signal);
    }),
  );
}

export const artifactContentEditRoutes: readonly RouteEntry[] = [
  {
    route: artifactAccessContract.getEditableContent,
    handler: editorRoute(
      command(
        (
          { get, set },
          identity: ArtifactEditorIdentity,
          signal: AbortSignal,
        ) => {
          const { artifactId } = get(
            pathParamsOf(artifactAccessContract.getEditableContent),
          );
          const { source } = get(
            queryOf(artifactAccessContract.getEditableContent),
          );
          return set(
            getEditableArtifactContent$,
            artifactId,
            identity,
            source,
            signal,
          );
        },
      ),
      "artifact:read",
    ),
  },
  {
    route: artifactAccessContract.prepareContentEdit,
    handler: editorRoute(
      command(
        async (
          { get, set },
          identity: ArtifactEditorIdentity,
          signal: AbortSignal,
        ) => {
          const { artifactId } = get(
            pathParamsOf(artifactAccessContract.prepareContentEdit),
          );
          const body = await get(
            bodyResultOf(artifactAccessContract.prepareContentEdit),
          );
          signal.throwIfAborted();
          return body.ok
            ? await set(
                prepareArtifactContentEdit$,
                artifactId,
                identity,
                body.data,
                signal,
              )
            : body.response;
        },
      ),
      "artifact:write",
    ),
  },
  {
    route: artifactAccessContract.commitContentEdit,
    handler: editorRoute(
      command(
        (
          { get, set },
          identity: ArtifactEditorIdentity,
          signal: AbortSignal,
        ) => {
          const { artifactId, editId } = get(
            pathParamsOf(artifactAccessContract.commitContentEdit),
          );
          return set(
            commitArtifactContentEdit$,
            artifactId,
            editId,
            identity,
            signal,
          );
        },
      ),
      "artifact:write",
    ),
  },
  {
    route: artifactAccessContract.visitEditorLink,
    handler: authRoute(
      { requireOrganization: true, requiredCapability: "artifact:read" },
      command(async ({ get, set }, signal: AbortSignal) => {
        const { artifactId } = get(
          pathParamsOf(artifactAccessContract.visitEditorLink),
        );
        await set(
          recordArtifactEditorVisit$,
          artifactId,
          get(organizationAuthContext$),
          signal,
        );
        return { status: 200 as const, body: {} };
      }),
    ),
  },
];
