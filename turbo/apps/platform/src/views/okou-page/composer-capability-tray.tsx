import type { ReactNode } from "react";
import { Tabs as TabsPrimitive } from "@base-ui/react/tabs";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  BookOpenCheck,
  Building2,
  ChartNoAxesCombined,
  Clock,
  Handshake,
  Link2,
  Megaphone,
  MicVocal,
  Network,
  Package,
  Podcast,
  Search,
  SlidersHorizontal,
  Workflow,
  X,
  Zap,
  type LucideIcon,
} from "lucide-react";
import {
  Button,
  cn,
  SegmentControl,
  SegmentControlItem,
  surfaceVariants,
  Tabs,
  TabsContent,
} from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type {
  HomeCapability,
  HomeExploreKind,
  HomeWorkflowKind,
} from "../../signals/okou-page/composer-home.ts";
import type { ComposerTask } from "../../signals/okou-page/composer-task-chips.ts";
import {
  WORKFLOW_RECOMMENDATIONS,
  type WorkflowRecommendation,
  type WorkflowRecommendationDraft,
  type WorkflowShelfCover,
} from "../../signals/okou-page/composer-workflow-recommendations.ts";
import { TRIGGER_EXAMPLES } from "../../signals/okou-page/composer-trigger-examples.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ComposerDocumentTemplateCategories,
  ComposerImageTemplateCategories,
  ComposerTaskTemplates,
} from "./composer-task-chips.tsx";
import { ComposerPresentationRecommendations } from "./chat-composer.tsx";
import { CapabilityTrayBody } from "./capability-tray-body.tsx";
import { ComposerWebsiteExamples } from "./composer-website-examples.tsx";
import { WorkflowTile } from "./composer-workflow-recommendations.tsx";
import {
  ComposerRail,
  RAIL_ITEM_ENTER,
  railItemEnterDelay,
} from "./composer-rail.tsx";
import {
  CREATE_TASKS,
  WORKFLOW_KINDS,
  useComposerCapabilities,
} from "./composer-capabilities.ts";
import { COMPOSER_CREATE_ICONS } from "./slash-workflow.tsx";

const PEOPLE_SUGGESTIONS = [
  { id: "customers", Icon: Building2 },
  { id: "creators", Icon: Handshake },
  { id: "decisionMakers", Icon: Network },
  { id: "speakers", Icon: MicVocal },
  { id: "podcasts", Icon: Podcast },
  { id: "affiliates", Icon: Link2 },
] as const;

const RESEARCH_SUGGESTIONS = [
  { id: "traffic", Icon: ChartNoAxesCombined },
  { id: "searchOpportunities", Icon: Search },
  { id: "ads", Icon: Megaphone },
  { id: "products", Icon: Package },
  { id: "topic", Icon: BookOpenCheck },
  { id: "tools", Icon: SlidersHorizontal },
] as const;

/**
 * The two ways to start a scheduled task, drawn as the same shelf covers as
 * the workflows beside them: a clock glyph for the mark, since no connector
 * stands for a schedule.
 */
const SCHEDULE_SUGGESTIONS = [
  {
    id: "once",
    cover: {
      tone: "chart-orange",
      kind: "doc",
      sources: [{ glyph: "calendar-clock" }],
      destination: null,
    },
  },
  {
    id: "recurring",
    cover: {
      tone: "chart-green",
      kind: "check",
      sources: [{ glyph: "repeat" }],
      destination: null,
    },
  },
] as const satisfies readonly {
  readonly id: string;
  readonly cover: WorkflowShelfCover;
}[];

/**
 * The recommendations that run on a clock. Scheduled offers them after its
 * two starters; Advanced keeps them too, as the shelf of every workflow.
 */
const SCHEDULED_RECOMMENDATIONS = WORKFLOW_RECOMMENDATIONS.filter((item) => {
  return (
    item.id === "morning" ||
    item.id === "weekly" ||
    item.id === "competitors" ||
    item.id === "metrics"
  );
});

type HomeTask = ComposerTask | HomeExploreKind;
function capabilityGroup(task: HomeTask): HomeCapability {
  if (task === "search" || task === "research" || task === "workflow") {
    return task;
  }
  return "create";
}

/**
 * The open tab is the tray's tint with a 16px top radius, drawn once by the
 * list's indicator rather than by each tab, so switching capabilities slides
 * that one shape from the old tab to the new one instead of cutting between
 * two. Each concave corner is a 16px square of the tint with a quarter circle
 * cut out of it, set just outside the shape's foot. On the first tab the left
 * corner falls outside the list, which clips it, and the tray squares its own
 * corner instead. The left padding of the first tab lines its icon up with the
 * tray's content edge.
 */
const CAPABILITY_TAB = cn(
  "relative flex h-10 shrink-0 cursor-default items-center gap-2 rounded-t-2xl px-4 text-sm font-medium whitespace-nowrap text-muted-foreground outline-none transition-colors duration-300 ease-capability sm:first:pl-5",
  "hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring focus-visible:ring-inset",
  "data-active:text-foreground",
);
const CAPABILITY_TAB_INDICATOR = cn(
  "absolute top-(--active-tab-top) left-(--active-tab-left) h-(--active-tab-height) w-(--active-tab-width) rounded-t-2xl bg-(--capability-tray)",
  "before:absolute before:right-full before:bottom-0 before:size-4 before:bg-[radial-gradient(circle_at_0_0,transparent_15.5px,var(--capability-tray)_16px)]",
  "after:absolute after:bottom-0 after:left-full after:size-4 after:bg-[radial-gradient(circle_at_100%_0,transparent_15.5px,var(--capability-tray)_16px)]",
  "motion-safe:transition-[left,width] motion-safe:duration-300 motion-safe:ease-capability",
);

/** The tray slides up from behind the composer in its own tint. */
const CAPABILITY_TRAY = cn(
  "flex min-w-0 flex-col motion-safe:animate-capability-tray-in",
  "[--capability-tray:color-mix(in_oklab,var(--color-foreground)_3%,var(--color-card))]",
);
/** The tray's tinted surface, under its tabs or on its own. */
const CAPABILITY_TRAY_SURFACE =
  "relative flex min-w-0 flex-col gap-4 rounded-t-3xl bg-(--capability-tray) px-4 pt-4 pb-10 outline-none sm:px-5";
/**
 * The corner squares as the indicator arrives at the first tab and rounds
 * again as it leaves, on the indicator's own timing.
 */
const CAPABILITY_TRAY_CORNER =
  "motion-safe:transition-[border-top-left-radius] motion-safe:duration-300 motion-safe:ease-capability";

/**
 * The types are the shared segment control's trackless variant: the tray's
 * tint is ground enough, and the open type takes the shared selected layer.
 * The scroller keeps 4px above and below for a
 * segment's focus ring, taken back with a negative margin so the row keeps the
 * 32px of its neighbours.
 */
const CAPABILITY_TYPE_TABS = cn(
  "-my-1 h-10 min-w-0 overflow-x-auto py-1 [scrollbar-width:none]",
  RAIL_ITEM_ENTER,
);
/**
 * A type switch hands the selected layer from one type to the next: the old
 * one's fill fades out as the new one's fades in, on the same timing as the
 * choices that follow it.
 */
const CAPABILITY_TYPE_TAB =
  "motion-safe:transition-[color,background-color] motion-safe:duration-200 motion-safe:ease-capability";

/**
 * Create's types and Workflow's kinds switch in the tray's own header, so a
 * member compares them without going back to the cards.
 */
function CapabilityTabs({
  signals,
  selected,
}: {
  readonly signals: ComposerSignals;
  readonly selected: ComposerTask;
}) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.capabilityHome;
    },
    { returnObjects: true },
  );
  const tasks = t(
    ($) => {
      return $.chat.taskChips.tasks;
    },
    { returnObjects: true },
  );
  const openTask = useSet(signals.taskChips.home.openCreation$);
  const openWorkflow = useSet(signals.taskChips.home.selectWorkflowKind$);
  const pageSignal = useGet(pageSignal$);
  const workflowKind = useGet(signals.taskChips.home.workflowKind$);
  if (selected === "workflow") {
    return (
      <SegmentControl
        size="sm"
        variant="plain"
        className={CAPABILITY_TYPE_TABS}
        aria-label={tasks.workflow}
        value={workflowKind}
        onValueChange={(kind: HomeWorkflowKind) => {
          detach(openWorkflow(kind, pageSignal), Reason.DomCallback);
        }}
      >
        {WORKFLOW_KINDS.map(({ kind }) => {
          return (
            <SegmentControlItem
              key={kind}
              value={kind}
              className={CAPABILITY_TYPE_TAB}
            >
              {copy.workflow[kind].shortTitle}
            </SegmentControlItem>
          );
        })}
      </SegmentControl>
    );
  }
  return (
    <SegmentControl
      size="sm"
      variant="plain"
      className={CAPABILITY_TYPE_TABS}
      aria-label={copy.create.title}
      value={selected}
      onValueChange={(task: ComposerTask) => {
        detach(openTask(task, pageSignal), Reason.DomCallback);
      }}
    >
      {CREATE_TASKS.map(({ task }) => {
        return (
          <SegmentControlItem
            key={task}
            value={task}
            className={CAPABILITY_TYPE_TAB}
          >
            {tasks[task]}
          </SegmentControlItem>
        );
      })}
    </SegmentControl>
  );
}

/**
 * A capability's choices, in a tray that slides up from behind the composer
 * they feed. Its foot runs under the composer's top edge, so the two read as
 * one surface opening upward. The tray is a very light tint of the ink rather
 * than the composer's white, so it carries no border or shadow: the white
 * composer sits on it and the covers keep the picker's own hairline, so it
 * needs no line to separate it from the page. The tint is one mix, so it holds
 * in Dark, where the ink is light.
 */
export function CapabilityTray(props: CapabilityTrayProps) {
  const switches = useLastLoadable(featureSwitches$);
  // Mount one tray so the first interaction cannot target a discarded panel.
  if (switches.state === "loading") {
    return null;
  }
  return switches.state === "hasData" &&
    switches.data[FeatureSwitchKey.ComposerTrayCategories] ? (
    <KindTabsTray
      {...props}
      imageCategories={switches.data[FeatureSwitchKey.ComposerImageCategories]}
      websiteCategories={
        switches.data[FeatureSwitchKey.ComposerWebsiteCategories]
      }
    />
  ) : (
    <CapabilityTabsTray {...props} />
  );
}

interface CapabilityTrayProps {
  readonly signals: ComposerSignals;
  readonly selected: HomeTask;
  readonly closeButton: ReactNode;
  readonly className: string;
}

/**
 * The tray under its capability tabs, which sit on its top edge with the open
 * one in its tint; the tray is that tab's panel.
 */
function CapabilityTabsTray({
  signals,
  selected,
  closeButton,
  className,
}: CapabilityTrayProps) {
  const { t } = useTranslation();
  const tabs = useComposerCapabilities(signals);
  const open = useSet(signals.taskChips.home.openCapability$);
  const pageSignal = useGet(pageSignal$);
  const group = capabilityGroup(selected);
  // The shared root and panel carry Base UI's tab semantics and keyboard
  // model; the list and its tabs are drawn here because the shared
  // `TabsList`/`TabsTrigger` are the segment-track skin, and these tabs are
  // the tray's own top edge.
  return (
    <Tabs
      value={group}
      onValueChange={(value: HomeCapability) => {
        detach(open(value, pageSignal), Reason.DomCallback);
      }}
      className={cn(CAPABILITY_TRAY, className)}
    >
      <TabsPrimitive.List
        aria-label={t(($) => {
          return $.chat.capabilityHome.capabilities;
        })}
        // The last tab's concave corner hangs 16px past it; the end padding
        // keeps the scroller from clipping it.
        className="relative flex min-w-0 items-end overflow-x-auto pr-4 [scrollbar-width:none]"
      >
        <TabsPrimitive.Indicator className={CAPABILITY_TAB_INDICATOR} />
        {tabs.map(({ id, Icon, label }) => {
          return (
            <TabsPrimitive.Tab key={id} value={id} className={CAPABILITY_TAB}>
              <Icon className="size-4" aria-hidden />
              {label}
            </TabsPrimitive.Tab>
          );
        })}
      </TabsPrimitive.List>
      <TabsContent
        value={group}
        data-slot="capability-tray"
        className={cn(
          CAPABILITY_TRAY_SURFACE,
          CAPABILITY_TRAY_CORNER,
          group === "search" && "rounded-tl-none",
        )}
      >
        {selected !== "search" && selected !== "research" && (
          <div className="flex min-w-0 items-center justify-between gap-3">
            {/* Keyed by capability, so moving between Create and Workflow
                brings the other set of types in with the choices under them,
                while a type switch keeps the control and hands its selected
                layer over. */}
            <CapabilityTabs key={group} signals={signals} selected={selected} />
            <div className="flex shrink-0 items-center gap-1">
              {closeButton}
            </div>
          </div>
        )}
        {selected === "search" || selected === "research" ? (
          <HomeExploreSuggestions
            signals={signals}
            kind={selected}
            headerAction={closeButton}
          />
        ) : (
          <CapabilityChoices signals={signals} selected={selected} />
        )}
      </TabsContent>
    </Tabs>
  );
}

/**
 * The tray without capability tabs: whichever entry opened it already named
 * the capability. Create or Workflow opened as a whole offers its kinds as the
 * tray's top-edge tabs, drawn as the capability tabs were, and the tray is the
 * open tab's panel; the close control ends that row of tabs. A kind opened
 * directly, from a card's choice or a type the slash search found, has the
 * tray to itself: the panel runs up to the top, and its first line names the
 * kind and ends with the close control, both on the panel's tint.
 *
 * Either way the tray keeps one height, and its covers scroll out from the
 * panel's top edge or from the foot of that line, never from a strip of empty
 * tint below it (see `CapabilityTrayBody`). The panel clips to its own
 * corners, so a cover scrolled into a rounded corner follows the curve.
 * Document, Image and Website can each have their own category filters.
 */
function KindTabsTray({
  signals,
  selected,
  closeButton,
  className,
  imageCategories,
  websiteCategories,
}: CapabilityTrayProps & {
  readonly imageCategories: boolean;
  readonly websiteCategories: boolean;
}) {
  const offered = useGet(signals.taskChips.home.kindTabs$);
  const kinds = useTrayKinds(signals, selected);
  const titled = !offered || kinds.tabs === null;
  const trayClassName = cn(
    CAPABILITY_TRAY,
    // A titled panel holds its 48px name line inside, where a tabbed one
    // stands under a 40px row of tabs, but what follows the name sits 4px
    // under its line instead of 16px under the tabs' foot, so its window
    // ends up 4px taller.
    titled
      ? "[--capability-tray-body:18.5rem]"
      : "[--capability-tray-body:18.25rem]",
    className,
  );
  const choices =
    selected === "search" || selected === "research" ? (
      <HomeExploreSuggestions
        signals={signals}
        kind={selected}
        fit
        under={titled ? "title" : "edge"}
      />
    ) : selected === "document" ? (
      <ComposerDocumentTemplateCategories signals={signals} />
    ) : selected === "image" && imageCategories ? (
      <ComposerImageTemplateCategories signals={signals} />
    ) : selected === "website" && websiteCategories ? (
      <ComposerWebsiteExamples signals={signals} />
    ) : (
      <CapabilityChoices
        signals={signals}
        selected={selected}
        under={titled ? "title" : "edge"}
      />
    );
  if (titled) {
    return (
      <section aria-label={kinds.label} className={trayClassName}>
        <div
          data-slot="capability-tray"
          className={cn(
            CAPABILITY_TRAY_SURFACE,
            // Whatever follows the name, a category line or the covers'
            // window, starts 4px under its line: the line is taller than the
            // name, so that is 14px under the name itself.
            "gap-1 overflow-hidden pt-2",
          )}
        >
          {/* The name starts on the covers' left edge; the close control ends
              the line on the same edge as their right side. */}
          <div className="flex h-10 min-w-0 shrink-0 items-center gap-3">
            <h2
              key={kinds.title}
              className={cn(
                "min-w-0 truncate text-sm font-medium text-foreground",
                RAIL_ITEM_ENTER,
              )}
            >
              {kinds.title}
            </h2>
            <div className="ml-auto flex shrink-0 items-center">
              {closeButton}
            </div>
          </div>
          {choices}
        </div>
      </section>
    );
  }
  const { tabs } = kinds;
  return (
    <Tabs
      value={tabs.value}
      onValueChange={tabs.select}
      className={trayClassName}
    >
      <div className="flex min-w-0 items-end">
        <TabsPrimitive.List
          aria-label={kinds.label}
          // The last tab's concave corner hangs 16px past it; the end padding
          // keeps the scroller from clipping it.
          className="relative flex min-w-0 flex-1 items-end overflow-x-auto pr-4 [scrollbar-width:none]"
        >
          <TabsPrimitive.Indicator className={CAPABILITY_TAB_INDICATOR} />
          {tabs.items.map(({ value, Icon, label }) => {
            return (
              <TabsPrimitive.Tab
                key={value}
                value={value}
                className={CAPABILITY_TAB}
              >
                <Icon className="size-4" aria-hidden />
                {label}
              </TabsPrimitive.Tab>
            );
          })}
        </TabsPrimitive.List>
        <div className="ml-auto flex h-10 shrink-0 items-center pl-2 pr-4 sm:pr-5">
          {closeButton}
        </div>
      </div>
      <TabsContent
        value={tabs.value}
        data-slot="capability-tray"
        className={cn(
          CAPABILITY_TRAY_SURFACE,
          CAPABILITY_TRAY_CORNER,
          "overflow-hidden",
          tabs.value === tabs.items[0]?.value && "rounded-tl-none",
        )}
      >
        {choices}
      </TabsContent>
    </Tabs>
  );
}

const WORKFLOW_KIND_ICONS = {
  scheduled: Clock,
  triggers: Zap,
  advanced: Workflow,
} as const satisfies Record<HomeWorkflowKind, LucideIcon>;

/**
 * The tray's capability, which names the tray and its kinds' tabs; the kinds
 * a tray opened as a whole offers as those tabs, Create's types or Workflow's
 * kinds; and the title a tray opened on one kind shows instead. Explore has
 * no kinds, and its cards already name their own region after the
 * capability.
 */
function useTrayKinds(signals: ComposerSignals, selected: HomeTask) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.capabilityHome;
    },
    { returnObjects: true },
  );
  const tasks = t(
    ($) => {
      return $.chat.taskChips.tasks;
    },
    { returnObjects: true },
  );
  const openTask = useSet(signals.taskChips.home.openCreation$);
  const openWorkflow = useSet(signals.taskChips.home.selectWorkflowKind$);
  const pageSignal = useGet(pageSignal$);
  const workflowKind = useGet(signals.taskChips.home.workflowKind$);
  if (selected === "search" || selected === "research") {
    return { label: undefined, title: copy[selected].title, tabs: null };
  }
  if (selected === "workflow") {
    return {
      label: tasks.workflow,
      title: copy.workflow[workflowKind].title,
      tabs: {
        value: workflowKind,
        items: WORKFLOW_KINDS.map(({ kind }) => {
          return {
            value: kind,
            Icon: WORKFLOW_KIND_ICONS[kind],
            label: copy.workflow[kind].shortTitle,
          };
        }),
        select: (kind: HomeWorkflowKind) => {
          detach(openWorkflow(kind, pageSignal), Reason.DomCallback);
        },
      },
    };
  }
  return {
    label: copy.create.title,
    title: tasks[selected],
    tabs: {
      value: selected,
      items: CREATE_TASKS.map(({ task }) => {
        return {
          value: task,
          Icon: COMPOSER_CREATE_ICONS[task],
          label: tasks[task],
        };
      }),
      select: (task: ComposerTask) => {
        detach(openTask(task, pageSignal), Reason.DomCallback);
      },
    },
  };
}

/**
 * The open kind's covers in the tray's window, keyed so each opens at its
 * top.
 */
function CapabilityChoices({
  signals,
  selected,
  under,
}: {
  readonly signals: ComposerSignals;
  readonly selected: Exclude<HomeTask, HomeExploreKind>;
  readonly under?: "edge" | "title";
}) {
  if (selected === "presentation") {
    return (
      <ComposerPresentationRecommendations signals={signals} under={under} />
    );
  }
  return (
    <CapabilityTrayBody key={selected} under={under}>
      {selected === "workflow" ? (
        <HomeWorkflowSuggestions signals={signals} />
      ) : (
        <ComposerTaskTemplates signals={signals} selected={selected} />
      )}
    </CapabilityTrayBody>
  );
}

/**
 * An Explore choice. The cards resolve in reading order as their capability
 * arrives, on the same stagger as the covers on Create and Workflow.
 */
function HomeActionCard({
  title,
  Icon,
  index,
  onClick,
}: {
  readonly title: string;
  readonly Icon: LucideIcon;
  readonly index: number;
  readonly onClick: () => void;
}) {
  return (
    <Button
      variant="quiet"
      iconSize="lg"
      aria-label={title}
      style={{ animationDelay: railItemEnterDelay(index) }}
      className={surfaceVariants({
        radius: "compact",
        interactive: true,
        // The tray's tint already sets the card apart, so it keeps the
        // surface's white and shadow and lets go of the line.
        className: cn(
          "h-auto min-h-16 min-w-0 justify-start gap-3 border-transparent p-4 text-left whitespace-normal text-foreground hover:bg-card active:bg-card motion-reduce:transition-none @xl:min-h-28 @xl:flex-col @xl:items-start @xl:justify-between @xl:gap-5",
          RAIL_ITEM_ENTER,
        ),
      })}
      onClick={onClick}
    >
      <Icon strokeWidth={1.8} className="text-muted-foreground" aria-hidden />
      <span className="min-w-0 text-sm font-medium">{title}</span>
    </Button>
  );
}

/**
 * Find people's or Research's starting points. Under the capability tabs, a
 * header line says what the capability finds and holds the tray's close
 * control as `headerAction`; a tray that names the capability elsewhere and
 * closes from its own top row leaves the line out and shows only the cards.
 */
function HomeExploreSuggestions({
  signals,
  kind,
  headerAction,
  fit = false,
  under,
}: {
  readonly signals: ComposerSignals;
  readonly kind: HomeExploreKind;
  readonly headerAction?: ReactNode;
  /** A tray of its own, which never switches kinds, takes the cards' height. */
  readonly fit?: boolean;
  readonly under?: "edge" | "title";
}) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.capabilityHome;
    },
    { returnObjects: true },
  );
  const prepare = useSet(signals.taskChips.home.prepareExplore$);
  const pageSignal = useGet(pageSignal$);
  const suggestions =
    kind === "search"
      ? PEOPLE_SUGGESTIONS.map(({ id, Icon }) => {
          return { id, title: copy.search.items[id], Icon };
        })
      : RESEARCH_SUGGESTIONS.map(({ id, Icon }) => {
          return { id, title: copy.research.items[id], Icon };
        });
  return (
    <section
      aria-label={copy[kind].title}
      className="flex min-w-0 flex-col gap-4"
    >
      {/* The tab above names the capability, so the header line says what
          it finds instead of naming it twice. */}
      {headerAction !== undefined && (
        <div className="flex min-w-0 items-center justify-between gap-3">
          <p
            key={kind}
            className={cn(
              "min-w-0 truncate pl-0.5 text-sm text-muted-foreground",
              RAIL_ITEM_ENTER,
            )}
          >
            {copy[kind].description}
          </p>
          {headerAction}
        </div>
      )}
      <CapabilityTrayBody key={kind} fit={fit} under={under}>
        <div className="grid gap-3 @xl:grid-cols-2 @2xl:grid-cols-3">
          {suggestions.map(({ id, title, Icon }, index) => {
            return (
              <HomeActionCard
                key={id}
                title={title}
                Icon={Icon}
                index={index}
                onClick={() => {
                  detach(
                    prepare(
                      t(
                        ($) => {
                          return $.chat.capabilityHome[kind].prompt;
                        },
                        { task: title },
                      ),
                      pageSignal,
                    ),
                    Reason.DomCallback,
                  );
                }}
              />
            );
          })}
        </div>
      </CapabilityTrayBody>
    </section>
  );
}

/**
 * The Workflow tray's kinds, every one as the same shelf covers. Scheduled
 * leads with its two starters and then offers the recommendations that run on
 * a clock; Triggers draws each source over what it leaves behind; Advanced
 * keeps the whole recommendation shelf.
 */
function HomeWorkflowSuggestions({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.capabilityHome;
    },
    { returnObjects: true },
  );
  const recommendations = t(
    ($) => {
      return $.chat.taskChips.workflows.items;
    },
    {
      returnObjects: true,
    },
  );
  const kind = useGet(signals.taskChips.home.workflowKind$);
  const prepareWorkflow = useSet(signals.taskChips.home.prepareWorkflow$);
  const pageSignal = useGet(pageSignal$);
  const prepare = (draft: WorkflowRecommendationDraft) => {
    detach(prepareWorkflow(draft, pageSignal), Reason.DomCallback);
  };
  const recommendationTile = (item: WorkflowRecommendation) => {
    return (
      <WorkflowTile
        key={item.id}
        title={recommendations[item.id].title}
        cover={item.cover}
        onSelect={() => {
          prepare({
            template: item.templateId
              ? {
                  id: item.templateId,
                  title: recommendations[item.id].templateTitle,
                }
              : null,
            prompt: recommendations[item.id].prompt,
          });
        }}
      />
    );
  };
  const tiles =
    kind === "advanced"
      ? WORKFLOW_RECOMMENDATIONS.map(recommendationTile)
      : kind === "scheduled"
        ? [
            ...SCHEDULE_SUGGESTIONS.map(({ id, cover }) => {
              const title = copy.workflow.scheduled.items[id];
              return (
                <WorkflowTile
                  key={id}
                  title={title}
                  cover={cover}
                  onSelect={() => {
                    prepare({
                      template: null,
                      prompt: t(
                        ($) => {
                          return $.chat.capabilityHome.workflow.scheduled
                            .prompt;
                        },
                        { task: title },
                      ),
                    });
                  }}
                />
              );
            }),
            ...SCHEDULED_RECOMMENDATIONS.map(recommendationTile),
          ]
        : TRIGGER_EXAMPLES.map(({ id, source, mode, cover }) => {
            const steps = copy.workflow.triggers.items[id];
            return (
              <WorkflowTile
                key={id}
                title={steps.title}
                cover={cover}
                description={`${source}: ${steps.event} → ${steps.action} → ${steps.result}`}
                onSelect={() => {
                  prepare({
                    template: null,
                    prompt: t(
                      ($) => {
                        return mode === "monitor"
                          ? $.chat.capabilityHome.workflow.triggers
                              .monitorPrompt
                          : $.chat.capabilityHome.workflow.triggers.eventPrompt;
                      },
                      {
                        task: steps.title,
                        source,
                        event: steps.event,
                        action: steps.action,
                        result: steps.result,
                      },
                    ),
                  });
                }}
              />
            );
          });
  const title =
    kind === "scheduled"
      ? copy.workflow.scheduled.setupTitle
      : copy.workflow[kind].title;
  // The kind's tab and "View all" sit in the tray's header line, so the
  // section keeps its name for assistive tech without a second visible title.
  return (
    <section aria-label={title} className="flex min-w-0 flex-col gap-5">
      <ComposerRail
        key={kind}
        rail={`home:${kind}-workflows`}
        itemWidth={200}
        items={tiles}
      />
    </section>
  );
}

export function CapabilityCloseButton({
  signals,
  onClose,
}: {
  readonly signals: ComposerSignals;
  /** Replaces the plain close, as the home's swap back to its cards does. */
  readonly onClose?: () => void;
}) {
  const { t } = useTranslation();
  const close = useSet(signals.taskChips.home.close$);
  const pageSignal = useGet(pageSignal$);
  return (
    <Button
      variant="quiet"
      size="icon-sm"
      iconSize="md"
      aria-label={t(($) => {
        return $.chat.capabilityHome.back;
      })}
      className="shrink-0 text-muted-foreground"
      onClick={
        onClose ??
        (() => {
          detach(close(pageSignal), Reason.DomCallback);
        })
      }
    >
      <X aria-hidden />
    </Button>
  );
}

/** Existing conversations keep their messages while opening the home tray. */
export function ComposerCapabilityTray({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const selected = useGet(signals.taskChips.home.menuTask$);
  if (selected === null) {
    return null;
  }
  return (
    <div className="@container -mb-6 max-h-[min(50dvh,32rem)] overflow-y-auto [scrollbar-width:none]">
      <CapabilityTray
        signals={signals}
        selected={selected}
        closeButton={<CapabilityCloseButton signals={signals} />}
        className=""
      />
    </div>
  );
}
