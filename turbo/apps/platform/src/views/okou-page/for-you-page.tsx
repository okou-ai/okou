import type { CSSProperties, ReactNode } from "react";
import {
  useGet,
  useLastResolved,
  useLastLoadable,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ImageIcon, Loader2 } from "lucide-react";
import {
  Button,
  Card,
  Popover,
  PopoverContent,
  PopoverTrigger,
  Radio,
  RadioGroup,
  cn,
} from "@okouai/ui";
import { Skeleton } from "@okouai/ui/components/ui/skeleton";
import { useTranslation } from "react-i18next";
import {
  type AgentSuggestionEntry,
  suggestionSession$,
  reloadSuggestionSession$,
} from "../../signals/okou-page/agent-suggestion-session.ts";
import {
  type ForYouDeck,
  initialForYouDeck$,
  forYouPreview$,
  forYouList$,
  markForYouCardHandledOnRef$,
  settleForYouCardOnRef$,
} from "../../signals/okou-page/for-you.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  AgentSuggestionCard,
  SuggestionSaveErrors,
  SuggestionSentNotice,
} from "./agent-suggestions.tsx";
import { SuggestionsComplete } from "./suggestions-complete.tsx";
import { PlatformFeedEvent } from "./platform-feed-event.tsx";
import {
  forYouCover$,
  forYouPaintedCover$,
  markForYouCoverPainted$,
  selectForYouCover$,
} from "../../signals/okou-page/for-you-artwork.ts";
import {
  DEFAULT_FOR_YOU_COVER_ID,
  forYouCovers,
} from "../../lib/for-you-artwork.ts";

const STACK_LAYERS = [
  "z-3 translate-y-2 scale-x-[0.98] shadow-[0_1px_2px_rgb(37_33_33/0.05),0_4px_8px_rgb(37_33_33/0.035)]",
  "z-2 translate-y-4 scale-x-[0.96] shadow-[0_1px_2px_rgb(37_33_33/0.05),0_4px_8px_rgb(37_33_33/0.035)]",
] as const;

const STACK_CARD =
  "@container/suggestion col-start-1 row-start-1 flex origin-[50%_85%] flex-col p-7 shadow-[0_1px_2px_rgb(37_33_33/0.05),0_10px_26px_rgb(37_33_33/0.06)]";

// An empty grid item reserves the same minimum height for loading and short
// cards. Taller cards expand downward from that height and scroll with the
// page rather than inside the card.
const STACK_FRAME =
  "pointer-events-none relative isolate mx-auto -mt-20 mb-12 grid w-full max-w-176 shrink-0 before:col-start-1 before:row-start-1 before:h-124 sm:-mt-23 @min-[32rem]/for-you:before:h-144";

// Cards size from the deck's own width rather than the viewport: an open
// chat list can leave a wide window with a narrow deck. They use the For you
// redesign's 20px corners.
const STACK_CARD_FRAME = "rounded-surface @min-[32rem]/for-you:p-10";

function SuggestionSendStatus({
  entry,
  threadId,
}: {
  readonly entry: AgentSuggestionEntry;
  readonly threadId: string | null;
}) {
  const sending = useLoadable(entry.sending$);
  return threadId === null || sending.state === "hasError" ? (
    <SuggestionSentNotice entry={entry} threadId={threadId} />
  ) : null;
}

function isCreditReminder(
  card: ForYouDeck["cards"][number] | ForYouDeck["settled"][number] | undefined,
) {
  return (
    card?.kind === "event" &&
    card.entry.item.content.eventType === "purchased-credit-expiry"
  );
}

function ForYouStack({ deck }: { readonly deck: ForYouDeck }) {
  const settleCard = useSet(settleForYouCardOnRef$);
  const markHandled = useSet(markForYouCardHandledOnRef$);
  const { cards, settled } = deck;
  const count = deck.remainingIds?.length;
  const complete = count === 0 && cards.length === 0;
  const foreground = cards[0];
  // Keep the last reminder content-sized through its exit animation.
  const compact = isCreditReminder(foreground ?? settled.at(-1));
  const displayed = [...(foreground ? [foreground] : []), ...settled];
  return (
    <div className={cn(STACK_FRAME, compact && "before:hidden")}>
      {STACK_LAYERS.slice(0, Math.max(0, (count ?? 0) - 1)).map((layer) => {
        return (
          <Card
            key={layer}
            data-slot="suggestion-stack-layer"
            aria-hidden
            inert
            className={cn(STACK_CARD, STACK_CARD_FRAME, "relative", layer)}
          />
        );
      })}
      {displayed.map((card) => {
        const { entry, outcome } = card;
        const active = card === foreground;
        return (
          <Card
            key={entry.item.id}
            data-item-id={entry.item.id}
            data-slot="suggestion-stack-card"
            ref={active ? settleCard : outcome ? markHandled : undefined}
            inert={!active}
            aria-hidden={!active || undefined}
            className={cn(
              STACK_CARD,
              STACK_CARD_FRAME,
              outcome
                ? cn(
                    "pointer-events-none inset-0 z-5 motion-safe:animate-card-fly-out motion-reduce:invisible",
                    isCreditReminder(card) && "bottom-auto",
                    // The last card keeps its layout footprint while it
                    // flies away, so completion does not move its origin.
                    complete && entry === settled.at(-1)?.entry
                      ? "relative"
                      : "absolute",
                  )
                : "pointer-events-auto relative z-4 motion-safe:data-[for-you-settle=rise]:animate-card-rise motion-safe:data-[for-you-settle=return]:animate-card-return",
            )}
          >
            <ForYouCardContents entry={entry} active={active}>
              {card.kind === "event" ? (
                <PlatformFeedEvent entry={card.entry} active={active} />
              ) : (
                <AgentSuggestionCard active={active} entry={card.entry} />
              )}
            </ForYouCardContents>
          </Card>
        );
      })}
    </div>
  );
}

function ForYouCardContents({
  entry,
  active,
  children,
}: {
  readonly entry: Pick<AgentSuggestionEntry, "readOnRef$">;
  readonly active: boolean;
  readonly children: ReactNode;
}) {
  const read = useSet(entry.readOnRef$);
  return (
    <div ref={active ? read : undefined} className="flex flex-1 flex-col">
      {children}
    </div>
  );
}

function ForYouCover() {
  const { t } = useTranslation();
  const cover = useLastResolved(forYouCover$);
  const [saving, select] = useLoadableSet(selectForYouCover$);
  const signal = useGet(pageSignal$);
  const markPainted = useSet(markForYouCoverPainted$);
  if (!cover) {
    return (
      <Skeleton className="-mx-4 h-58 shrink-0 rounded-none sm:-mx-8 sm:h-56" />
    );
  }
  return (
    <div className="group/cover relative -mx-4 h-58 shrink-0 sm:-mx-8 sm:h-56">
      <img
        data-slot="for-you-cover"
        src={cover.src}
        alt=""
        draggable={false}
        onLoad={(event) => {
          event.currentTarget.dataset.loaded = "";
          markPainted(cover.id);
        }}
        className="pointer-events-none size-full select-none object-cover object-[50%_65%] opacity-0 duration-300 ease-out data-loaded:opacity-100 motion-safe:transition-opacity"
      />
      {/* The artwork settles into the page instead of ending on a hard edge. */}
      <div
        aria-hidden
        className="pointer-events-none absolute inset-x-0 bottom-0 h-16 bg-linear-to-b from-transparent to-workspace-canvas-recessed"
      />
      <Popover>
        {/* The control sits in the banner's lower corner only when the page is
            wide enough for it to clear the card; otherwise it moves to the top. */}
        <PopoverTrigger
          render={
            <Button
              variant="neutral"
              size="sm"
              className="absolute top-24 right-4 gap-1.5 bg-card/85 opacity-0 shadow-surface backdrop-blur-md transition-opacity group-hover/cover:opacity-100 focus-visible:opacity-100 data-popup-open:opacity-100 sm:top-17 sm:right-6 @min-[64rem]/for-you:top-auto @min-[64rem]/for-you:bottom-14"
            />
          }
        >
          {saving.state === "loading" ? (
            <Loader2 aria-hidden className="animate-spin" />
          ) : (
            <ImageIcon aria-hidden />
          )}
          {t(($) => {
            return $.chat.agentSuggestions.forYou.cover.change;
          })}
        </PopoverTrigger>
        <PopoverContent
          align="end"
          aria-label={t(($) => {
            return $.chat.agentSuggestions.forYou.cover.change;
          })}
          className="w-[28rem] max-w-[calc(100vw-32px)] p-3"
        >
          <p className="px-1.5 pb-2 text-sm font-medium text-foreground">
            {t(($) => {
              return $.chat.agentSuggestions.forYou.cover.gallery;
            })}
          </p>
          <div className="max-h-80 overflow-y-auto">
            <RadioGroup
              value={cover.id}
              disabled={saving.state === "loading"}
              onValueChange={(value) => {
                detach(select(String(value), signal), Reason.DomCallback);
              }}
              aria-label={t(($) => {
                return $.chat.agentSuggestions.forYou.cover.gallery;
              })}
              className="grid grid-cols-3 gap-2 p-1.5"
            >
              {forYouCovers.map((option, index) => {
                return (
                  <label
                    key={option.id}
                    className={cn(
                      "relative aspect-[5/2] cursor-default overflow-hidden rounded-lg outline-2 outline-offset-2 outline-transparent transition-[outline-color] has-focus-visible:outline-ring",
                      option.id === cover.id && "outline-primary",
                    )}
                  >
                    <img
                      src={option.thumbnail}
                      alt=""
                      draggable={false}
                      loading="lazy"
                      className="size-full object-cover"
                    />
                    {option.id === DEFAULT_FOR_YOU_COVER_ID && (
                      <span className="absolute top-1.5 left-1.5 rounded-md bg-card/90 px-1.5 py-0.5 text-[10px] font-medium text-foreground">
                        {t(($) => {
                          return $.chat.agentSuggestions.forYou.cover.default;
                        })}
                      </span>
                    )}
                    <span className="sr-only">
                      {t(
                        ($) => {
                          return $.chat.agentSuggestions.forYou.cover.option;
                        },
                        { index: index + 1 },
                      )}
                    </span>
                    <Radio
                      value={option.id}
                      className="absolute top-1.5 right-1.5 focus-visible:ring-0"
                    />
                  </label>
                );
              })}
            </RadioGroup>
          </div>
        </PopoverContent>
      </Popover>
    </div>
  );
}

function headerProgressVars(
  cover: (typeof forYouCovers)[number],
): CSSProperties {
  return {
    "--for-you-bar-wide": cover.header.wide.bar[0],
    "--for-you-bar-compact": cover.header.compact.bar[0],
    "--for-you-track-wide": cover.header.wide.bar[1],
    "--for-you-track-compact": cover.header.compact.bar[1],
  } as CSSProperties;
}

function ForYouProgress({
  firstStep,
  steps,
  position,
  total,
}: {
  readonly firstStep: number;
  readonly steps: number;
  readonly position: number;
  readonly total: number;
}) {
  const { t } = useTranslation();
  return (
    <div
      role="progressbar"
      aria-label={t(($) => {
        return $.chat.agentSuggestions.forYou.title;
      })}
      aria-valuemin={1}
      aria-valuemax={total}
      aria-valuenow={position + 1}
      className="flex min-w-0 flex-1 items-center"
    >
      {Array.from({ length: steps }, (_, offset) => {
        const index = firstStep + offset;
        return (
          <span
            key={index}
            aria-hidden
            className="flex h-11 min-w-0 flex-1 items-center px-1.5 sm:px-2"
          >
            <span
              className={cn(
                "h-1 w-full rounded-full transition-colors duration-300",
                index <= position
                  ? "bg-[rgb(var(--for-you-bar))]"
                  : "bg-[rgb(var(--for-you-track))]",
              )}
            />
          </span>
        );
      })}
    </div>
  );
}

/**
 * The header counts this visit's cards: those already handled, the one in
 * hand, and those still waiting behind it.
 */
function ForYouHeader({
  remaining,
  position,
  total,
}: {
  readonly remaining: number | undefined;
  readonly position: number;
  readonly total: number | undefined;
}) {
  const { t } = useTranslation();
  // Keep a seven-step window around the current card, even for a large feed.
  const firstStep = Math.max(0, Math.min(position - 3, (total ?? 0) - 7));
  const steps = Math.min(7, (total ?? 0) - firstStep);
  const cover = useLastResolved(forYouPaintedCover$);
  if (!cover) {
    return null;
  }
  return (
    <header
      style={headerProgressVars(cover)}
      className={cn(
        cover.header.inkClassName,
        "absolute inset-x-0 top-0 z-10 grid h-14 grid-flow-col grid-cols-[6.5rem_minmax(0,1fr)] items-center gap-3 px-4 sm:h-15 sm:grid-cols-[10rem_minmax(0,1fr)] sm:gap-8 sm:px-8 sm:pr-[max(2rem,calc((100%-44rem)/2))] [--for-you-bar:var(--for-you-bar-compact)] [--for-you-track:var(--for-you-track-compact)] @min-[56rem]/for-you:[--for-you-bar:var(--for-you-bar-wide)] @min-[56rem]/for-you:[--for-you-track:var(--for-you-track-wide)]",
      )}
    >
      <div className="min-w-0">
        <h1 className="text-base font-semibold text-[rgb(var(--for-you-ink))] sm:text-lg">
          {t(($) => {
            return $.chat.agentSuggestions.forYou.title;
          })}
        </h1>
        <p className="mt-0.5 truncate text-xs text-[rgb(var(--for-you-ink))]">
          {t(($) => {
            return $.chat.agentSuggestions.forYou.subtitle;
          })}
        </p>
      </div>
      {/* The header's right padding ends this column on the card's right edge.
          Capping it at the card width (44rem, plus the first step's 0.5rem
          inset) lands its start on the card's left edge too, so a wide page
          does not stretch the bar from the title to the middle of the cover. */}
      <div className="flex w-full min-w-0 max-w-[44.5rem] items-center gap-2 justify-self-end sm:gap-5">
        {total !== undefined && steps > 0 && position >= 0 && (
          <ForYouProgress
            firstStep={firstStep}
            steps={steps}
            position={position}
            total={total}
          />
        )}
        {total !== undefined && position >= 0 && (
          <span className="shrink-0 whitespace-nowrap text-xs tabular-nums text-[rgb(var(--for-you-ink))]">
            <span>{position + 1}</span>
            <span
              aria-hidden
              className="mx-1 text-[rgb(var(--for-you-ink)/0.35)]"
            >
              /
            </span>
            {total}
          </span>
        )}
        <span role="status" className="sr-only">
          {remaining !== undefined
            ? t(
                ($) => {
                  return $.chat.agentSuggestions.forYou.remaining;
                },
                {
                  total: remaining,
                },
              )
            : null}
        </span>
      </div>
    </header>
  );
}

type SuggestionSession = NonNullable<
  ReturnType<typeof suggestionSession$.read>
>;

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.deck.suggestions[].unavailable$
function useForYouDeck(session: SuggestionSession) {
  const page = useGet(session.page$);
  const preview = useLastResolved(forYouPreview$);
  const list = useLastLoadable(forYouList$);
  // A complete list owns the deck until its replacement resolves. A
  // delivery can still preview the first card when starting from empty.
  const initial = useGet(initialForYouDeck$);
  const complete =
    list.state === "hasData" && list.data.session === session
      ? list.data.deck$
      : undefined;
  const first = preview?.session === session ? preview.deck$ : initial;
  const deck = useGet(complete ?? first);
  const retry = useLoadable(page.request$);
  const refreshed = useGet(page.refreshed$);
  const failed =
    retry.state === "hasError" ||
    (retry.state === "hasData" && list.state === "hasError" && !refreshed);
  return { deck, failed };
}

export function ForYouPage() {
  const session = useGet(suggestionSession$);
  return session ? <ForYouContent session={session} /> : null;
}

function ForYouContent({ session }: { readonly session: SuggestionSession }) {
  const { t } = useTranslation();
  const { deck, failed } = useForYouDeck(session);
  const remaining = deck.remainingIds;
  const handled = deck.settled.length;
  const total =
    remaining === undefined ? undefined : handled + remaining.length;
  const position = deck.cards.length > 0 ? handled : -1;
  const reload = useSet(reloadSuggestionSession$);
  const signal = useGet(pageSignal$);
  const hasStack =
    deck.cards.length > 0 || deck.settled.length > 0 || remaining !== undefined;
  return (
    <div className="relative flex min-h-0 flex-1 flex-col overflow-hidden bg-workspace-canvas-recessed">
      <main className="@container/for-you relative flex min-h-0 flex-1 flex-col overflow-y-auto overflow-x-hidden px-4 pb-safe-offset-8 sm:px-8">
        {/* The header sits on the banner and scrolls away with it. */}
        <ForYouHeader
          remaining={remaining?.length}
          position={position}
          total={total}
        />
        <ForYouCover />
        {hasStack ? (
          <>
            {remaining?.length === 0 && deck.cards.length === 0 && (
              <SuggestionsComplete celebrate={deck.settled.length > 0} />
            )}
            <ForYouStack deck={deck} />
          </>
        ) : !failed ? (
          <div
            role="status"
            aria-label={t(($) => {
              return $.chat.agentSuggestions.forYou.loading;
            })}
            className={STACK_FRAME}
          >
            <Skeleton className="col-start-1 row-start-1 size-full rounded-surface" />
          </div>
        ) : null}
        {failed && (
          <div
            role="alert"
            className="m-auto flex flex-col items-center gap-4 rounded-surface bg-card p-6"
          >
            <p className="text-sm text-muted-foreground">
              {t(($) => {
                return $.global.errors.requestFailed;
              })}
            </p>
            <Button
              variant="neutral"
              onClick={() => {
                detach(reload(signal), Reason.DomCallback);
              }}
            >
              {t(($) => {
                return $.chat.errors.recovery.tryAgain;
              })}
            </Button>
          </div>
        )}
        <div className="relative mx-auto w-full max-w-160 shrink-0 space-y-3">
          <SuggestionSaveErrors entries={deck.suggestions} />
          {deck.settled.map((card) => {
            return card.kind === "suggestion" &&
              card.outcome?.type === "sent" ? (
              <SuggestionSendStatus
                key={card.entry.item.id}
                entry={card.entry}
                threadId={card.outcome.threadId}
              />
            ) : null;
          })}
        </div>
      </main>
    </div>
  );
}
