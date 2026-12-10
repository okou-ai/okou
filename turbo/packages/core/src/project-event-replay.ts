import type {
  Project,
  ProjectEvent,
} from "@okouai/api-contracts/contracts/projects";

import { compareProjectSortOrder } from "./project-sort-order";

function replayedArchiveFields(
  event: ProjectEvent,
  existing: Project | undefined,
): Partial<Pick<Project, "archived" | "lastArchivedAt">> {
  if (event.archived != null) {
    return { archived: event.archived, lastArchivedAt: event.lastArchivedAt };
  }
  if (existing?.archived != null) {
    return {
      archived: existing.archived,
      lastArchivedAt: existing.lastArchivedAt,
    };
  }
  return {};
}

function replayedSortOrderField(
  event: ProjectEvent,
  existing: Project | undefined,
): Partial<Pick<Project, "sortOrder">> {
  if (event.sortOrder != null) {
    return { sortOrder: event.sortOrder };
  }
  if (existing?.sortOrder !== undefined) {
    return { sortOrder: existing.sortOrder };
  }
  return {};
}

function replayedLocalFolderFields(
  event: ProjectEvent,
  existing: Project | undefined,
): Partial<Pick<Project, "connectionId" | "path">> {
  const source = event.kind === "created" ? event : existing;
  return {
    ...(source?.connectionId !== undefined
      ? { connectionId: source.connectionId }
      : {}),
    ...(source?.path !== undefined ? { path: source.path } : {}),
  };
}

export function replayProjectEvents(
  snapshot: readonly Project[],
  events: readonly ProjectEvent[],
): Project[] {
  const projects = new Map(
    snapshot.map((project) => {
      return [project.id, project];
    }),
  );
  for (const event of events) {
    if (event.kind === "deleted") {
      projects.delete(event.projectId);
      continue;
    }
    if (event.kind === "sort_updated") {
      const existing = projects.get(event.projectId);
      if (!existing || event.sortOrder == null) {
        throw new Error("Project sort event has no baseline or rank");
      }
      projects.set(event.projectId, {
        ...existing,
        sortOrder: event.sortOrder,
        updatedAt: event.createdAt,
      });
      continue;
    }
    if (event.name === null) {
      throw new Error("Project lifecycle event is missing its name");
    }
    const existing = projects.get(event.projectId);
    if (event.kind === "renamed" && !existing) {
      throw new Error("Project rename has no creation or snapshot");
    }
    projects.set(event.projectId, {
      id: event.projectId,
      name: event.name,
      createdAt: existing?.createdAt ?? event.createdAt,
      updatedAt: event.createdAt,
      ...replayedArchiveFields(event, existing),
      ...replayedSortOrderField(event, existing),
      ...replayedLocalFolderFields(event, existing),
    });
  }
  return [...projects.values()].sort(compareProjectSortOrder);
}
