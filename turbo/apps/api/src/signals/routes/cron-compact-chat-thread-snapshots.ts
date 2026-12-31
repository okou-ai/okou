import { compactRemoteDevices$ } from "../services/remote-device-sync";
import { compactConnectorSnapshots$ } from "../services/connector-sync.service";
import { compactUserArtifacts$ } from "../services/user-artifact-sync";
import { compactArtifactSnapshots$ } from "../services/artifact-sync.service";
import { cronCompactChatThreadSnapshotsContract } from "@okouai/api-contracts/contracts/cron";
import { compactProjectSnapshots$ } from "../services/project-snapshot.service";
import { command } from "ccstate";

import type { RouteEntry } from "../route-entry";
import { compactChatThreadSnapshots$ } from "../services/cron-compact-chat-thread-snapshots.service";
import { cronSuccessRoute } from "./cron-auth";

const compactChatThreadSnapshotsRoute$ = cronSuccessRoute(
  command(async ({ set }, signal: AbortSignal) => {
    const result = await set(compactChatThreadSnapshots$, signal);
    await set(compactProjectSnapshots$, signal);
    await set(compactArtifactSnapshots$, signal);
    await set(compactUserArtifacts$, signal);
    await set(compactRemoteDevices$, signal);
    await set(compactConnectorSnapshots$, signal);
    return result;
  }),
);

export const cronCompactChatThreadSnapshotsRoutes: readonly RouteEntry[] = [
  {
    route: cronCompactChatThreadSnapshotsContract.compact,
    handler: compactChatThreadSnapshotsRoute$,
  },
];
