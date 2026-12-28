import { command, state, type Command, type State } from "ccstate";
import { throwIfAbort } from "../../utils.ts";
import {
  BrowserBridgeError,
  type OkouBrowserClient,
} from "@okouai/browser-extension-client";
import type { ViewerTarget } from "../viewer/types.ts";
import type { CdpClient } from "./client.ts";
import {
  CdpFault,
  isRecord,
  isRecoverableReadFailure,
  requestDetails,
} from "./errors.ts";
import { nativeFault, nativeReadFault } from "./native.ts";

export function pageTarget(info: unknown): ViewerTarget | null {
  if (!isRecord(info) || info.type !== "page" || info.subtype === "prerender") {
    return null;
  }
  if (typeof info.targetId !== "string" || !info.targetId) {
    throw new CdpFault(
      "protocol",
      "The browser returned an invalid page target.",
    );
  }
  return Object.freeze({
    id: info.targetId,
    blank: info.url === "about:blank",
    title:
      typeof info.title === "string" && info.title.trim()
        ? info.title.slice(0, 512)
        : "",
  });
}

export type TargetResolution =
  | { readonly kind: "present" | "absent" }
  | {
      readonly kind: "window-error" | "inventory-error";
      readonly error: CdpFault;
    };

type MembershipCheck =
  string | { readonly targetId: string; readonly onChange: "recheck" };

export interface TargetDirectory {
  readonly invalidate$: Command<void, []>;
  readonly probeWindow$: Command<Promise<CdpFault | null>, [AbortSignal]>;
  readonly contains$: Command<
    Promise<boolean | CdpFault>,
    [MembershipCheck, AbortSignal]
  >;
  readonly assertMember$: Command<
    Promise<void>,
    [MembershipCheck, AbortSignal]
  >;
  readonly read$: Command<
    Promise<readonly ViewerTarget[] | CdpFault>,
    [AbortSignal]
  >;
  readonly resolve$: Command<Promise<TargetResolution>, [string, AbortSignal]>;
}

function createWindowLookup(client: CdpClient) {
  return command(async (_context, targetId: string, signal: AbortSignal) => {
    const window = await client.exchange(
      "Browser.getWindowForTarget",
      { targetId },
      undefined,
      undefined,
      signal,
    );
    signal.throwIfAborted();
    if (window instanceof CdpFault) {
      return new CdpFault(
        window.code === -32_601 ? "unsupported-capability" : "scope",
        "Window membership could not be verified. Scoped viewing is unavailable.",
        window.code,
        requestDetails(window),
        { readOnly: isRecoverableReadFailure(window) },
      );
    }
    return window;
  });
}

function createWindowProbe(
  native: OkouBrowserClient,
  windowId: number,
  revision$: State<number>,
  assertNative$: Command<void, [AbortSignal]>,
): TargetDirectory["probeWindow$"] {
  return command(async ({ get, set }, signal: AbortSignal) => {
    set(assertNative$, signal);
    const revision = get(revision$);
    // The extension SDK rejects for both transport loss and native read refusal.
    const [lookup] = await Promise.allSettled([
      native.call("getWindow", { windowId }, signal),
    ]);
    signal.throwIfAborted();
    if (lookup.status === "rejected") {
      throwIfAbort(lookup.reason);
      if (!(lookup.reason instanceof BrowserBridgeError)) {
        throw lookup.reason;
      }
      return nativeReadFault(lookup.reason);
    }
    const observation = lookup.value;
    set(assertNative$, signal);
    if (revision !== get(revision$)) {
      return new CdpFault(
        "scope",
        "Window membership changed during verification.",
      );
    }
    if (observation.value?.id !== windowId) {
      return new CdpFault(
        "scope",
        "The assigned browser window is unavailable.",
      );
    }
    return null;
  });
}

function createTargetResolution(
  read$: TargetDirectory["read$"],
  probeWindow$: TargetDirectory["probeWindow$"],
): TargetDirectory["resolve$"] {
  return command(
    async (
      { set },
      targetId: string,
      signal: AbortSignal,
    ): Promise<TargetResolution> => {
      // These are independent proofs; neither a lookup error nor native IDs prove absence.
      const [targets, window] = await Promise.allSettled([
        set(read$, signal),
        set(probeWindow$, signal),
      ]);
      signal.throwIfAborted();
      if (targets.status === "rejected") {
        throw targets.reason;
      }
      if (window.status === "rejected") {
        throw window.reason;
      }
      if (window.value) {
        return { kind: "window-error", error: window.value };
      }
      if (targets.value instanceof CdpFault) {
        return { kind: "inventory-error", error: targets.value };
      }
      return {
        kind: targets.value.some((target) => {
          return target.id === targetId;
        })
          ? "present"
          : "absent",
      };
    },
  );
}

/** Native invalidations revoke observations, never replace authoritative CDP IDs. */
export function createTargetDirectory(
  client: CdpClient,
  windowId: number,
  native: OkouBrowserClient,
): TargetDirectory {
  const resources = { native, client };
  const revision$ = state(0);
  const invalidate$ = command(({ set }) => {
    set(revision$, (revision) => {
      return revision + 1;
    });
  });
  const assertNative$ = command((_context, signal: AbortSignal) => {
    const { native, client } = resources;
    signal.throwIfAborted();
    if (native.signal.aborted || client.signal.aborted) {
      throw nativeFault(native.signal.reason);
    }
  });
  const probeWindow$ = createWindowProbe(
    native,
    windowId,
    revision$,
    assertNative$,
  );
  const lookup$ = createWindowLookup(client);
  const contains$ = command(
    async (
      { get, set },
      target: MembershipCheck,
      signal: AbortSignal,
    ): Promise<boolean | CdpFault> => {
      set(assertNative$, signal);
      const { targetId, onChange } =
        typeof target === "string"
          ? { targetId: target, onChange: "fail" }
          : target;
      const revision = get(revision$);
      const result = await set(lookup$, targetId, signal);
      set(assertNative$, signal);
      if (result instanceof CdpFault) {
        return result;
      }
      if (!isRecord(result) || !Number.isSafeInteger(result.windowId)) {
        return new CdpFault(
          "scope",
          "The browser returned invalid window membership.",
        );
      }
      const member = result.windowId === windowId;
      if (revision === get(revision$)) {
        return member;
      }
      // An unrelated tab can invalidate a positive read. Renew only the
      // read, once, while the original operation still owns the selection.
      if (member && onChange === "recheck") {
        return await set(contains$, targetId, signal);
      }
      return new CdpFault(
        "scope",
        "Window membership changed during verification.",
      );
    },
  );
  const assertMember$ = command(
    async ({ set }, target: MembershipCheck, signal: AbortSignal) => {
      const member = await set(contains$, target, signal);
      signal.throwIfAborted();
      if (member instanceof CdpFault) {
        throw member;
      }
      if (!member) {
        throw new CdpFault(
          "scope",
          "This target is outside the selected window.",
        );
      }
    },
  );
  const read$ = command(
    async (
      { set },
      signal: AbortSignal,
    ): Promise<readonly ViewerTarget[] | CdpFault> => {
      set(assertNative$, signal);
      const raw: unknown = await client.exchange(
        "Target.getTargets",
        undefined,
        undefined,
        undefined,
        signal,
      );
      set(assertNative$, signal);
      if (raw instanceof CdpFault) {
        return raw;
      }
      if (!isRecord(raw) || !Array.isArray(raw.targetInfos)) {
        return new CdpFault("protocol", "Invalid browser target list.");
      }
      const pages: ViewerTarget[] = [];
      for (const info of raw.targetInfos as unknown[]) {
        const page = pageTarget(info);
        if (page) {
          pages.push(page);
        }
      }
      return Object.freeze(pages);
    },
  );
  const resolve$ = createTargetResolution(read$, probeWindow$);
  return {
    invalidate$,
    probeWindow$,
    contains$,
    assertMember$,
    read$,
    resolve$,
  };
}
