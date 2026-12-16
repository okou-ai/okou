import { command, computed, state } from "ccstate";
import { boolean, literal, object, string } from "zod";
import {
  derivePlatformServiceOrigin,
  okouAppWorkerPreviewJobRef,
} from "@okouai/core/platform-service-origin";
import { authenticatedSessionKey$, clerk$, currentUserInfo$ } from "../auth.ts";
import { onRef } from "../utils.ts";

const configuration = object({
  guide: object({ icon: literal("trophy"), label: string().min(1).max(80) }),
});
const badgeSchema = object({
  type: literal("guide.badge"),
  text: string().max(6),
  complete: boolean(),
  label: string().max(120),
});
const internalBadge$ = state<{
  text: string;
  complete: boolean;
  label: string;
} | null>(null);
const mountedFrame$ = state<{
  frame: HTMLIFrameElement;
  origin: string;
} | null>(null);
const internalOpen$ = state(false);
export const guideOpen$ = computed((get) => {
  return get(internalOpen$);
});
export const guideBadge$ = computed((get) => {
  return get(internalBadge$);
});
export const setGuideOpen$ = command(({ get, set }, open: boolean) => {
  // A hidden guide keeps its draft, but must not keep recording the screen.
  const mounted = get(mountedFrame$);
  if (!open && mounted) {
    mounted.frame.contentWindow?.postMessage("guide.dismissed", mounted.origin);
  }
  set(internalOpen$, open);
});

export const embeddedGuide$ = computed(async (get) => {
  const key = get(authenticatedSessionKey$);
  const user = await get(currentUserInfo$);
  const clerk = await get(clerk$);
  if (!key || !user || user.id !== clerk.user?.id || !clerk.organization) {
    return null;
  }
  const config = configuration.safeParse(clerk.user.publicMetadata?.embeds);
  if (!config.success) {
    return null;
  }
  const origin = okouAppWorkerPreviewJobRef(location.hostname)
    ? "https://staging-www.omby.ai"
    : derivePlatformServiceOrigin(location.origin, "www");
  return {
    key,
    userId: user.id,
    orgId: clerk.organization.id,
    label: config.data.guide.label,
    src: new URL("/embedded-guide", origin).href,
  };
});

function sendTheme(
  frame: HTMLIFrameElement,
  origin: string,
  userId: string,
  orgId: string,
) {
  const root = document.documentElement;
  const style = getComputedStyle(root);
  const colors = Object.fromEntries(
    [
      "primary",
      "primary-foreground",
      "foreground",
      "muted-foreground",
      "card",
      "background",
      "border",
      "accent",
      "brand-text",
    ].map((name) => {
      return [name, style.getPropertyValue("--" + name).trim()];
    }),
  );
  frame.contentWindow?.postMessage(
    {
      type: "guide.theme",
      userId,
      orgId,
      dark: root.classList.contains("dark"),
      colors,
    },
    origin,
  );
}

export const guideFrameRef$ = onRef(
  command(
    async ({ get, set }, frame: HTMLIFrameElement, signal: AbortSignal) => {
      const guide = await get(embeddedGuide$);
      signal.throwIfAborted();
      if (!guide || signal.aborted || guide.src !== frame.src) {
        return;
      }
      const origin = new URL(guide.src).origin;
      set(mountedFrame$, { frame, origin });
      const refresh = () => {
        sendTheme(frame, origin, guide.userId, guide.orgId);
      };
      refresh();
      window.addEventListener("okou-theme-change", refresh, { signal });
      frame.addEventListener("load", refresh, { signal });
      window.addEventListener(
        "message",
        (event: MessageEvent<unknown>) => {
          if (
            event.origin !== origin ||
            !frame.contentWindow ||
            event.source !== frame.contentWindow
          ) {
            return;
          }
          if (event.data === "guide.ready") {
            refresh();
            return;
          }
          if (event.data === "guide.close") {
            set(setGuideOpen$, false);
            return;
          }
          const badge = badgeSchema.safeParse(event.data);
          if (badge.success) {
            set(internalBadge$, badge.data);
          }
        },
        { signal },
      );
      signal.addEventListener(
        "abort",
        () => {
          set(mountedFrame$, null);
          set(internalBadge$, null);
          set(setGuideOpen$, false);
        },
        { once: true },
      );
    },
  ),
);
