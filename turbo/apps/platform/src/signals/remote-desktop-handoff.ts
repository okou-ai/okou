import type { interactiveChannel } from "@okouai/core/node-tunnel/browser";
import { timeout } from "signal-timers";
import { privacyStyles } from "../lib/desktop/privacy.ts";
import { createDeferredPromise } from "./utils.ts";

type Channel = ReturnType<typeof interactiveChannel>;
const devices = [
  undefined,
  "Mac",
  "iPhone",
  "iPad",
  "browser",
  "Android",
  "other",
] as const;
type Device = NonNullable<(typeof devices)[number]>;

export type DesktopHandoff =
  | { kind: "confirm"; device: Device; answer(accepted: boolean): void }
  | { kind: "replaced"; device: Device };

function deviceName(code: number): Device {
  const device = devices[code];
  if (!device) {
    throw new Error("Invalid desktop device");
  }
  return device;
}

export async function replacement(channel: Channel): Promise<DesktopHandoff> {
  return { kind: "replaced", device: deviceName((await channel.read(1))[0]) };
}

export async function claimDesktop(
  channel: Channel,
  update: (phase: DesktopHandoff | "connecting") => void,
  signal: AbortSignal,
) {
  const code = (await channel.read(1))[0];
  signal.throwIfAborted();
  if (!code) {
    return undefined;
  }
  const device = deviceName(code);
  const decision = createDeferredPromise<boolean>(signal);
  function answer(accepted: boolean) {
    if (!decision.settled()) {
      decision.resolve(accepted);
    }
  }
  update({ kind: "confirm", device, answer });
  timeout(
    () => {
      answer(false);
    },
    60_000,
    { signal },
  );
  const accepted = await decision.promise;
  signal.throwIfAborted();
  if (!accepted) {
    return false;
  }
  update("connecting");
  await channel.write(Uint8Array.of(1));
  const style = privacyStyles[(await channel.read(1))[0]];
  if (!style) {
    throw new Error("Invalid inherited privacy screen");
  }
  return style;
}
