import { SidebarReveal } from "./sidebar.tsx";
import { HomeAgentSessions } from "./home-agent-sessions.tsx";
import type { ReactNode } from "react";
import {
  ChatComposerFooter,
  ChatPageActions,
  ChatPageLayout,
} from "./chat-page-layout.tsx";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { TreePine } from "lucide-react";
import {
  Button,
  cn,
  Tooltip,
  TooltipContent,
  TooltipTrigger,
} from "@okouai/ui";
import {
  forkLandingReady$,
  markForkLanding$,
} from "../../signals/okou-page/workspace-composer-signals.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type {
  HomeExploreCard,
  HomeSwap,
} from "../../signals/okou-page/composer-home.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ChatComposer } from "./composer.tsx";
import { BuildActions } from "./build-actions.tsx";
import { CapabilityHomeCompliance } from "./chat-home-compliance.tsx";
import { GetStartedEntry } from "./get-started-entry.tsx";
import { CapabilityArt } from "./capability-illustrations.tsx";
import {
  CREATE_TASKS,
  useBuilderHome,
  WORKFLOW_KINDS,
} from "./composer-capabilities.ts";
import {
  CapabilityTray,
  CapabilityCloseButton,
} from "./composer-capability-tray.tsx";
import {
  CreateTemplatePage,
  isCreateTask,
  useTemplatePages,
} from "./create-template-page.tsx";
import {
  HolidayTemplatePage,
  HolidayTemplateEntry,
  useHolidayTemplates,
} from "./holiday-template-page.tsx";
import { ChallengeTemplateEntry } from "./challenge-template-entry.tsx";
import { isChristmasOfferActive } from "./christmas-offer.ts";
import { ChristmasOfferDialog } from "./christmas-offer-dialog.tsx";

/**
 * Every capability card shares one anatomy: copy at the top left, its drawing
 * in the card's one hue at the right, and its actions along the bottom. The
 * cards are flat tone with no stroke or shadow; the composer stays the one
 * outlined surface on the page.
 */
const CAPABILITY_CARD =
  "group/card relative isolate flex min-w-0 flex-col items-start overflow-hidden rounded-surface bg-muted px-6 py-5 text-left";

function CapabilityCopy({
  title,
  description,
  className,
  titleClassName,
}: {
  readonly title: string;
  readonly description: string;
  /** The copy column's width, which stops short of the card's drawing. */
  readonly className: string;
  readonly titleClassName?: string;
}) {
  return (
    <div className={cn("relative z-[2] flex flex-col items-start", className)}>
      <h2
        className={cn(
          "text-lg font-medium leading-7 tracking-tight whitespace-nowrap text-foreground",
          titleClassName,
        )}
      >
        {title}
      </h2>
      {/* Balanced, so a description that wraps never leaves one word alone
          on its last line ("share.", "topics"). */}
      <span className="mt-0.5 text-sm leading-5 text-balance text-muted-foreground">
        {description}
      </span>
    </div>
  );
}

/**
 * Every card opens from anywhere on it, not only from its buttons: this
 * button covers the whole card, below its choices and any title action.
 * The copy lets pointer events through. A click elsewhere on the card
 * does what the card's first choice does. Those choices stay the card's
 * keyboard and assistive-technology controls, so the cover repeats one of
 * them for the pointer only and stays out of the tab order and the
 * accessibility tree.
 */
function CapabilityCardCover({ onClick }: { readonly onClick: () => void }) {
  return (
    <button
      type="button"
      tabIndex={-1}
      aria-hidden
      data-testid="capability-card-cover"
      className="absolute inset-0 z-[3] rounded-[inherit] outline-none"
      onClick={onClick}
    />
  );
}

/**
 * A card's row of choices, above its cover. The row lets the pointer through
 * everywhere but on the choices themselves, so the gaps between and above
 * them open the card too.
 */
const CHOICE_ROW =
  "pointer-events-none relative z-[4] mt-auto flex pt-4 *:pointer-events-auto";

/**
 * The home's cards and its tray replace each other through one swap, so the
 * change animates as a whole: see `swap$`.
 */
function useHomeSwap(signals: ComposerSignals): (change: HomeSwap) => void {
  const swap = useSet(signals.taskChips.home.swap$);
  const pageSignal = useGet(pageSignal$);
  return (change) => {
    detach(swap(change, pageSignal), Reason.DomCallback);
  };
}

/**
 * The greeting is the one thing on both sides of the swap, so it carries a
 * view transition name: the browser glides it between its row above the cards
 * and its row above the tray instead of cutting from one to the other.
 */
const GREETING_ROW = "flex min-h-14 [view-transition-name:capability-greeting]";

/**
 * Each card opens its suggestions from anywhere on its surface. On Home,
 * Research also hosts Find customers, so both actions have explicit labels.
 */
function ExploreCapabilityCard({
  signals,
  kind,
  showPeople = false,
}: {
  readonly signals: ComposerSignals;
  readonly kind: HomeExploreCard;
  readonly showPeople?: boolean;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.chat.capabilityHome[kind].title;
  });
  const description = t(($) => {
    return showPeople
      ? $.chat.capabilityHome.research.builder.description
      : $.chat.capabilityHome[kind].description;
  });
  const swap = useHomeSwap(signals);
  const art = kind === "search" ? "people" : "research";
  const setCard = useSet(signals.taskChips.home.cards[kind].ref$);
  return (
    <section
      ref={setCard}
      className={cn(CAPABILITY_CARD, "min-h-42 @2xl:col-span-9")}
      aria-label={title}
    >
      <CapabilityCardCover
        onClick={() => {
          swap({ kind: "explore", explore: kind, cover: true });
        }}
      />
      <CapabilityArt card={art} />
      <CapabilityCopy
        title={title}
        description={description}
        className={showPeople ? "max-w-52" : "max-w-36"}
      />
      <div className={cn(CHOICE_ROW, "flex-wrap gap-1.5")}>
        <Button
          variant="neutral"
          size="sm"
          onClick={() => {
            swap({ kind: "explore", explore: kind });
          }}
        >
          {t(($) => {
            return showPeople
              ? $.chat.capabilityHome.research.start
              : $.chat.capabilityHome.explore;
          })}
        </Button>
        {showPeople && (
          <Button
            variant="neutral"
            size="sm"
            onClick={() => {
              swap({ kind: "find-people" });
            }}
          >
            {t(($) => {
              return $.chat.capabilityHome.audience.title;
            })}
          </Button>
        )}
      </div>
    </section>
  );
}

/**
 * Holiday 20% off pill in the home header, in icy sky blue and deep pine;
 * clicking opens the CHRISTMAS20 dialog.
 */
function ChristmasOfferEntry() {
  const { t } = useTranslation();
  if (!isChristmasOfferActive()) {
    return null;
  }
  return (
    <ChristmasOfferDialog
      trigger={
        <button
          type="button"
          className="inline-flex h-8 shrink-0 items-center gap-1.5 rounded-full border border-emerald-950/12 bg-sky-50 px-3 text-[13px] font-medium tabular-nums text-emerald-950 transition-colors hover:border-emerald-950/25 hover:bg-sky-100 dark:border-sky-200/25 dark:bg-sky-950/60 dark:text-sky-100 dark:hover:border-sky-200/40 dark:hover:bg-sky-950"
        >
          <TreePine
            aria-hidden="true"
            className="size-4 shrink-0 text-emerald-800 dark:text-sky-200"
          />
          <span className="font-semibold">
            {t(($) => {
              return $.billing.christmasOffer.badge;
            })}
          </span>
          <span
            aria-hidden="true"
            className="text-emerald-900/40 dark:text-sky-200/40 @max-[28rem]/chat-header:hidden"
          >
            &middot;
          </span>
          <span className="font-normal text-emerald-950/75 dark:text-sky-100/75 @max-[28rem]/chat-header:sr-only">
            {t(($) => {
              return $.billing.christmasOffer.holiday;
            })}
          </span>
        </button>
      }
    />
  );
}

/**
 * Workflow offers its three kinds; a click elsewhere on the card opens the
 * first, Scheduled, with the kinds as the tray's tabs.
 */
function WorkflowCapabilityCard({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.chat.taskChips.tasks.workflow;
  });
  const swap = useHomeSwap(signals);
  const setCard = useSet(signals.taskChips.home.cards.workflow.ref$);
  return (
    <section
      ref={setCard}
      className={cn(CAPABILITY_CARD, "min-h-48 @2xl:col-span-8")}
      aria-label={title}
    >
      <CapabilityCardCover
        onClick={() => {
          swap({
            kind: "workflow",
            workflow: WORKFLOW_KINDS[0].kind,
            cover: true,
          });
        }}
      />
      <CapabilityArt card="workflow" />
      <CapabilityCopy
        title={title}
        description={t(($) => {
          return $.chat.capabilityHome.workflow.summary;
        })}
        className="max-w-33"
      />
      <div className={cn(CHOICE_ROW, "flex-wrap gap-1.5")}>
        {WORKFLOW_KINDS.map(({ kind }) => {
          return (
            <Button
              key={kind}
              variant="neutral"
              size="sm"
              aria-label={t(($) => {
                return $.chat.capabilityHome.workflow[kind].title;
              })}
              onClick={() => {
                swap({ kind: "workflow", workflow: kind });
              }}
            >
              {t(($) => {
                return $.chat.capabilityHome.workflow[kind].shortTitle;
              })}
            </Button>
          );
        })}
      </div>
    </section>
  );
}

function BuildCapabilityCard({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.chat.capabilityHome.build.title;
  });
  const setCard = useSet(signals.taskChips.home.cards.build.ref$);
  return (
    <section
      ref={setCard}
      className={cn(CAPABILITY_CARD, "min-h-48 @2xl:col-span-full @2xl:py-5.5")}
      aria-label={title}
    >
      <CapabilityArt card="build" />
      <CapabilityCopy
        title={title}
        titleClassName="text-xl font-semibold"
        description={t(($) => {
          return $.chat.capabilityHome.build.description;
        })}
        className="max-w-md @max-[580px]:max-w-52"
      />
      <BuildActions signals={signals} />
    </section>
  );
}

function CapabilityCards({
  signals,
  templatePages,
}: {
  readonly signals: ComposerSignals;
  readonly templatePages: boolean;
}) {
  const { t } = useTranslation();
  const createTitle = t(($) => {
    return $.chat.capabilityHome.create.title;
  });
  const tasks = t(
    ($) => {
      return $.chat.taskChips.tasks;
    },
    { returnObjects: true },
  );
  const swap = useHomeSwap(signals);
  const setCreateCard = useSet(signals.taskChips.home.cards.create.ref$);
  const showBuild = useBuilderHome(signals);
  return (
    <div
      className="@container/cards grid min-w-0 gap-3 @2xl:grid-cols-18"
      role="group"
      aria-label={t(($) => {
        return $.chat.capabilityHome.capabilities;
      })}
    >
      {!showBuild && <ExploreCapabilityCard signals={signals} kind="search" />}
      <ExploreCapabilityCard
        signals={signals}
        kind="research"
        showPeople={showBuild}
      />
      <section
        ref={setCreateCard}
        className={cn(
          CAPABILITY_CARD,
          "min-h-48",
          showBuild ? "@2xl:col-span-9" : "@2xl:col-span-10",
        )}
        aria-label={createTitle}
      >
        <CapabilityCardCover
          onClick={() => {
            swap({
              kind: "task",
              task: CREATE_TASKS[0].task,
              cover: true,
              transition: !templatePages,
            });
          }}
        />
        <CapabilityArt card="create" />
        <CapabilityCopy
          title={createTitle}
          description={t(($) => {
            return $.chat.capabilityHome.create.description;
          })}
          className="max-w-70"
        />
        <div className={cn(CHOICE_ROW, "flex-wrap gap-1.5")}>
          {CREATE_TASKS.map(({ task }) => {
            const button = (
              <Button
                key={task}
                className={showBuild ? "@2xl:px-2" : undefined}
                variant="neutral"
                size="sm"
                onClick={() => {
                  swap({
                    kind: "task",
                    task,
                    transition: !templatePages,
                  });
                }}
              >
                {tasks[task]}
              </Button>
            );
            return task === "document" ? (
              <Tooltip key={task}>
                <TooltipTrigger render={button} />
                <TooltipContent>
                  {t(($) => {
                    return $.chat.capabilityHome.create.documentFormats;
                  })}
                </TooltipContent>
              </Tooltip>
            ) : (
              button
            );
          })}
          <ChallengeTemplateEntry />
        </div>
      </section>
      {showBuild ? (
        <BuildCapabilityCard signals={signals} />
      ) : (
        <WorkflowCapabilityCard signals={signals} />
      )}
    </div>
  );
}

/**
 * A template page keeps its lines in place and scrolls its catalog itself,
 * across the whole pane, so the page is not a scroller; the gutter insets the
 * lines and the catalog to the home's column. It runs under the composer by the
 * same 36px as the home's own scroller below, and reserves the scrollbar gutter
 * the composer's footer does, so the two columns share their edges.
 */
const TEMPLATE_PAGE_MAIN = cn(
  "isolate -mb-9 flex min-h-0 flex-1 flex-col overflow-hidden [scrollbar-gutter:stable]",
  "[--template-page-gutter:max(1rem,calc((100%_-_900px)_/_2))]",
  "sm:[--template-page-gutter:max(1.5rem,calc((100%_-_900px)_/_2))]",
);

function homeContainerClassName({
  hasHeading,
  holidayPage,
  open,
}: {
  readonly hasHeading: boolean;
  readonly holidayPage: boolean;
  readonly open: boolean;
}): string {
  if (!hasHeading || holidayPage) {
    return "flex flex-col";
  }
  if (open) {
    return "grid grid-rows-[minmax(0,2fr)_auto_minmax(0,3fr)_auto]";
  }
  return "grid grid-rows-[minmax(0,2fr)_auto_minmax(0,3fr)]";
}

function CapabilityHomeOverview({
  signals,
  heading,
  templatePages,
  holidayTemplates,
}: {
  readonly signals: ComposerSignals;
  readonly heading?: ReactNode;
  readonly templatePages: boolean;
  readonly holidayTemplates: ReturnType<typeof useHolidayTemplates>;
}) {
  const holidayEntry = holidayTemplates && (
    <HolidayTemplateEntry signals={signals} mode={holidayTemplates} />
  );
  return (
    <div
      className={cn(
        "flex min-w-0 shrink-0 flex-col gap-5",
        heading === undefined ? "mt-auto mb-1" : "row-start-2",
      )}
    >
      {heading === undefined ? (
        // The entry grows to the left, so it needs the row's right end here too.
        holidayEntry && <div className="flex justify-end">{holidayEntry}</div>
      ) : (
        // The holiday entry shares the greeting's line, so it takes no height
        // of its own.
        <div className="flex min-w-0 items-center gap-4">
          {/* A waiting suggestion speaks in the greeting's own line, so
              showing it never pushes the cards or the composer down. */}
          <div className={cn(GREETING_ROW, "min-w-0 flex-1 items-center")}>
            {heading}
          </div>
          {holidayEntry}
        </div>
      )}
      <HomeAgentSessions>
        <CapabilityCards signals={signals} templatePages={templatePages} />
      </HomeAgentSessions>
      <CapabilityHomeCompliance />
    </div>
  );
}

/**
 * Shared discovery and template surface; the host owns its composer, header
 * and greeting.
 */
export function CapabilityHomeContent({
  signals,
  heading,
}: {
  readonly signals: ComposerSignals;
  readonly heading?: ReactNode;
}) {
  const selected = useGet(signals.taskChips.home.task$);
  const swap = useHomeSwap(signals);
  const open = selected !== null;
  const templatePages = useTemplatePages();
  const holidayTemplates = useHolidayTemplates();
  const holidayOpen = useGet(signals.taskChips.home.holidayTemplates$);
  const holidayPage =
    holidayTemplates !== undefined && holidayOpen && selected === "website";
  const createPage = templatePages && isCreateTask(selected);
  const closeButton = (
    <CapabilityCloseButton
      signals={signals}
      onClose={() => {
        swap({ kind: "close", transition: !(holidayPage || createPage) });
      }}
    />
  );
  if (createPage && !holidayPage) {
    return (
      <main key="templates" className={TEMPLATE_PAGE_MAIN}>
        <CreateTemplatePage
          selected={selected}
          signals={signals}
          closeButton={closeButton}
        />
      </main>
    );
  }
  return (
    <main
      key={holidayPage ? "holiday" : "home"}
      data-template-scroller={holidayPage ? "" : undefined}
      className={cn(
        "isolate flex min-h-0 flex-1 flex-col overflow-y-auto [scrollbar-gutter:stable] px-4 sm:px-6",
        // Reserve greeting space in empty chats, whose desktop thread header
        // already occupies 56px.
        holidayPage
          ? "pt-0"
          : heading === undefined
            ? "pt-24 md:pt-14"
            : "pt-6",
        // The scroller runs 36px under the composer's footer, which paints
        // above it: through the footer's transparent 12px top padding and
        // past the composer's 24px corner radius. Content that overflows
        // therefore slides under the composer instead of being sliced flat
        // 12px above it with a white band between. The resting distance is
        // padding inside the scroller, so at rest the cards still end 12px
        // above the composer, and an open tray still tucks 12px under its
        // top edge.
        "-mb-9",
        open ? "pb-3" : "pb-9",
      )}
    >
      <div
        className={cn(
          "@container mx-auto w-full max-w-[900px] flex-1",
          homeContainerClassName({
            hasHeading: heading !== undefined,
            holidayPage,
            open,
          }),
        )}
      >
        {holidayPage ? (
          <HolidayTemplatePage
            signals={signals}
            mode={holidayTemplates}
            closeButton={closeButton}
          />
        ) : selected === null ? (
          <CapabilityHomeOverview
            signals={signals}
            heading={heading}
            templatePages={templatePages}
            holidayTemplates={holidayTemplates}
          />
        ) : (
          <>
            {heading !== undefined && (
              <div
                className={cn(
                  GREETING_ROW,
                  "row-start-2 min-w-0 shrink-0 items-center",
                )}
              >
                {heading}
              </div>
            )}
            <CapabilityTray
              signals={signals}
              selected={selected}
              closeButton={closeButton}
              // Without a greeting the tray alone stands on the composer.
              className={heading === undefined ? "mt-auto" : "row-start-4 mt-6"}
            />
          </>
        )}
      </div>
    </main>
  );
}

export function CapabilityHomePage({
  signals,
  heading,
}: {
  readonly signals: ComposerSignals;
  readonly heading: ReactNode;
}) {
  const openCapability = useSet(signals.taskChips.home.openCapability$);
  const pageSignal = useGet(pageSignal$);
  const landingReady = useGet(forkLandingReady$);
  const markLanding = useSet(markForkLanding$);
  return (
    <ChatPageLayout
      header={
        <>
          <SidebarReveal />
          <ChatPageActions>
            <div className="flex min-w-0 items-center gap-2">
              <ChristmasOfferEntry />
              <GetStartedEntry
                onCreate={(kind) => {
                  detach(openCapability(kind, pageSignal), Reason.DomCallback);
                }}
              />
            </div>
          </ChatPageActions>
        </>
      }
      footer={
        <ChatComposerFooter ref={landingReady ? markLanding : undefined}>
          <ChatComposer signals={signals} layout="home" />
        </ChatComposerFooter>
      }
    >
      <CapabilityHomeContent signals={signals} heading={heading} />
    </ChatPageLayout>
  );
}
