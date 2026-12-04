import {
  Activity,
  AlarmClock,
  BellOff,
  BellRing,
  Bug,
  Calendar,
  CalendarCheck,
  CalendarClock,
  CalendarPlus,
  CalendarSearch,
  CalendarSync,
  CalendarX,
  ChartColumn,
  ChartLine,
  ChartPie,
  ClipboardList,
  Coffee,
  Contact,
  Copy,
  Eraser,
  FileChartColumn,
  FileCode,
  FileDiff,
  FilePlus,
  FileText,
  Files,
  Focus,
  FolderInput,
  FolderTree,
  Forward,
  GitCompare,
  GitMerge,
  GitPullRequest,
  Globe,
  Handshake,
  HardDrive,
  History,
  Image,
  Inbox,
  Languages,
  Layers,
  LayoutDashboard,
  Lightbulb,
  ListFilter,
  ListOrdered,
  ListTodo,
  MailCheck,
  MailPlus,
  Mails,
  Map,
  MapPin,
  Megaphone,
  Merge,
  MessageCircleQuestion,
  MessageSquare,
  MessageSquareText,
  MessagesSquare,
  NotebookPen,
  NotebookText,
  PackageCheck,
  PenLine,
  Presentation,
  Quote,
  Receipt,
  Reply,
  Rocket,
  Route,
  Scale,
  ScanEye,
  ScanSearch,
  Search,
  Send,
  ShieldAlert,
  ShieldCheck,
  Sigma,
  Sparkles,
  SquareFunction,
  Sun,
  Table,
  Target,
  TrendingDown,
  TrendingUp,
  Trophy,
  UserPen,
  UserPlus,
  Users,
  WandSparkles,
  Waypoints,
  Zap,
  type LucideIcon,
} from "lucide-react";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import copy from "./quick-actions-copy.json";

const QUICK_ACTION_TOOLS = [
  "gmail",
  "google-drive",
  "google-docs",
  "google-calendar",
  "google-sheets",
  "github",
  "google-ads",
  "google-meet",
  "notion",
  "google-analytics",
  "slack",
  "google-maps",
  "google-search-console",
  "google-contacts",
  "google-forms",
  "tiktok",
  "youtube",
  "meta-ads",
  "outlook-mail",
  "outlook-calendar",
  "x",
] as const satisfies readonly ConnectorSlug[];
export type QuickActionTool = (typeof QUICK_ACTION_TOOLS)[number];
type ActionGroup = "look" | "do" | "auto";

interface QuickActionEntry {
  readonly id: keyof typeof copy.actions;
  readonly g: ActionGroup;
  readonly tools: readonly [QuickActionTool, ...QuickActionTool[]];
  readonly also?: readonly QuickActionTool[];
  readonly Icon: LucideIcon;
}

const ENTRIES: readonly QuickActionEntry[] = [
  // Gmail
  { id: "gm-unread", g: "look", tools: ["gmail"], Icon: Inbox },
  { id: "gm-toreply", g: "look", tools: ["gmail"], Icon: Reply },
  { id: "gm-thread", g: "look", tools: ["gmail"], Icon: MessagesSquare },
  { id: "gm-find", g: "look", tools: ["gmail"], Icon: Search },
  { id: "gm-reply", g: "do", tools: ["gmail"], Icon: PenLine },
  { id: "gm-write", g: "do", tools: ["gmail"], Icon: MailPlus },
  { id: "gm-batch", g: "do", tools: ["gmail"], Icon: MailCheck },
  { id: "gm-followup", g: "do", tools: ["gmail"], Icon: Forward },
  { id: "gm-promo", g: "do", tools: ["gmail"], Icon: BellOff },
  { id: "gm-space", g: "do", tools: ["gmail", "google-drive"], Icon: Eraser },
  {
    id: "gm-invoice",
    g: "do",
    tools: ["gmail", "google-sheets", "google-drive"],
    also: ["google-sheets"],
    Icon: Receipt,
  },
  {
    id: "gm-client",
    g: "do",
    tools: ["gmail", "google-calendar", "google-drive"],
    also: ["google-drive"],
    Icon: Handshake,
  },
  { id: "gm-auto-draft", g: "auto", tools: ["gmail"], Icon: Zap },
  { id: "gm-auto-alert", g: "auto", tools: ["gmail"], Icon: BellRing },
  {
    id: "gm-auto-invoice",
    g: "auto",
    tools: ["gmail", "google-drive", "google-sheets"],
    also: ["google-drive"],
    Icon: FolderInput,
  },
  {
    id: "gm-auto-morning",
    g: "auto",
    tools: ["gmail", "google-calendar"],
    also: ["google-calendar"],
    Icon: Sun,
  },

  // Drive
  { id: "dr-find", g: "look", tools: ["google-drive"], Icon: Search },
  { id: "dr-sum", g: "look", tools: ["google-drive"], Icon: FileText },
  {
    id: "dr-ask",
    g: "look",
    tools: ["google-drive"],
    Icon: MessageCircleQuestion,
  },
  { id: "dr-recent", g: "look", tools: ["google-drive"], Icon: History },
  { id: "dr-ppt", g: "do", tools: ["google-drive"], Icon: Presentation },
  { id: "dr-report", g: "do", tools: ["google-drive"], Icon: Files },
  { id: "dr-organize", g: "do", tools: ["google-drive"], Icon: FolderTree },
  { id: "dr-space", g: "do", tools: ["google-drive"], Icon: HardDrive },
  { id: "dr-share", g: "do", tools: ["google-drive"], Icon: ShieldCheck },
  {
    id: "dr-auto-tidy",
    g: "auto",
    tools: ["google-drive"],
    Icon: CalendarSync,
  },

  // Docs
  { id: "dc-sum", g: "look", tools: ["google-docs"], Icon: FileText },
  { id: "dc-polish", g: "do", tools: ["google-docs"], Icon: WandSparkles },
  { id: "dc-translate", g: "do", tools: ["google-docs"], Icon: Languages },
  { id: "dc-write", g: "do", tools: ["google-docs"], Icon: PenLine },
  { id: "dc-format", g: "do", tools: ["google-docs"], Icon: ListOrdered },
  { id: "dc-review", g: "do", tools: ["google-docs"], Icon: MessageSquareText },
  { id: "dc-diff", g: "do", tools: ["google-docs"], Icon: FileDiff },
  { id: "dc-ppt", g: "do", tools: ["google-docs"], Icon: Presentation },
  {
    id: "dc-auto-weekly",
    g: "auto",
    tools: ["google-docs", "gmail", "google-calendar"],
    Icon: NotebookPen,
  },

  // Calendar
  { id: "ca-today", g: "look", tools: ["google-calendar"], Icon: Calendar },
  {
    id: "ca-free",
    g: "look",
    tools: ["google-calendar"],
    Icon: CalendarSearch,
  },
  { id: "ca-review", g: "look", tools: ["google-calendar"], Icon: ChartPie },
  { id: "ca-add", g: "do", tools: ["google-calendar"], Icon: CalendarPlus },
  { id: "ca-focus", g: "do", tools: ["google-calendar"], Icon: Focus },
  { id: "ca-conflict", g: "do", tools: ["google-calendar"], Icon: CalendarX },
  {
    id: "ca-brief",
    g: "do",
    tools: ["google-calendar", "gmail", "google-drive"],
    also: ["gmail"],
    Icon: NotebookText,
  },
  {
    id: "ca-schedule",
    g: "do",
    tools: ["google-calendar", "gmail"],
    also: ["gmail"],
    Icon: CalendarCheck,
  },
  {
    id: "ca-auto-brief",
    g: "auto",
    tools: ["google-calendar", "gmail"],
    Icon: Zap,
  },

  // Sheets
  { id: "sh-insight", g: "look", tools: ["google-sheets"], Icon: ScanSearch },
  { id: "sh-sum", g: "look", tools: ["google-sheets"], Icon: Sigma },
  { id: "sh-clean", g: "do", tools: ["google-sheets"], Icon: Eraser },
  { id: "sh-formula", g: "do", tools: ["google-sheets"], Icon: SquareFunction },
  { id: "sh-chart", g: "do", tools: ["google-sheets"], Icon: ChartColumn },
  { id: "sh-dash", g: "do", tools: ["google-sheets"], Icon: LayoutDashboard },
  { id: "sh-enrich", g: "do", tools: ["google-sheets"], Icon: Globe },
  { id: "sh-reconcile", g: "do", tools: ["google-sheets"], Icon: GitCompare },
  {
    id: "sh-mailmerge",
    g: "do",
    tools: ["google-sheets", "gmail"],
    Icon: Mails,
  },
  {
    id: "sh-auto-report",
    g: "auto",
    tools: ["google-sheets"],
    Icon: CalendarClock,
  },
  { id: "sh-auto-enrich", g: "auto", tools: ["google-sheets"], Icon: Zap },

  // GitHub
  { id: "gh-review-q", g: "look", tools: ["github"], Icon: GitPullRequest },
  { id: "gh-pr-sum", g: "look", tools: ["github"], Icon: FileCode },
  { id: "gh-week", g: "look", tools: ["github"], Icon: GitMerge },
  { id: "gh-review", g: "do", tools: ["github"], Icon: ScanEye },
  { id: "gh-ci", g: "do", tools: ["github"], Icon: Bug },
  { id: "gh-release", g: "do", tools: ["github"], Icon: Rocket },
  { id: "gh-issues", g: "do", tools: ["github"], Icon: ListFilter },
  { id: "gh-auto-ci", g: "auto", tools: ["github"], Icon: Zap },
  { id: "gh-auto-review", g: "auto", tools: ["github"], Icon: ScanEye },
  { id: "gh-auto-weekly", g: "auto", tools: ["github"], Icon: CalendarClock },

  // Google Ads
  { id: "ad-perf", g: "look", tools: ["google-ads"], Icon: ChartLine },
  { id: "ad-best", g: "look", tools: ["google-ads"], Icon: Trophy },
  { id: "ad-terms", g: "look", tools: ["google-ads"], Icon: Search },
  { id: "ad-waste", g: "do", tools: ["google-ads"], Icon: TrendingDown },
  { id: "ad-copy", g: "do", tools: ["google-ads"], Icon: PenLine },
  { id: "ad-budget", g: "do", tools: ["google-ads"], Icon: Scale },
  {
    id: "ad-auto-weekly",
    g: "auto",
    tools: ["google-ads"],
    Icon: CalendarClock,
  },
  { id: "ad-auto-alert", g: "auto", tools: ["google-ads"], Icon: BellRing },

  // Meet
  { id: "mt-sum", g: "look", tools: ["google-meet"], Icon: FileText },
  { id: "mt-todo", g: "look", tools: ["google-meet"], Icon: ListTodo },
  { id: "mt-quote", g: "look", tools: ["google-meet"], Icon: Quote },
  {
    id: "mt-pack",
    g: "do",
    tools: ["google-meet", "gmail", "google-docs"],
    also: ["google-docs"],
    Icon: PackageCheck,
  },
  { id: "mt-common", g: "do", tools: ["google-meet"], Icon: Layers },
  { id: "mt-auto", g: "auto", tools: ["google-meet"], Icon: Zap },

  // Notion
  { id: "no-ask", g: "look", tools: ["notion"], Icon: Search },
  { id: "no-sum", g: "look", tools: ["notion"], Icon: FileText },
  { id: "no-notes", g: "do", tools: ["notion"], Icon: NotebookPen },
  { id: "no-db", g: "do", tools: ["notion"], Icon: Table },
  { id: "no-stale", g: "do", tools: ["notion"], Icon: Copy },
  { id: "no-auto-enrich", g: "auto", tools: ["notion"], Icon: Zap },
  {
    id: "no-auto-meet",
    g: "auto",
    tools: ["notion", "google-meet"],
    also: ["google-meet"],
    Icon: FolderInput,
  },

  // Analytics
  {
    id: "an-overview",
    g: "look",
    tools: ["google-analytics"],
    Icon: ChartLine,
  },
  { id: "an-source", g: "look", tools: ["google-analytics"], Icon: Waypoints },
  {
    id: "an-pages",
    g: "look",
    tools: ["google-analytics"],
    Icon: FileChartColumn,
  },
  { id: "an-why", g: "do", tools: ["google-analytics"], Icon: Activity },
  { id: "an-optimize", g: "do", tools: ["google-analytics"], Icon: Target },
  {
    id: "an-auto",
    g: "auto",
    tools: ["google-analytics"],
    Icon: CalendarClock,
  },

  // Slack
  { id: "sl-announce", g: "do", tools: ["slack"], Icon: Megaphone },
  { id: "sl-dm", g: "do", tools: ["slack"], Icon: MessageSquare },
  { id: "sl-share", g: "do", tools: ["slack"], Icon: Send },
  { id: "sl-later", g: "do", tools: ["slack"], Icon: AlarmClock },
  {
    id: "sl-auto-weekly",
    g: "auto",
    tools: ["slack", "gmail", "google-calendar"],
    Icon: CalendarClock,
  },
  { id: "sl-auto-mail", g: "auto", tools: ["slack", "gmail"], Icon: BellRing },

  // Maps
  { id: "mp-near", g: "look", tools: ["google-maps"], Icon: MapPin },
  { id: "mp-time", g: "look", tools: ["google-maps"], Icon: Route },
  { id: "mp-day", g: "do", tools: ["google-maps"], Icon: Map },
  {
    id: "mp-meet",
    g: "do",
    tools: ["google-maps", "google-calendar"],
    Icon: Coffee,
  },
  { id: "mp-compare", g: "do", tools: ["google-maps"], Icon: Scale },

  // Search Console
  {
    id: "sc-perf",
    g: "look",
    tools: ["google-search-console"],
    Icon: ChartLine,
  },
  {
    id: "sc-queries",
    g: "look",
    tools: ["google-search-console"],
    Icon: Search,
  },
  {
    id: "sc-index",
    g: "look",
    tools: ["google-search-console"],
    Icon: ShieldAlert,
  },
  {
    id: "sc-grow",
    g: "do",
    tools: ["google-search-console"],
    Icon: TrendingUp,
  },
  {
    id: "sc-auto",
    g: "auto",
    tools: ["google-search-console"],
    Icon: CalendarClock,
  },

  // Contacts
  {
    id: "ct-find",
    g: "look",
    tools: ["google-contacts", "gmail"],
    Icon: Contact,
  },
  { id: "ct-dedupe", g: "do", tools: ["google-contacts"], Icon: Merge },
  {
    id: "ct-fill",
    g: "do",
    tools: ["google-contacts", "gmail"],
    Icon: UserPen,
  },
  {
    id: "ct-build",
    g: "do",
    tools: ["google-contacts", "gmail"],
    Icon: UserPlus,
  },
  { id: "ct-group", g: "do", tools: ["google-contacts"], Icon: Users },

  // Forms
  { id: "fm-sum", g: "look", tools: ["google-forms"], Icon: ClipboardList },
  { id: "fm-make", g: "do", tools: ["google-forms"], Icon: FilePlus },
  {
    id: "fm-sheet",
    g: "do",
    tools: ["google-forms", "google-sheets"],
    Icon: Table,
  },
  { id: "fm-follow", g: "do", tools: ["google-forms", "gmail"], Icon: Mails },
  { id: "fm-auto", g: "auto", tools: ["google-forms"], Icon: Zap },

  // TikTok
  { id: "tt-perf", g: "look", tools: ["tiktok"], Icon: ChartColumn },
  { id: "tt-why", g: "look", tools: ["tiktok"], Icon: Sparkles },
  { id: "tt-next", g: "do", tools: ["tiktok"], Icon: Lightbulb },
  { id: "tt-auto", g: "auto", tools: ["tiktok"], Icon: CalendarClock },

  // YouTube
  { id: "yt-perf", g: "look", tools: ["youtube"], Icon: ChartLine },
  { id: "yt-comments", g: "look", tools: ["youtube"], Icon: MessagesSquare },
  { id: "yt-reply", g: "do", tools: ["youtube"], Icon: Reply },
  { id: "yt-title", g: "do", tools: ["youtube"], Icon: WandSparkles },
  { id: "yt-next", g: "do", tools: ["youtube"], Icon: Lightbulb },
  { id: "yt-auto", g: "auto", tools: ["youtube"], Icon: Zap },

  // Meta Ads
  { id: "ma-perf", g: "look", tools: ["meta-ads"], Icon: ChartLine },
  { id: "ma-creative", g: "look", tools: ["meta-ads"], Icon: Image },
  {
    id: "ma-vs",
    g: "look",
    tools: ["meta-ads", "google-ads"],
    also: ["google-ads"],
    Icon: Scale,
  },
  { id: "ma-cut", g: "do", tools: ["meta-ads"], Icon: TrendingDown },
  { id: "ma-copy", g: "do", tools: ["meta-ads"], Icon: PenLine },
  { id: "ma-auto", g: "auto", tools: ["meta-ads"], Icon: CalendarClock },

  // Outlook
  { id: "ol-unread", g: "look", tools: ["outlook-mail"], Icon: Inbox },
  { id: "ol-toreply", g: "look", tools: ["outlook-mail"], Icon: Reply },
  { id: "ol-reply", g: "do", tools: ["outlook-mail"], Icon: PenLine },
  { id: "ol-batch", g: "do", tools: ["outlook-mail"], Icon: MailCheck },
  { id: "ol-followup", g: "do", tools: ["outlook-mail"], Icon: Forward },
  {
    id: "ol-auto",
    g: "auto",
    tools: ["outlook-mail", "outlook-calendar"],
    also: ["outlook-calendar"],
    Icon: Sun,
  },

  // Outlook Calendar
  { id: "oc-today", g: "look", tools: ["outlook-calendar"], Icon: Calendar },
  {
    id: "oc-free",
    g: "look",
    tools: ["outlook-calendar"],
    Icon: CalendarSearch,
  },
  {
    id: "oc-brief",
    g: "do",
    tools: ["outlook-calendar", "outlook-mail"],
    also: ["outlook-mail"],
    Icon: NotebookText,
  },
  { id: "oc-focus", g: "do", tools: ["outlook-calendar"], Icon: Focus },

  // X
  { id: "x-perf", g: "look", tools: ["x"], Icon: ChartColumn },
  { id: "x-buzz", g: "look", tools: ["x"], Icon: MessagesSquare },
  { id: "x-write", g: "do", tools: ["x"], Icon: PenLine },
  { id: "x-thread", g: "do", tools: ["x"], Icon: ListOrdered },
  { id: "x-auto", g: "auto", tools: ["x"], Icon: BellRing },
];

function actionWithCopy(entry: QuickActionEntry) {
  return { ...entry, ...copy.actions[entry.id] };
}
export type QuickAction = ReturnType<typeof actionWithCopy>;
export const quickActionToolCopy = copy.tools;

const ALIASES = {
  gmail: ["google mail", "email", "mail", "inbox"],
  "google-drive": ["google drive", "cloud storage", "files", "folders"],
  "google-docs": ["google docs", "document", "doc"],
  "google-calendar": ["google calendar", "schedule", "agenda"],
  "google-sheets": ["google sheets", "spreadsheet", "excel"],
  github: ["pr", "code", "repo"],
  "google-ads": ["adwords", "ads", "advertising"],
  "google-meet": ["google meet", "meeting", "transcript"],
  notion: ["notes", "wiki"],
  "google-analytics": ["google analytics", "ga4", "traffic"],
  "google-maps": ["google maps", "maps", "route"],
  "google-search-console": ["seo", "indexing"],
  "google-contacts": ["google contacts", "address book"],
  "google-forms": ["google forms", "survey", "questionnaire"],
  "meta-ads": ["facebook", "instagram", "ads", "advertising"],
  "outlook-mail": ["email", "mail", "inbox"],
  "outlook-calendar": ["calendar", "schedule", "agenda"],
  x: ["twitter"],
  slack: [],
  tiktok: [],
  youtube: [],
} as const satisfies Record<QuickActionTool, readonly string[]>;
const TOPICS = {
  expense: ["gm-invoice", "gm-auto-invoice"],
  billing: ["gm-invoice", "gm-auto-invoice"],
  report: ["dr-ppt", "dc-ppt", "dr-report", "dc-auto-weekly"],
  retrospective: ["ca-review", "an-why", "mt-common"],
  morning: ["gm-auto-morning", "ol-auto"],
  topics: ["tt-next", "yt-next"],
  budget: ["ad-budget", "ad-waste", "ma-cut"],
  minutes: ["mt-sum", "mt-pack", "mt-auto", "no-auto-meet"],
} satisfies Record<string, readonly QuickActionEntry["id"][]>;

export function sortQuickActionTools(connected: ReadonlySet<ConnectorSlug>) {
  return [
    ...QUICK_ACTION_TOOLS.filter((tool) => {
      return connected.has(tool);
    }),
    ...QUICK_ACTION_TOOLS.filter((tool) => {
      return !connected.has(tool);
    }),
  ];
}

export function actionsForQuickTool(tool: QuickActionTool, group: ActionGroup) {
  const actions = ENTRIES.filter((action) => {
    return action.g === group;
  });
  return [
    ...actions.filter((action) => {
      return action.tools[0] === tool;
    }),
    ...actions.filter((action) => {
      return action.also?.includes(tool);
    }),
  ].map(actionWithCopy);
}

export function searchQuickActions(
  query: string,
  tools: readonly QuickActionTool[],
) {
  const selected = tools
    .filter((tool) => {
      return [quickActionToolCopy[tool].name, ...ALIASES[tool]].some(
        (alias) => {
          return alias
            .toLowerCase()
            .split(/\s+/u)
            .some((word) => {
              return word.startsWith(query);
            });
        },
      );
    })
    .slice(0, 4);
  const topical = new Set<QuickActionEntry["id"]>(
    Object.entries(TOPICS).flatMap(([topic, ids]) => {
      return topic.startsWith(query) ? ids : [];
    }),
  );
  const actions = tools.flatMap((tool) => {
    return ENTRIES.filter(({ id, tools: required }) => {
      return (
        required[0] === tool &&
        (copy.actions[id].title.toLowerCase().includes(query) ||
          topical.has(id))
      );
    });
  });
  return { tools: selected, actions: actions.map(actionWithCopy) };
}
