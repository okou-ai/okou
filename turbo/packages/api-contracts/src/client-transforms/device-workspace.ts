import { projectsContract } from "../contracts/projects";
import type { ClientResponseTransform } from "./types";

// Installed iOS readers use the previous field for project file
// search. Retire with the last pre-deviceId reader.
function ios(
  route: { method: string; path: string },
  status: number,
  transform: ClientResponseTransform["transform"],
): ClientResponseTransform {
  return {
    client: "ios",
    method: route.method,
    path: route.path,
    status,
    maxVersion: "0.155.3",
    since: "#PENDING",
    transform,
  };
}

function project<T extends { deviceId?: string | null }>({
  deviceId,
  ...rest
}: T) {
  return { ...rest, connectionId: deviceId };
}

export const projectDeviceTransforms = [
  ios(projectsContract.create, 201, (body) => {
    return project(projectsContract.create.responses[201].parse(body));
  }),
  ios(projectsContract.update, 200, (body) => {
    return project(projectsContract.update.responses[200].parse(body));
  }),
  ios(projectsContract.list, 200, (body) => {
    const page = projectsContract.list.responses[200].parse(body);
    return { ...page, projects: page.projects.map(project) };
  }),
  ios(projectsContract.events, 200, (body) => {
    const page = projectsContract.events.responses[200].parse(body);
    return { ...page, events: page.events.map(project) };
  }),
];
