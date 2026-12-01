import { computed } from "ccstate";
import { and, eq, inArray, ne, or } from "drizzle-orm";
import type {
  UserMessageDocument,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { projects } from "@okouai/db/schema/project";
import type { AuthContext } from "../../types/auth";
import { db$ } from "../external/db";
import type { ProjectReferenceRow } from "./chat-run-preparation-facts";

function projectReferences(document: UserMessageDocument | null | undefined) {
  return (document?.parts ?? [])
    .flatMap<UserMessagePart>((part) => {
      return part.type === "feedback" ? part.note : [part];
    })
    .filter((part) => {
      return part.type === "project";
    });
}

export function canAccessPersonalProjects(auth: AuthContext): boolean {
  return (
    auth.tokenType !== "agent" ||
    auth.capabilities?.includes("project:read") === true
  );
}

export function captureProjectReferences(
  auth: AuthContext,
  document: UserMessageDocument | null | undefined,
  project?: { readonly kind: "bound" | "destination"; readonly id: string },
) {
  const references = projectReferences(document);
  // Validate the selected destination in the same read when the document references Projects.
  const projectId =
    project && (project.kind === "bound" || references.length > 0)
      ? project.id.toLowerCase()
      : undefined;
  const destinationId = project?.kind === "destination" ? projectId : undefined;
  // PostgreSQL UUID equality ignores case; normalize only the lookup keys.
  const projectIds = new Set(
    references.map(({ projectId }) => {
      return projectId.toLowerCase();
    }),
  );
  if (projectId) {
    projectIds.add(projectId);
  }
  return computed(
    async (
      get,
    ): Promise<
      readonly ProjectReferenceRow[] | "destination_unavailable" | null
    > => {
      if (projectIds.size === 0) {
        return [];
      }
      if (
        !auth.orgId ||
        (references.length > 0 && !canAccessPersonalProjects(auth))
      ) {
        return null;
      }
      const rows = await get(db$)
        .select({ id: projects.id, name: projects.name })
        .from(projects)
        .where(
          and(
            inArray(projects.id, [...projectIds]),
            eq(projects.userId, auth.userId),
            eq(projects.orgId, auth.orgId),
            destinationId
              ? or(ne(projects.id, destinationId), eq(projects.archived, false))
              : undefined,
          ),
        );
      if (
        destinationId &&
        !rows.some(({ id }) => {
          return id === destinationId;
        })
      ) {
        return "destination_unavailable";
      }
      return rows.length === projectIds.size ? rows : null;
    },
  );
}

export function canWriteProjectReferences(
  auth: AuthContext,
  document: UserMessageDocument | null | undefined,
) {
  return (
    projectReferences(document).length === 0 ||
    (!!auth.orgId && canAccessPersonalProjects(auth))
  );
}
