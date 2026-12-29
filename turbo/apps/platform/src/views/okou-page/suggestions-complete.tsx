import type { CSSProperties } from "react";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { cn, Skeleton } from "@okouai/ui";
import { forYouCompleteIllustration } from "../../lib/for-you-artwork.ts";
import {
  focusSuggestionTitleOnRef$,
  forYouReflection$,
} from "../../signals/okou-page/agent-suggestion-session.ts";

// Brand colours from the Okou palette: Dark Pink #ff96a9, Pink #ffc6e2, Dark
// Blue #3363d3, Blue #82cffb and Orange #ffa500. Each burst draws its long rays
// in the darker colour and its short rays and centre ring in the lighter one;
// every fourth tip sparks Orange. Tailwind's scanner is text-based, so every
// colour is spelled out as a literal class.
const FIREWORK_PINK = {
  trail: "bg-[linear-gradient(to_top,transparent,#ff96a9)]",
  longRay: "bg-[linear-gradient(to_top,transparent,#ff96a9_55%)]",
  shortRay: "bg-[linear-gradient(to_top,transparent,#ffc6e2_55%)]",
  longTip: "bg-[#ff96a9]",
  shortTip: "bg-[#ffc6e2]",
} as const;

const FIREWORK_BLUE = {
  trail: "bg-[linear-gradient(to_top,transparent,#3363d3)]",
  longRay: "bg-[linear-gradient(to_top,transparent,#3363d3_55%)]",
  shortRay: "bg-[linear-gradient(to_top,transparent,#82cffb_55%)]",
  longTip: "bg-[#3363d3]",
  shortTip: "bg-[#82cffb]",
} as const;

const FIREWORK_SPARK = "bg-[#ffa500]";

// Four bursts around the illustration, positioned relative to it and staggered
// so they pop one after another: a large pink one top right, a blue one top
// left, and two small ones low on either side. `reach` is the burst's outer
// radius in px; `rays` alternates long and short rays. Each burst climbs 1.8
// and drops 0.35 times its reach.
const FIREWORKS = [
  {
    position:
      "top-[24%] left-[84%] [--firework-delay:0ms] [--firework-climb:47px] [--firework-drop:9px]",
    reach: 26,
    rays: 20,
    rotate: 3,
    colors: FIREWORK_PINK,
  },
  {
    position:
      "top-[25%] left-[13%] [--firework-delay:240ms] [--firework-climb:34px] [--firework-drop:7px]",
    reach: 19,
    rays: 16,
    rotate: 11,
    colors: FIREWORK_BLUE,
  },
  {
    position:
      "top-[52%] left-[101%] [--firework-delay:460ms] [--firework-climb:18px] [--firework-drop:4px]",
    reach: 10,
    rays: 12,
    rotate: 6,
    colors: FIREWORK_PINK,
  },
  {
    position:
      "top-[56%] left-[-3%] [--firework-delay:620ms] [--firework-climb:14px] [--firework-drop:3px]",
    reach: 8,
    rays: 10,
    rotate: 17,
    colors: FIREWORK_BLUE,
  },
] as const;

// Four-point sparkles that twinkle in the gaps between the bursts.
const FIREWORK_SPARKLES = [
  {
    position:
      "top-[7%] left-[69%] -mt-[4.5px] -ml-[4.5px] size-[9px] [--firework-delay:300ms]",
    color: FIREWORK_SPARK,
  },
  {
    position:
      "top-[9%] left-[29%] -mt-[3.5px] -ml-[3.5px] size-[7px] [--firework-delay:520ms]",
    color: FIREWORK_PINK.longTip,
  },
  {
    position:
      "top-[8%] left-[98%] -mt-[3.5px] -ml-[3.5px] size-[7px] [--firework-delay:700ms]",
    color: FIREWORK_BLUE.longTip,
  },
  {
    position:
      "top-[44%] left-[2%] -mt-[3.5px] -ml-[3.5px] size-[7px] [--firework-delay:820ms]",
    color: FIREWORK_SPARK,
  },
] as const;

type FireworkConfig = (typeof FIREWORKS)[number];

// A ray's angle and radii are computed per ray, so they reach the keyframes as
// custom properties; everything visual stays in the class lists.
function fireworkRayVars({
  angle,
  inner,
  outer,
}: {
  readonly angle: number;
  readonly inner: number;
  readonly outer: number;
}): CSSProperties {
  const vars: Record<string, string> = {
    "--firework-angle": `${angle}deg`,
    "--firework-inner": `${inner}px`,
    "--firework-outer": `${outer}px`,
    "--firework-length": `${outer - inner}px`,
  };
  return vars as CSSProperties;
}

function Firework({ firework }: { readonly firework: FireworkConfig }) {
  const { reach, rays, rotate, colors } = firework;
  return (
    <span
      className={cn(
        "absolute size-0 motion-safe:animate-firework-fall",
        firework.position,
      )}
    >
      <span
        className={cn(
          "absolute bottom-0 -left-px h-3.5 w-0.5 rounded-full opacity-0 motion-safe:animate-firework-rise",
          colors.trail,
        )}
      />
      <span
        className={cn(
          "absolute -top-0.75 -left-0.75 size-1.5 rounded-full opacity-0 motion-safe:animate-firework-flash",
          FIREWORK_SPARK,
        )}
      />
      {Array.from({ length: rays }, (_, index) => {
        const long = index % 2 === 0;
        const angle = rotate + (360 / rays) * index;
        const tip =
          index % 4 === 0
            ? FIREWORK_SPARK
            : long
              ? colors.longTip
              : colors.shortTip;
        const vars = fireworkRayVars({
          angle,
          inner: reach * (long ? 0.3 : 0.42),
          outer: reach * (long ? 1 : 0.74),
        });
        return (
          <span key={angle}>
            <span
              className={cn(
                "absolute bottom-0 h-(--firework-length) origin-bottom rounded-full opacity-0 motion-safe:animate-firework-ray",
                long ? "-left-[0.75px] w-[1.5px]" : "-left-[0.5px] w-px",
                long ? colors.longRay : colors.shortRay,
              )}
              style={vars}
            />
            <span
              className={cn(
                "absolute rounded-full opacity-0 motion-safe:animate-firework-tip",
                long
                  ? "-top-[1.5px] -left-[1.5px] size-[3px]"
                  : "-top-px -left-px size-0.5",
                tip,
              )}
              style={vars}
            />
            {!long && (
              <span
                className={cn(
                  "absolute -top-px -left-px size-0.5 rounded-full opacity-0 motion-safe:animate-firework-ring",
                  colors.shortTip,
                )}
                style={fireworkRayVars({
                  angle,
                  inner: reach * 0.2,
                  outer: reach * 0.2,
                })}
              />
            )}
          </span>
        );
      })}
    </span>
  );
}

function FireworkSparkle({
  sparkle,
}: {
  readonly sparkle: (typeof FIREWORK_SPARKLES)[number];
}) {
  return (
    <span
      className={cn(
        "absolute opacity-0 motion-safe:animate-firework-twinkle",
        sparkle.position,
      )}
    >
      <span
        className={cn(
          "absolute inset-x-0 top-1/2 -mt-px h-0.5 rounded-full",
          sparkle.color,
        )}
      />
      <span
        className={cn(
          "absolute inset-y-0 left-1/2 -ml-px w-0.5 rounded-full",
          sparkle.color,
        )}
      />
    </span>
  );
}

const LETTER_FRAME =
  "relative col-start-1 row-start-1 mx-auto -mt-12 w-full max-w-138 self-start";
const LETTER_PAPER =
  "mx-2 rounded-surface border border-surface-border bg-card px-4 pt-4 pb-16 text-foreground shadow-sm @min-[32rem]/for-you:mx-3.5 @min-[32rem]/for-you:px-7 @min-[32rem]/for-you:pt-6";

function LetterStamp() {
  return (
    <span
      aria-hidden
      className="relative shrink-0 rotate-7 bg-[#ffdaa1] p-1 [mask:linear-gradient(black_0_0)_center/calc(100%_-_5px)_calc(100%_-_5px)_no-repeat,radial-gradient(circle_at_3px_3px,transparent_1.4px,black_1.6px)_-3px_-3px/6px_6px]"
    >
      <img
        src={forYouCompleteIllustration}
        alt=""
        width={480}
        height={293}
        draggable={false}
        className="h-9 w-12 bg-[#fff4df] object-contain select-none @min-[32rem]/for-you:h-11 @min-[32rem]/for-you:w-15"
      />
    </span>
  );
}

function EnvelopeFold() {
  return (
    <div
      aria-hidden
      className="pointer-events-none relative -mt-13 h-22 overflow-hidden rounded-b-surface @min-[32rem]/for-you:h-29"
    >
      <svg
        viewBox="0 0 500 100"
        preserveAspectRatio="none"
        className="size-full"
      >
        <path
          d="M0 101V8Q0 1 7 3L250 56L493 3Q500 1 500 8V101Z"
          className="fill-[#ffdcaa] dark:fill-[#91622b]"
        />
        <path
          d="M500 8V100H250V56L493 3Q500 1 500 8"
          className="fill-[#ffd498] dark:fill-[#815424]"
        />
        <path
          d="M0 101L169 38L230 52Q250 56 270 52L331 38L500 101"
          className="fill-[#ffeac9] stroke-[#c98d44]/30 dark:fill-[#af7636]"
        />
        <path
          d="M2 4L222 51Q250 57 278 51L498 4"
          fill="none"
          className="stroke-on-filled/50 dark:stroke-overlay/50"
        />
      </svg>
      <OkouLogomark className="absolute bottom-[11%] left-1/2 h-[24%] -translate-x-1/2 text-[#ae711d] dark:text-[#ffe0af]" />
    </div>
  );
}

export function SuggestionsComplete({
  celebrate = true,
}: {
  readonly celebrate?: boolean;
}) {
  const { t } = useTranslation();
  const focusTitle = useSet(focusSuggestionTitleOnRef$);
  const note = useLoadable(forYouReflection$);
  if (note.state === "loading") {
    return (
      <div
        role="status"
        aria-label={t(($) => {
          return $.settings.shared.loading;
        })}
        className={LETTER_FRAME}
      >
        <div className={LETTER_PAPER}>
          <div className="mb-4 flex items-center justify-between">
            <Skeleton className="h-5 w-2/5" />
            <Skeleton className="h-11 w-14 @min-[32rem]/for-you:h-13 @min-[32rem]/for-you:w-17" />
          </div>
          <div className="space-y-3">
            <Skeleton className="h-3.5" />
            <Skeleton className="h-3.5 w-11/12" />
            <Skeleton className="h-3.5" />
            <Skeleton className="h-3.5 w-5/6" />
            <Skeleton className="h-3.5" />
            <Skeleton className="h-3.5 w-11/12" />
            <Skeleton className="h-3.5 w-2/3" />
          </div>
        </div>
      </div>
    );
  }
  if (note.state === "hasData" && note.data?.content.trim()) {
    return (
      <article className={LETTER_FRAME}>
        <div className={LETTER_PAPER}>
          <div className="mb-4 flex items-center justify-between gap-3">
            <h3
              ref={focusTitle}
              tabIndex={-1}
              className="text-lg font-semibold wrap-anywhere focus:outline-none mac-window:select-text"
            >
              {t(($) => {
                return $.chat.agentSuggestions.homeCard.reflection;
              })}
            </h3>
            <div aria-hidden className="flex shrink-0 items-center">
              <svg
                className="relative z-1 -mr-3 h-7 w-10 text-muted-foreground @min-[32rem]/for-you:w-14"
                viewBox="0 0 54 26"
                fill="none"
                stroke="currentColor"
              >
                {[2, 8, 14, 20].map((y) => {
                  return (
                    <path key={y} d={`M1 ${y} q7 -4 14 0t14 0t14 0t10 0`} />
                  );
                })}
              </svg>
              <LetterStamp />
            </div>
          </div>
          <p className="text-[15px] leading-[1.66] whitespace-pre-wrap wrap-anywhere mac-window:select-text">
            {note.data.content}
          </p>
        </div>
        <EnvelopeFold />
      </article>
    );
  }
  return (
    <div className="relative col-start-1 row-start-1 mx-auto flex max-w-160 flex-col items-center pt-8 text-center sm:pt-12">
      <div
        className={cn(
          "flex flex-col items-center",
          celebrate && "motion-safe:animate-completion-in",
        )}
      >
        <span aria-hidden className="pointer-events-none relative">
          <img
            src={forYouCompleteIllustration}
            alt=""
            width={480}
            height={293}
            draggable={false}
            className="h-auto w-40 select-none sm:w-48"
          />
          {celebrate &&
            FIREWORKS.map((firework) => {
              return <Firework key={firework.position} firework={firework} />;
            })}
          {celebrate &&
            FIREWORK_SPARKLES.map((sparkle) => {
              return (
                <FireworkSparkle key={sparkle.position} sparkle={sparkle} />
              );
            })}
        </span>
        <h3
          ref={focusTitle}
          tabIndex={-1}
          className="mt-5 text-xl font-semibold focus:outline-none"
        >
          {t(($) => {
            return $.chat.agentSuggestions.homeCard.completeTitle;
          })}
        </h3>
        <p className="mt-2 max-w-90 text-sm text-muted-foreground">
          {t(($) => {
            return $.chat.agentSuggestions.homeCard.completeDescription;
          })}
        </p>
      </div>
    </div>
  );
}
