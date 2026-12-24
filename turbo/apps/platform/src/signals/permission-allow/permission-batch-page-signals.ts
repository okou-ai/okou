import { remoteBatchPath } from "@okouai/api-contracts/validators/remote-device-approval";
import {
  createRemoteBatchSignals,
  parseRemoteBatch,
} from "../chat-page/remote-batch.ts";
import { parseTrustedPlatformLink } from "../chat-page/trusted-platform-url.ts";
import { computed } from "ccstate";
import { createPermissionBatchSignals } from "../chat-page/permission-batch-signals.ts";
import { parsePermissionBatchActionUrl } from "../chat-page/permission-batch-action-block.ts";
import { pathname, search, hash } from "../location.ts";
import { searchParams$ } from "../route.ts";

export const permissionBatchPageDescriptor$ = computed((get) => {
  const params = get(searchParams$);
  // The resource graph verifies URL claims before allowing a mutation.
  const link = parseTrustedPlatformLink(`${pathname()}${search()}${hash()}`);
  const parsed =
    link &&
    parsePermissionBatchActionUrl(link, {
      threadId: params.get("threadId") ?? "",
    });
  return parsed?.status === "valid" ? parsed.descriptor : null;
});

/** The route identity owns the graph; setup only waits for and displays it. */
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.expiresIn$
export const permissionBatchPageSignals$ = computed((get) => {
  const descriptor = get(permissionBatchPageDescriptor$);
  return descriptor ? createPermissionBatchSignals(descriptor) : null;
});

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.duration$
export const remoteBatchPage$ = computed((get) => {
  const params = get(searchParams$);
  const link = parseTrustedPlatformLink(pathname() + search() + hash());
  if (!link || link.url.pathname !== remoteBatchPath) {
    return null;
  }
  const parsed = parseRemoteBatch(link, {
    threadId: params.get("threadId") ?? "",
  });
  return parsed.status === "valid"
    ? createRemoteBatchSignals(parsed.descriptor.batch)
    : null;
});
