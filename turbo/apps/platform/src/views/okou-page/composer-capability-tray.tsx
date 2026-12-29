import {
  CreateTemplatePage,
  isCreateTask,
  useTemplatePages,
} from "./create-template-page.tsx";
import type { ReactNode } from "react";
import { Tabs as TabsPrimitive } from "@base-ui/react/tabs";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowRightLeft,
  BookOpenCheck,
  Building2,
  ChartNoAxesCombined,
  Clock,
  FlaskConical,
  Handshake,
  Link2,
  Megaphone,
  MessagesSquare,
  MicVocal,
  Network,
  Package,
  Podcast,
  Search,
  SlidersHorizontal,
  Users,
  Workflow,
  X,
  Zap,
  type LucideIcon,
} from "lucide-react";
import { Button, cn, surfaceVariants, Tabs, TabsContent } from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import type {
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
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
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
  isExploreTask,
  useBuilderHome,
  WORKFLOW_KINDS,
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

const AUDIENCE_SUGGESTIONS = [
  { id: "customers", Icon: Users },
  { id: "creators", Icon: Handshake },
  { id: "beta", Icon: FlaskConical },
  { id: "pilots", Icon: Building2 },
  { id: "launch", Icon: MessagesSquare },
  { id: "switching", Icon: ArrowRightLeft },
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

interface CapabilityTrayProps {
  readonly signals: ComposerSignals;
  readonly selected: HomeTask;
  readonly closeButton: ReactNode;
  readonly className: string;
}

/**
 * Opening Create or Workflow as a whole offers its kinds as tabs. A kind opened
 * directly, from a card's choice or a type the slash search found, has the
 * tray to itself: the panel runs up to the top, and its first line names the
 * kind and ends with the close control, both on the panel's tint.
 *
 * Either way the tray keeps one height, and its covers scroll out from the
 * panel's top edge or from the foot of that line, never from a strip of empty
 * tint below it (see `CapabilityTrayBody`). The panel clips to its own
 * corners, so a cover scrolled into a rounded corner follows the curve.
 * Document and Presentation always have categories. Image and Website each use
 * their own switch.
 */
export function CapabilityTray({
  signals,
  selected,
  closeButton,
  className,
}: CapabilityTrayProps) {
  const switches = useLastLoadable(featureSwitches$);
  const offered = useGet(signals.taskChips.home.kindTabs$);
  const kinds = useTrayKinds(signals, selected);
  // Wait only for panels whose initial layout depends on a rollout switch.
  if (switches.state === "loading" && ["image", "website"].includes(selected)) {
    return null;
  }
  const imageCategories =
    switches.state === "hasData" &&
    switches.data[FeatureSwitchKey.ComposerImageCategories];
  const websiteCategories =
    switches.state === "hasData" &&
    switches.data[FeatureSwitchKey.ComposerWebsiteCategories];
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
  const choices = isExploreTask(selected) ? (
    <HomeExploreSuggestions signals={signals} kind={selected} />
  ) : selected === "document" ? (
    <ComposerDocumentTemplateCategories signals={signals} />
  ) : selected === "presentation" ? (
    <ComposerPresentationRecommendations signals={signals} />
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
            selected === "presentation" && "ring-1 ring-inset ring-border",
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
  const viewSignal = useViewSignal();
  const workflowKind = useGet(signals.taskChips.home.workflowKind$);
  if (isExploreTask(selected)) {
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
          detach(openWorkflow(kind, viewSignal), Reason.DomCallback);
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
        detach(openTask(task, viewSignal), Reason.DomCallback);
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
  readonly selected: Exclude<
    HomeTask,
    HomeExploreKind | "document" | "presentation"
  >;
  readonly under: "edge" | "title";
}) {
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

function HomeExploreSuggestions({
  signals,
  kind,
}: {
  readonly signals: ComposerSignals;
  readonly kind: HomeExploreKind;
}) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.capabilityHome;
    },
    { returnObjects: true },
  );
  const builderHome = useBuilderHome(signals);
  const prepare = useSet(signals.taskChips.home.prepareExplore$);
  const viewSignal = useViewSignal();
  const suggestions =
    kind === "search"
      ? PEOPLE_SUGGESTIONS.map(({ id, Icon }) => {
          const title = copy.search.items[id];
          return { id, title, task: title, Icon };
        })
      : kind === "audience"
        ? AUDIENCE_SUGGESTIONS.map(({ id, Icon }) => {
            const title = copy.audience.items[id];
            return { id, title, task: title, Icon };
          })
        : RESEARCH_SUGGESTIONS.map(({ id, Icon }) => {
            if (builderHome && id === "traffic") {
              return {
                id,
                title: copy.research.builder.trafficLabel,
                task: copy.research.builder.traffic,
                Icon,
              };
            }
            const title = copy.research.items[id];
            return { id, title, task: title, Icon };
          });
  return (
    <section
      aria-label={copy[kind].title}
      className="flex min-w-0 flex-col gap-4"
    >
      <CapabilityTrayBody key={kind} fit under="title">
        <div className="grid gap-3 @xl:grid-cols-2 @2xl:grid-cols-3">
          {suggestions.map(({ id, title, task, Icon }, index) => {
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
                        { task },
                      ),
                      viewSignal,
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
  const viewSignal = useViewSignal();
  const prepare = (draft: WorkflowRecommendationDraft) => {
    detach(prepareWorkflow(draft, viewSignal), Reason.DomCallback);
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
  const viewSignal = useViewSignal();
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
          detach(close(viewSignal), Reason.DomCallback);
        })
      }
    >
      <X aria-hidden />
    </Button>
  );
}

const COMPOSER_TRAY = "@container -mb-6 max-h-[min(50dvh,32rem)]";

/** Existing conversations keep their messages while opening the home tray. */
export function ComposerCapabilityTray({
  signals,
}: {
  readonly signals: ComposerSignals;
}) {
  const selected = useGet(signals.taskChips.home.menuTask$);
  const pages = useTemplatePages();
  if (selected === null) {
    return null;
  }
  if (pages && isCreateTask(selected)) {
    return (
      <div className={cn(COMPOSER_TRAY, "flex flex-col")}>
        <CreateTemplatePage
          signals={signals}
          selected={selected}
          closeButton={<CapabilityCloseButton signals={signals} />}
        />
      </div>
    );
  }
  return (
    <div
      className={cn(COMPOSER_TRAY, "overflow-y-auto [scrollbar-width:none]")}
    >
      <CapabilityTray
        signals={signals}
        selected={selected}
        closeButton={<CapabilityCloseButton signals={signals} />}
        className=""
      />
    </div>
  );
}
