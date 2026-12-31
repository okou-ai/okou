import {
  array,
  boolean,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { computerUseHostSchema } from "./computer-use";
import { apiErrorSchema } from "./errors";

const c = initContract();

export const computerUseHostBriefSchema = computerUseHostSchema
  .pick({
    id: true,
    hostName: true,
    displayName: true,
    lastSeenAt: true,
    status: true,
  })
  .extend({ hostName: string() });

const remoteHostDefaultSchema = object({
  connectionId: uuid(),
  displayName: string(),
  defaultEnabled: boolean(),
}).strict();

export const remotesOverviewSchema = object({
  // Computer Use is a resource list only; selection belongs to a thread.
  computerUseHosts: array(computerUseHostBriefSchema),
  // Entitlement availability, not a reservation or a provider health check.
  cloudBrowserAvailable: boolean(),
  cloudBrowserEnabledByDefault: boolean(),
  // Each host has an independent default; these are not thread overrides.
  sshHosts: array(remoteHostDefaultSchema),
  vncHosts: array(remoteHostDefaultSchema),
});

export type RemotesOverview = zInfer<typeof remotesOverviewSchema>;

export const remotesContract = c.router({
  overview: {
    method: "GET",
    path: "/api/remotes/overview",
    headers: authHeadersSchema,
    responses: {
      200: remotesOverviewSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "Get the user's remote hosts and defaults without thread overrides",
  },
});
