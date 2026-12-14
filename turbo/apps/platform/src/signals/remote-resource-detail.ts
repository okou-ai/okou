import type { RemoteDeviceConnectionKind } from "@okouai/api-contracts/contracts/remote-devices";
import { command, computed } from "ccstate";
import { searchParams$, updateSearchParams$ } from "./route.ts";
export function remoteResourceSearchParams(
  params: URLSearchParams,
  kind: RemoteDeviceConnectionKind,
  id: string,
) {
  const next = new URLSearchParams(params);
  next.set("scope", "remote-control");
  next.set("remoteResource", `${kind}:${id}`);
  return next;
}

export const remoteResource$ = computed((get) => {
  const [kind, id] = (get(searchParams$).get("remoteResource") ?? "").split(
    ":",
  );
  return id && (kind === "desktop" || kind === "ios")
    ? ({ kind, id } as const)
    : undefined;
});

export const closeRemoteResource$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  params.delete("remoteResource");
  set(updateSearchParams$, params);
});
