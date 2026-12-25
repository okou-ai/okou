import { command, state, type Command, type State } from "ccstate";
import { throwIfAbort } from "../../utils.ts";
import type { OkouBrowserClient } from "@okouai/browser-extension-client";
import type { ViewerTarget } from "../viewer/types.ts";
import type { CdpClient } from "./client.ts";
import {
  CdpFault,
  isRecord,
  isRecoverableReadFailure,
  requestDetails,
} from "./errors.ts";
import { nativeFault, nativeReadFault, recoverCdpFault } from "./native.ts";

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
      readonly error: unknown;
    };

type MembershipCheck =
  string | { readonly targetId: string; readonly onChange: "recheck" };

export interface TargetDirectory {
  readonly invalidate$: Command<void, []>;
  readonly assertWindow$: Command<Promise<void>, [AbortSignal]>;
  readonly contains$: Command<Promise<boolean>, [string, AbortSignal]>;
  readonly assertMember$: Command<
    Promise<void>,
    [MembershipCheck, AbortSignal]
  >;
  readonly read$: Command<Promise<readonly ViewerTarget[]>, [AbortSignal]>;
  readonly resolve$: Command<Promise<TargetResolution>, [string, AbortSignal]>;
}

function createWindowLookup(client: CdpClient) {
  return command(
    (_context, targetId: string, signal: AbortSignal): Promise<unknown> => {
      return recoverCdpFault(
        client.request(
          "Browser.getWindowForTarget",
          { targetId },
          undefined,
          undefined,
          signal,
        ),
        (error) => {
          throw new CdpFault(
            error.code === -32_601 ? "unsupported-capability" : "scope",
            "Window membership could not be verified. Scoped viewing is unavailable.",
            error.code,
            requestDetails(error),
            { readOnly: isRecoverableReadFailure(error) },
          );
        },
        signal,
      );
    },
  );
}

function createWindowAssertion(
  native: OkouBrowserClient,
  windowId: number,
  revision$: State<number>,
  assertNative$: Command<void, [AbortSignal]>,
): TargetDirectory["assertWindow$"] {
  return command(async ({ get, set }, signal: AbortSignal) => {
    set(assertNative$, signal);
    const revision = get(revision$);
    const observation = await recoverCdpFault(
      native.call("getWindow", { windowId }, signal),
      (fault) => {
        throw nativeReadFault(fault.cause);
      },
      signal,
    );
    set(assertNative$, signal);
    if (revision !== get(revision$)) {
      throw new CdpFault(
        "scope",
        "Window membership changed during verification.",
      );
    }
    if (observation.value?.id !== windowId) {
      throw new CdpFault(
        "scope",
        "The assigned browser window is unavailable.",
      );
    }
  });
}

function createTargetResolution(
  read$: TargetDirectory["read$"],
  assertWindow$: TargetDirectory["assertWindow$"],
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
        set(assertWindow$, signal),
      ]);
      signal.throwIfAborted();
      if (targets.status === "rejected") {
        throwIfAbort(targets.reason);
      }
      if (window.status === "rejected") {
        throwIfAbort(window.reason);
        return { kind: "window-error", error: window.reason };
      }
      if (targets.status === "rejected") {
        return { kind: "inventory-error", error: targets.reason };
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
  const assertWindow$ = createWindowAssertion(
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
    ): Promise<boolean> => {
      set(assertNative$, signal);
      const { targetId, onChange } =
        typeof target === "string"
          ? { targetId: target, onChange: "fail" }
          : target;
      const revision = get(revision$);
      const result = await set(lookup$, targetId, signal);
      set(assertNative$, signal);
      if (!isRecord(result) || !Number.isSafeInteger(result.windowId)) {
        throw new CdpFault(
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
      throw new CdpFault(
        "scope",
        "Window membership changed during verification.",
      );
    },
  );
  const assertMember$ = command(
    async ({ set }, target: MembershipCheck, signal: AbortSignal) => {
      if (!(await set(contains$, target, signal))) {
        throw new CdpFault(
          "scope",
          "This target is outside the selected window.",
        );
      }
    },
  );
  const read$ = command(
    async ({ set }, signal: AbortSignal): Promise<readonly ViewerTarget[]> => {
      set(assertNative$, signal);
      const raw: unknown = await client.request(
        "Target.getTargets",
        undefined,
        undefined,
        undefined,
        signal,
      );
      set(assertNative$, signal);
      if (!isRecord(raw) || !Array.isArray(raw.targetInfos)) {
        throw new CdpFault("protocol", "Invalid browser target list.");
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
  const resolve$ = createTargetResolution(read$, assertWindow$);
  return {
    invalidate$,
    assertWindow$,
    contains$,
    assertMember$,
    read$,
    resolve$,
  };
}
