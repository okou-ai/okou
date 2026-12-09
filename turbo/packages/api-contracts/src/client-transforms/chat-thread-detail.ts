import { chatThreadByIdContract } from "../contracts/chat-threads";
import type { ClientResponseTransform } from "./types";

// Installed iOS and Android builds decode `cancellationRecoveryPending` as a
// required boolean. Queued runs are gated by the thread's active run row, so
// those builds always receive false. Set each client's maxVersion once a
// release without the reader is published; remove its entry, the route mount
// and the test after the enforced minimum excludes the last reading build.
export const chatThreadDetailTransforms: readonly ClientResponseTransform[] = (
  ["ios", "android"] as const
).map((client) => {
  return {
    client,
    method: chatThreadByIdContract.get.method,
    path: chatThreadByIdContract.get.path,
    status: 200,
    maxVersion: null,
    since: "#54814",
    transform: (body) => {
      return {
        ...chatThreadByIdContract.get.responses[200].parse(body),
        cancellationRecoveryPending: false,
      };
    },
  };
});
