import { command } from "ccstate";

import { chatThreadConnectorSelectionContract } from "@okouai/api-contracts/contracts/chat-threads";

import { notFound } from "../../lib/error";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import type { RouteEntry } from "../route-entry";

// Surface: old web/app -> API. Keep the empty response shape for frozen iOS 0.73.0 (252) builds.
// Remove once a replacement iOS build is live and the iOS client floor excludes 0.73.0 (#50170, #56017).
const getSelectionsInner$ = command(({ set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  return {
    status: 200 as const,
    body: {
      selections: [],
      selectedConnections: [],
    },
  };
});

// Surface: old web/app -> API. Retired chat-scoped selection writes kept as 404 stubs for frozen iOS 0.73.0 (252).
// Active account switching uses PUT /api/run/connector-accounts/current.
// Remove once a replacement iOS build is live and the iOS client floor excludes 0.73.0 (#50170, #56017).
const retiredSelectionWrite$ = command(({ set }) => {
  set(setResHeader$, "Cache-Control", "no-store");
  return notFound(
    "Chat connector selections are no longer editable here. Switch accounts inside a Run or manage access in connector settings.",
  );
});

const readAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "chat-thread:read",
} as const;

const writeAuth = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  requiredCapability: "chat-thread:write",
} as const;

export const chatThreadConnectorSelectionRoutes: readonly RouteEntry[] = [
  {
    route: chatThreadConnectorSelectionContract.get,
    handler: authRoute(readAuth, getSelectionsInner$),
  },
  {
    route: chatThreadConnectorSelectionContract.update,
    handler: authRoute(writeAuth, retiredSelectionWrite$),
  },
  {
    route: chatThreadConnectorSelectionContract.clear,
    handler: authRoute(writeAuth, retiredSelectionWrite$),
  },
];
