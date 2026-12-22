import type { Project } from "@okouai/api-contracts/validators/projects";

import { Folder, FolderOpen } from "lucide-react";
import { ProjectComputer } from "../okou-page/remote-device-directory.tsx";

export function ProjectIcon({
  project,
  expanded,
}: {
  readonly project: Project;
  readonly expanded?: boolean;
}) {
  if (project.connectionId && project.path) {
    return (
      <ProjectComputer
        connectionId={project.connectionId}
        title={project.path}
      />
    );
  }
  const Icon = expanded ? FolderOpen : Folder;
  return <Icon size={16} className="opacity-70" />;
}

export function ChatProjectLabel({ project }: { readonly project: Project }) {
  return (
    <span className="flex min-w-0 max-w-[46%] shrink-0 items-center gap-1.5 text-xs text-muted-foreground">
      <span
        aria-hidden="true"
        className="flex size-4 shrink-0 scale-[0.875] items-center"
      >
        <ProjectIcon project={project} />
      </span>
      <span className="min-w-0 truncate">{project.name}</span>
    </span>
  );
}
