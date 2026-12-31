import { computed } from "ccstate";
import {
  CLIENT_TYPE_ANDROID,
  CLIENT_TYPE_APP,
  CLIENT_TYPE_HEADER,
  CLIENT_TYPE_IOS,
} from "@okouai/api-contracts/contracts/client-headers";
import { request$ } from "./hono";

// A product filter only. The legacy CLI and agent still list editor grants.
// All individual reads continue to authorize the target independently.
export const ownedArtifactLists$ = computed((get) => {
  const client = get(request$).header(CLIENT_TYPE_HEADER);
  return (
    client === CLIENT_TYPE_APP ||
    client === CLIENT_TYPE_IOS ||
    client === CLIENT_TYPE_ANDROID
  );
});
