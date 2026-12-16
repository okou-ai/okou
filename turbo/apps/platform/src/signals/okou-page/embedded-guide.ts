import { command, computed, state } from "ccstate";
import { boolean, literal, object, string } from "zod";
import {
  derivePlatformServiceOrigin,
  okouAppWorkerPreviewJobRef,
} from "@okouai/core/platform-service-origin";
import { authenticatedSessionKey$, clerk$, currentUserInfo$ } from "../auth.ts";
import { localStorageSignals } from "../external/local-storage.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { navigateToNewChat$ } from "./nav.ts";
import { collapseGuide } from "./guide-motion.ts";
import { onRef } from "../utils.ts";

const configuration = object({
  guide: object({ icon: literal("trophy"), label: string().min(1).max(80) }),
});
const badgeSchema = object({
  type: literal("guide.badge"),
  text: string().max(6),
  complete: boolean(),
  label: string().max(120),
  introduce: boolean().optional(),
  trophy: string().max(512).optional(),
});
const internalBadge$ = state<{
  text: string;
  complete: boolean;
  label: string;
  trophy: string | undefined;
} | null>(null);
const mountedFrame$ = state<{
  frame: HTMLIFrameElement;
  origin: string;
  signal: AbortSignal;
  markIntroduced: () => void;
} | null>(null);
const internalOpen$ = state(false);
export const guideOpen$ = computed((get) => {
  return get(internalOpen$);
});
export const guideBadge$ = computed((get) => {
  return get(internalBadge$);
});
const trophy$ = state<HTMLImageElement | null>(null);
const motion$ = state<ReturnType<typeof collapseGuide>>(null);
export const guideTrophyRef$ = onRef(
  command(({ set }, image: HTMLImageElement, signal: AbortSignal) => {
    set(trophy$, image);
    signal.addEventListener("abort", () => {
      set(trophy$, null);
    });
  }),
);

const dismissGuide$ = command(
  ({ get, set }, action: "guide.close" | "guide.chat" | "guide.workflows") => {
    const mounted = get(mountedFrame$);
    if (!mounted || !get(internalOpen$) || get(motion$)) {
      return;
    }
    const { frame, origin, signal } = mounted;
    // Stop any recording immediately, even if the user is switching tabs.
    frame.contentWindow?.postMessage("guide.dismissed", origin);
    const finish = () => {
      if (signal.aborted) {
        return;
      }
      set(internalOpen$, false);
      if (action === "guide.chat") {
        set(navigateToNewChat$, signal);
      } else if (action === "guide.workflows") {
        set(detachedNavigateTo$, ROUTES.workflows);
      }
    };
    const panel = frame.closest<HTMLElement>('[data-slot="dialog-content"]');
    const trophy = get(trophy$);
    const motion =
      panel && trophy ? collapseGuide(panel, trophy, finish) : null;
    if (motion) {
      set(motion$, motion);
    } else {
      finish();
    }
  },
);

export const setGuideOpen$ = command(({ get, set }, open: boolean) => {
  if (!open && get(mountedFrame$)) {
    set(dismissGuide$, "guide.close");
    return;
  }
  if (open) {
    get(mountedFrame$)?.markIntroduced();
  }
  get(motion$)?.cancel();
  set(motion$, null);
  set(internalOpen$, open);
});

// The campaign owns the illustration. Only load the hashed SVG emitted by
// its first-party asset build, never an arbitrary URL supplied by a frame.
function trophyUrl(value: string | undefined, origin: string) {
  if (
    value?.startsWith(origin + "/assets/") &&
    /^trophy-[a-zA-Z0-9_-]+\.svg$/u.test(
      value.slice(origin.length + "/assets/".length),
    )
  ) {
    return value;
  }
  return undefined;
}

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
      canNavigate: true,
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
      const introduced = localStorageSignals(
        `guide-introduced:${guide.userId}:${guide.label}`,
      );
      let receivedBadge = false;
      set(mountedFrame$, {
        frame,
        origin,
        signal,
        markIntroduced: () => {
          receivedBadge = true;
          set(introduced.set$, "1");
        },
      });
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
          if (
            event.data === "guide.close" ||
            event.data === "guide.chat" ||
            event.data === "guide.workflows"
          ) {
            set(dismissGuide$, event.data);
            return;
          }
          const badge = badgeSchema.safeParse(event.data);
          if (badge.success) {
            set(internalBadge$, {
              ...badge.data,
              trophy: trophyUrl(badge.data.trophy, origin),
            });
            const first = !receivedBadge;
            receivedBadge = true;
            if (
              first &&
              badge.data.introduce &&
              !badge.data.complete &&
              !set(introduced.readFresh$)
            ) {
              set(setGuideOpen$, true);
            }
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
