import { uuid } from "zod";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import { apiClient$ } from "../api-client.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { accept } from "../../lib/accept.ts";
import { jsonParseOr } from "../utils.ts";
import {
  remoteBatchItems,
  remoteBatchPath,
} from "@okouai/api-contracts/validators/remote-device-approval";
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
export const permissionBatchPageSignals$ = computed((get) => {
  const descriptor = get(permissionBatchPageDescriptor$);
  return descriptor ? createPermissionBatchSignals(descriptor) : null;
});

export const remoteBatchPage$ = computed(async (get) => {
  const params = get(searchParams$);
  const link = parseTrustedPlatformLink(pathname() + search() + hash());
  if (!link || link.url.pathname !== remoteBatchPath) {
    return null;
  }
  if (params.size === 1 && !link.url.hash) {
    const id = uuid().safeParse(params.get("actionId"));
    if (!id.success) {
      return null;
    }
    if (!(await get(featureSwitches$))[FeatureSwitchKey.RemoteAgentSessions]) {
      return null;
    }
    const response = await accept(
      get(apiClient$)(remoteDevicesContract).accessRequest({
        params: { actionId: id.data },
      }),
      [200, 404],
    );
    if (response.status !== 200 || response.body.actionId !== id.data) {
      return null;
    }
    const rows = remoteBatchItems.safeParse(
      jsonParseOr(response.body.items, null),
    );
    return rows.success
      ? createRemoteBatchSignals({
          rows: rows.data,
          request: { actionId: id.data, status: response.body.status },
        })
      : null;
  }
  const parsed = parseRemoteBatch(link, {
    threadId: params.get("threadId") ?? "",
  });
  return parsed.status === "valid"
    ? createRemoteBatchSignals(parsed.descriptor.batch)
    : null;
});
