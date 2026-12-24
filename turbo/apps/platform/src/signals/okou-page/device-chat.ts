import { command, computed, state } from "ccstate";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { pageVersion$ } from "../page-signal.ts";
import { createFolderAccess } from "../remote-devices.ts";
import { resetSignal } from "../utils.ts";
import { createComputerChatComposer } from "./workspace-composer-signals.ts";

export const referenceAccess = createFolderAccess();
export const dialogAccess = createFolderAccess();
const reset$ = resetSignal();
const session$ = state<{
  page: number;
  composer: ReturnType<typeof createComputerChatComposer>;
} | null>(null);
// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.create.imageSize$
export const deviceChat$ = computed((get) => {
  const session = get(session$);
  return session?.page === get(pageVersion$) ? session.composer : null;
});
export const closeDeviceChat$ = command(({ set }) => {
  set(reset$);
  set(session$, null);
});
export const openDeviceChat$ = command(
  async ({ get, set }, device: RemoteDirectoryDevice, parent: AbortSignal) => {
    const signal = set(reset$, parent);
    const composer = createComputerChatComposer();
    set(composer.setup$, signal);
    const page = get(pageVersion$);
    signal.addEventListener(
      "abort",
      () => {
        set(session$, null);
      },
      { once: true },
    );
    await set(
      composer.draft.seed$,
      {
        content: `@${device.displayName} `,
        userMessage: {
          version: 1,
          parts: [
            {
              type: "remote_device",
              deviceId: device.id,
              nameSnapshot: device.displayName,
            },
            { type: "text", text: " " },
          ],
        },
        attachments: [],
      },
      signal,
    );
    signal.throwIfAborted();
    set(session$, { page, composer });
  },
);
