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
