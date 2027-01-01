import {
  syncFrontierContract,
  type SyncFrontierStream,
} from "@okouai/api-contracts/contracts/sync-frontier";
import { mockApi } from "../msw-contract.ts";
import { mockedClerk } from "../../__tests__/mock-auth.ts";

function defaultStream(since: number | undefined): SyncFrontierStream {
  if (since === undefined) {
    return {
      action: "snapshot",
      headSeq: 0,
      url: null,
      hasTail: true,
    };
  }
  return {
    action: "delta",
    headSeq: since + 1,
  };
}

export const apiSyncFrontierHandlers = [
  mockApi(syncFrontierContract.read, ({ query, respond }) => {
    return respond(200, {
      userId: mockedClerk.user?.id ?? "user_test",
      orgId: mockedClerk.organization?.id ?? "org_test",
      chatThreads: defaultStream(query.chatThreads),
      projects: defaultStream(query.projects),
      artifacts: defaultStream(query.artifacts),
      artifactFavorites: defaultStream(query.artifactFavorites),
      connectorAccounts: defaultStream(query.connectorAccounts),
      connectorPermissions: defaultStream(query.connectorPermissions),
      devices: defaultStream(query.devices),
    });
  }),
];
