import {
  previousProjectFields,
  previousThreadFields,
} from "../validators/device-id";
import { chatThreadsContract } from "../contracts/chat-threads";
import { DEVICE_FIELDS_HEADER } from "../contracts/client-headers";
import { projectsContract } from "../contracts/projects";
import type { ClientResponseTransform } from "./types";

// Old App tabs and installed iOS releases read connectionId. Keep the
// projection until both floors and the submission pin exclude those readers.
// A capability avoids guessing which concurrent release first ships a reader.
function previousFields(
  client: "app" | "ios",
  route: { method: string; path: string },
  status: number,
  transform: ClientResponseTransform["transform"],
): ClientResponseTransform {
  return {
    client,
    method: route.method,
    path: route.path,
    status,
    maxVersion: null,
    readerCapability: { header: DEVICE_FIELDS_HEADER, value: "1" },
    since: "#61851",
    transform,
  };
}

export const projectDeviceTransforms = [
  previousFields("ios", projectsContract.create, 201, (body) => {
    return previousProjectFields(
      projectsContract.create.responses[201].parse(body),
    );
  }),
  previousFields("ios", projectsContract.update, 200, (body) => {
    return previousProjectFields(
      projectsContract.update.responses[200].parse(body),
    );
  }),
  previousFields("ios", projectsContract.list, 200, (body) => {
    const page = projectsContract.list.responses[200].parse(body);
    return { ...page, projects: page.projects.map(previousProjectFields) };
  }),
  previousFields("ios", projectsContract.events, 200, previousProjectEvents),
];

function previousProjectEvents(body: unknown) {
  const page = projectsContract.events.responses[200].parse(body);
  return { ...page, events: page.events.map(previousProjectFields) };
}

// Only these feeds populate a previous App's shared IndexedDB stores.
export const appDeviceTransforms = [
  previousFields("app", projectsContract.events, 200, previousProjectEvents),
  previousFields("app", chatThreadsContract.events, 200, (body) => {
    const page = chatThreadsContract.events.responses[200].parse(body);
    return {
      ...page,
      events: page.events.map(previousThreadFields),
    };
  }),
];
