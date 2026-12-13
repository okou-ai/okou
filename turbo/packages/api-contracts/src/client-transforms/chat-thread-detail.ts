import { chatThreadByIdContract } from "../contracts/chat-threads";
import type { ClientResponseTransform } from "./types";

// Installed iOS builds decode `cancellationRecoveryPending` as a required
// boolean. Queued runs are gated by the thread's active run row, so those
// builds always receive false. Set maxVersion once a release without the
// reader is published; remove this entry, the route mount and the test after
// the enforced iOS minimum excludes the last reading build.
export const chatThreadDetailTransforms: readonly ClientResponseTransform[] = [
  {
    client: "ios",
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
  },
];
