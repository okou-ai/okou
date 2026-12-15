import { reverify$ } from "./reverification.ts";
import { command, computed, state } from "ccstate";
import { remoteDevicesContract } from "@okouai/api-contracts/client/remote-devices";
import type {
  RemoteAudience,
  RemoteDeviceDirectoryItem,
} from "@okouai/api-contracts/contracts/remote-devices";
import { accept } from "../lib/accept.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedIdentity$ } from "./auth.ts";
import { orgMembers$, refreshOrgMembers$ } from "./external/org-members.ts";
import { invalidateRemoteDeviceDirectory$ } from "./remote-devices.ts";

interface SharingDraft {
  readonly initial: RemoteAudience;
  readonly id: string;
  readonly name: string;
  readonly scope: RemoteAudience["scope"];
  readonly userIds: string[];
}

const draft$ = state<SharingDraft | null>(null);
export const sharingDraft$ = computed((get) => {
  return get(draft$);
});
export const editSharing$ = command(
  ({ set }, device: RemoteDeviceDirectoryItem | null) => {
    const policy = device?.sharing;
    if (!device || !policy) {
      set(draft$, null);
      return;
    }
    set(refreshOrgMembers$);
    set(draft$, {
      initial: policy,
      id: device.id,
      name: device.displayName,
      scope: policy.scope,
      userIds: policy.scope === "members" ? policy.userIds : [],
    });
  },
);
export const sharingMembers$ = computed(async (get) => {
  const [members, identity] = await Promise.all([
    get(orgMembers$),
    get(authenticatedIdentity$),
  ]);
  return members.filter((member) => {
    return member.userId !== identity.userId;
  });
});
export const changeSharing$ = command(
  (
    { get, set },
    change: RemoteAudience["scope"] | { userId: string; checked: boolean },
  ) => {
    const draft = get(draft$);
    if (!draft) {
      return;
    }
    if (typeof change === "string") {
      set(draft$, { ...draft, scope: change });
    } else {
      const ids = new Set(draft.userIds);
      if (change.checked) {
        ids.add(change.userId);
      } else {
        ids.delete(change.userId);
      }
      set(draft$, { ...draft, userIds: [...ids] });
    }
  },
);
export const saveSharing$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const draft = get(draft$);
    if (!draft) {
      return;
    }
    const body: RemoteAudience =
      draft.scope === "members"
        ? { scope: "members", userIds: draft.userIds }
        : { scope: draft.scope };
    const before = draft.initial;
    if (
      before.scope !== "organization" &&
      (body.scope === "organization" ||
        (body.scope === "members" &&
          body.userIds.some((id) => {
            return before.scope !== "members" || !before.userIds.includes(id);
          })))
    ) {
      await set(reverify$, signal);
      if (get(draft$) !== draft) {
        return;
      }
    }
    await accept(
      get(apiClient$)(remoteDevicesContract).setSharing({
        params: { deviceId: draft.id },
        body,
        fetchOptions: { signal },
      }),
      [204],
      signal,
    );
    signal.throwIfAborted();
    set(invalidateRemoteDeviceDirectory$);
    if (get(draft$) === draft) {
      set(draft$, null);
    }
  },
);
