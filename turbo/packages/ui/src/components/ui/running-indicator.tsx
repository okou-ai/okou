import { type AnimationEvent, type HTMLAttributes } from "react";
import { cn } from "../../lib/utils";

type RunningIndicatorProps = HTMLAttributes<HTMLSpanElement>;

function synchronizeAnimation({
  currentTarget,
}: AnimationEvent<HTMLSpanElement>) {
  // CSS recreates animations after an ancestor stops being display:none.
  // Align every start to the same document timeline origin, including restarts,
  // so every running indicator on the page pulses as one.
  for (const animation of currentTarget.getAnimations()) {
    animation.startTime = 0;
  }
}

/**
 * A decorative dot with a ripple; its owner supplies localized status text.
 * Only the ripple animates: WebKit spends main-thread time on every running
 * CSS animation even when it only moves `transform` and `opacity`, so a list
 * of running chats keeps one animation per row and every row shares one
 * phase. The ripple sets `transform` directly rather than Tailwind's
 * `translate`/`scale` utilities: the keyframes animate `transform`, and the
 * individual properties would compose on top of that animation instead of
 * being replaced by it, which would double the centring offset for the whole
 * cycle. Its resting values match the animation's 0% frame so a layer that has
 * not started yet — iOS WebKit after the mobile sidebar becomes visible — still
 * sits where the first frame puts it.
 */
function RunningIndicator({ className, ...rest }: RunningIndicatorProps) {
  return (
    <span
      aria-hidden="true"
      className={cn(
        "relative inline-flex size-[0.86rem] rounded-full text-sky-600",
        className,
      )}
      {...rest}
    >
      <span
        className="absolute top-1/2 left-1/2 rounded-[inherit] origin-center size-[calc(100%-5px)] bg-current opacity-[0.43] [transform:translate(-50%,-50%)_scale(0.76)]"
        aria-hidden
      />
      <span
        className="absolute top-1/2 left-1/2 rounded-[inherit] origin-center size-[calc(100%-3px)] border border-current opacity-0 [transform:translate(-50%,-50%)_scale(0.8)] animate-running-indicator-ripple"
        onAnimationStart={synchronizeAnimation}
        aria-hidden
      />
    </span>
  );
}

export { RunningIndicator, type RunningIndicatorProps };
