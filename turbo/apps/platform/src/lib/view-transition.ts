import { detach, Reason } from "../signals/utils.ts";
import { captureSentryLogError } from "./sentry.ts";

async function observeAnimation(transition: ViewTransition): Promise<void> {
  const [update, ready, finished] = await Promise.allSettled([
    transition.updateCallbackDone,
    transition.ready,
    transition.finished,
  ]);

  // Chrome can skip the animation between capturing the two views.
  if (
    update.status === "fulfilled" &&
    finished.status === "fulfilled" &&
    ready.status === "rejected" &&
    ready.reason instanceof DOMException &&
    ready.reason.name === "InvalidStateError" &&
    ready.reason.message.endsWith("Viewport size changed")
  ) {
    return;
  }

  // The browser can reject all three promises with the same exception.
  // The caller already receives the original update failure.
  const seen = new Set<unknown>();
  if (update.status === "rejected") {
    seen.add(update.reason);
  }
  for (const result of [ready, finished]) {
    if (result.status === "rejected" && !seen.has(result.reason)) {
      seen.add(result.reason);
      captureSentryLogError("ViewTransition", [result.reason]);
    }
  }
}

/** Let the caller continue as soon as the update runs, before animation ends. */
export function updateWithViewTransition(
  options: StartViewTransitionOptions,
): Promise<void> {
  const transition = document.startViewTransition(options);
  detach(observeAnimation(transition), Reason.DomCallback, "view transition");
  return transition.updateCallbackDone;
}
