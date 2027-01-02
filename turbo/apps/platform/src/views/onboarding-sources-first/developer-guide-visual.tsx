import type { ReactNode } from "react";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { cn } from "@okouai/ui";
import {
  Blocks,
  Laptop,
  MousePointer2,
  SquareTerminal,
  Triangle,
} from "lucide-react";
import {
  developerGuide$,
  type DeveloperClient,
} from "../../signals/onboarding/developer-guide.ts";
import { theme$ } from "../../signals/theme.ts";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { ProviderIcon } from "../okou-page/components/settings/provider-icons.tsx";
import {
  builderAppsDarkImg,
  builderAppsLightImg,
  builderCloudDarkImg,
  builderCloudLightImg,
  builderDeviceDarkImg,
  builderDeviceLightImg,
  builderGoalsDarkImg,
  builderGoalsLightImg,
  builderPromptDarkImg,
  builderPromptLightImg,
  builderThemeDarkImg,
  builderThemeLightImg,
  builderWhoDarkImg,
  builderWhoLightImg,
  mcpHeroDemoPosterImg,
  mcpHeroDemoVideoUrl,
} from "../okou-page/platform-assets.ts";
import { ProductMark, stepSurface } from "./onboarding-step-parts.tsx";

export function ClientMark({
  client,
  className,
}: {
  readonly client: DeveloperClient;
  readonly className: string;
}) {
  if (client === "t3") {
    return <SquareTerminal aria-hidden className={className} />;
  }
  if (client === "cursor") {
    return (
      <svg
        aria-hidden="true"
        className={className}
        viewBox="0 0 24 24"
        fill="currentColor"
        fillRule="evenodd"
      >
        <path d="M22.106 5.68L12.5.135a.998.998 0 00-.998 0L1.893 5.68a.84.84 0 00-.419.726v11.186c0 .3.16.577.42.727l9.607 5.547a.999.999 0 00.998 0l9.608-5.547a.84.84 0 00.42-.727V6.407a.84.84 0 00-.42-.726zm-.603 1.176L12.228 22.92c-.063.108-.228.064-.228-.061V12.34a.59.59 0 00-.295-.51l-9.11-5.26c-.107-.062-.063-.228.062-.228h18.55c.264 0 .428.286.296.514z" />
      </svg>
    );
  }
  return (
    <ProviderIcon
      type={
        client === "codex" ? "codex-oauth-token" : "claude-code-oauth-token"
      }
      className={className}
    />
  );
}

/**
 * Illustrations share one height, so the picture stays put between steps.
 * `inset` shifts out the file's blank side, so the drawing starts where the
 * title does.
 */
export function GuideScene({
  light,
  dark,
  inset,
}: {
  readonly light: string;
  readonly dark: string;
  readonly inset: string;
}) {
  const mode = useGet(theme$);
  return (
    <img
      alt=""
      src={mode === "dark" ? dark : light}
      className={cn(
        "mt-4 hidden max-h-[26dvh] w-auto max-w-full object-contain lg:block lg:h-60",
        inset,
      )}
    />
  );
}

const scenes = {
  cloud: {
    light: builderCloudLightImg,
    dark: builderCloudDarkImg,
    inset: "-translate-x-[8.6%] rtl:translate-x-[14.3%]",
  },
  theme: {
    light: builderThemeLightImg,
    dark: builderThemeDarkImg,
    inset: "-translate-x-[1.9%] rtl:translate-x-[5.3%]",
  },
  goals: {
    light: builderGoalsLightImg,
    dark: builderGoalsDarkImg,
    inset: "-translate-x-[7.4%] rtl:translate-x-[5.8%]",
  },
  who: {
    light: builderWhoLightImg,
    dark: builderWhoDarkImg,
    inset: "-translate-x-[5.6%] rtl:translate-x-[6.5%]",
  },
  device: {
    light: builderDeviceLightImg,
    dark: builderDeviceDarkImg,
    inset: "-translate-x-[4%] rtl:translate-x-[3.5%]",
  },
  apps: {
    light: builderAppsLightImg,
    dark: builderAppsDarkImg,
    inset: "-translate-x-[10.3%] rtl:translate-x-[15.7%]",
  },
  prompt: {
    light: builderPromptLightImg,
    dark: builderPromptDarkImg,
    inset: "-translate-x-[16.3%] rtl:translate-x-[13.2%]",
  },
} as const;

type SceneKey = keyof typeof scenes;

/** Every Builder onboarding step shows an illustration tailored to that step. */
export function TaskScene({ scene }: { readonly scene?: SceneKey } = {}) {
  const { stage } = useGet(developerGuide$);
  const key: SceneKey = scene ?? (stage === "mcp" ? "apps" : stage);
  return <GuideScene {...scenes[key]} />;
}

/** Silent Connect MCP demo. Desktop only, like the pictures it stands in for. */
export function McpDemoVideo() {
  const { t } = useTranslation();
  return (
    <div className="mt-8 hidden overflow-hidden rounded-xl border border-border bg-card shadow-xs lg:block">
      <video
        className="block aspect-video w-full object-cover"
        src={mcpHeroDemoVideoUrl}
        poster={mcpHeroDemoPosterImg}
        autoPlay
        loop
        muted
        playsInline
        controls
        aria-label={t(($) => {
          return $.onboarding.developer.agentTitle;
        })}
      />
    </div>
  );
}

/** Dots travel from the agent to the computer. Both ends sit at one height. */
function Arc() {
  return (
    <svg
      viewBox="0 0 100 24"
      fill="none"
      aria-hidden="true"
      preserveAspectRatio="none"
      className="h-5 min-w-0 flex-1 text-muted-foreground/60 rtl:-scale-x-100"
    >
      <path
        d="M4 16Q50 0 96 16"
        className="motion-safe:animate-[guide-route-flow_0.9s_linear_infinite]"
        stroke="currentColor"
        strokeWidth={2}
        strokeDasharray="0.5 7.5"
        strokeLinecap="round"
        vectorEffect="non-scaling-stroke"
      />
    </svg>
  );
}

/** Marks joined by a dotted line: who works on what, and through what. */
export function GuideRoute({
  ends,
  via,
}: {
  readonly ends: readonly [ReactNode, ReactNode];
  readonly via?: ReactNode;
}) {
  const mark = "grid size-10 shrink-0 place-items-center";
  return (
    <span
      aria-hidden
      className="mx-auto flex w-full max-w-60 items-center gap-2"
    >
      <span className={mark}>{ends[0]}</span>
      <Arc />
      {via && (
        <>
          <span className={mark}>{via}</span>
          <Arc />
        </>
      )}
      <span className={mark}>{ends[1]}</span>
    </span>
  );
}

/** The route Okou MCP opens, whether or not the client has signed in yet. */
export function GuidePath() {
  const { t } = useTranslation();
  const { goal, client } = useGet(developerGuide$);
  const apps = goal === "apps";
  const tile = stepSurface({
    className: "grid size-14 place-items-center",
  });
  const nodes = [
    {
      mark: <ClientMark client={client} className="size-7" />,
      label: t(($) => {
        return $.onboarding.developer.clients[client];
      }),
    },
    {
      mark: <OkouLogomark className="size-7 text-primary-300" />,
      label: t(($) => {
        return $.onboarding.developer.mcp;
      }),
    },
    {
      mark: apps ? (
        <Blocks className="size-7" />
      ) : (
        <Laptop className="size-7" />
      ),
      label: t(($) => {
        return apps
          ? $.onboarding.developer.appsLabel
          : $.remoteDevices.usage.computer;
      }),
    },
  ];
  return (
    <div
      aria-hidden
      className="mt-8 hidden items-start text-sm font-medium lg:flex"
    >
      {nodes.map((node, index) => {
        return (
          <span key={node.label} className="contents">
            {index > 0 && (
              <span className="flex h-14 min-w-0 flex-1 items-center px-3">
                <Arc />
              </span>
            )}
            {/* The outer marks end where the video does, labels included. */}
            <span
              className={cn(
                "grid w-14 shrink-0 grid-cols-1 gap-2.5 whitespace-nowrap",
                index === 0 && "justify-items-start",
                index === 1 && "justify-items-center",
                index === 2 && "justify-items-end",
              )}
            >
              <span className={tile}>{node.mark}</span>
              {node.label}
            </span>
          </span>
        );
      })}
    </div>
  );
}

/** The tinted stage a choice's picture stands on. */
export function PreviewStage({ children }: { readonly children: ReactNode }) {
  return (
    <span
      aria-hidden
      className="flex h-28 items-center justify-center rounded-xl bg-muted px-4 text-foreground dark:bg-nested-fill sm:h-44"
    >
      {children}
    </span>
  );
}

/** A reachable desktop with its terminal, or an agent holding your apps. */
export function GoalPreview({ kind }: { readonly kind: "remote" | "apps" }) {
  const panel = "absolute rounded-lg border border-border bg-card";
  return (
    <PreviewStage>
      <span className="relative block h-28 w-44">
        {kind === "remote" ? (
          <>
            <span className={cn(panel, "top-0 left-0 h-24 w-36")}>
              <span className="flex h-5 items-center gap-1 border-b border-border px-2">
                <i className="size-1.5 rounded-full bg-primary" />
                <i className="size-1.5 rounded-full bg-current opacity-20" />
                <i className="size-1.5 rounded-full bg-current opacity-20" />
              </span>
              <span className="grid w-3/5 gap-2 p-3">
                <Line className="w-4/5 opacity-60" />
                <Line className="w-full" />
                <Line className="w-3/5" />
              </span>
            </span>
            <span className="absolute right-0 bottom-0 grid h-16 w-24 content-start gap-2 rounded-lg bg-brand-charcoal p-3 text-on-filled">
              <SquareTerminal className="size-4" />
              <Line className="w-4/5 opacity-60" />
              <Line className="w-2/5" />
            </span>
            <MousePointer2 className="absolute top-12 left-16 size-5 fill-primary text-foreground" />
          </>
        ) : (
          <>
            <span
              className={cn(
                panel,
                "top-0 left-2 grid h-20 w-40 content-start gap-2 p-3",
              )}
            >
              <ClientMark client="codex" className="size-4" />
              <Line className="w-3/5 opacity-60" />
              <Line className="w-4/5" />
            </span>
            <span className="absolute inset-x-0 bottom-0 flex justify-center gap-2">
              {[
                <ProductMark key="github" name="github" />,
                <ProductMark key="slack" name="slack" />,
                // Vercel's mark is this triangle.
                <Triangle key="vercel" className="size-6 fill-current" />,
              ].map((mark) => {
                return (
                  <span
                    key={mark.key}
                    className="grid size-12 place-items-center rounded-lg border border-border bg-card"
                  >
                    {mark}
                  </span>
                );
              })}
            </span>
          </>
        )}
      </span>
    </PreviewStage>
  );
}

/** What each choice opens, drawn small: finished work, or a linked computer. */
export function RolePreview({ kind }: { readonly kind: "work" | "builder" }) {
  return (
    <PreviewStage>
      <span className="relative block h-28 w-44">
        {kind === "work" ? (
          <>
            <span className="absolute top-0 left-2 grid h-28 w-28 content-start gap-2 rounded-lg border border-border bg-card p-3">
              <Line className="w-3/5 opacity-60" />
              <Line className="w-full" />
              <Line className="w-4/5" />
              <Line className="w-full" />
              <Line className="w-2/5" />
            </span>
            <span className="absolute right-0 bottom-3 flex h-16 w-20 items-end gap-1.5 rounded-lg border border-border bg-card p-3">
              <i className="h-2/5 flex-1 rounded-sm bg-primary-200" />
              <i className="h-3/5 flex-1 rounded-sm bg-primary-200" />
              <i className="h-full flex-1 rounded-sm bg-primary" />
            </span>
          </>
        ) : (
          <>
            <span className="absolute top-0 left-0 grid h-24 w-36 content-start gap-2 rounded-lg bg-brand-charcoal p-3 text-on-filled">
              <SquareTerminal className="size-4" />
              <Line className="w-3/5 opacity-60" />
              <Line className="w-4/5" />
              <Line className="w-2/5" />
            </span>
            <span className="absolute right-0 bottom-0 grid h-16 w-20 place-items-center rounded-lg border border-border bg-card">
              <Laptop className="size-7" />
              <i className="absolute top-2 right-2 size-1.5 rounded-full bg-primary" />
            </span>
          </>
        )}
      </span>
    </PreviewStage>
  );
}

function Line({ className }: { readonly className: string }) {
  return (
    <span
      className={cn("block h-1 rounded-full bg-current opacity-20", className)}
    />
  );
}

/** A miniature of what opens. It carries no real content. */
export function GuidePreview({
  kind,
  className,
}: {
  readonly kind: "terminal" | "desktop";
  readonly className?: string;
}) {
  return (
    <span
      aria-hidden
      className={cn(
        "flex aspect-[8/5] flex-col overflow-hidden rounded-lg border border-border bg-muted text-foreground",
        className,
      )}
    >
      <span className="flex h-[18%] shrink-0 items-center gap-1 border-b border-border px-2">
        {[0, 1, 2].map((dot) => {
          return (
            <i
              key={dot}
              className="size-1 rounded-full bg-current opacity-25"
            />
          );
        })}
      </span>
      {kind === "terminal" && (
        <span className="grid min-h-0 flex-1 content-evenly px-[8%]">
          <Line className="w-[46%] opacity-60" />
          <Line className="w-[72%]" />
          <Line className="w-[12%] opacity-60" />
        </span>
      )}
      {kind === "desktop" && (
        <span className="relative block min-h-0 flex-1">
          <span className="absolute top-[16%] left-[14%] grid h-[52%] w-1/2 content-start gap-1 rounded-sm bg-card p-1.5">
            <Line className="w-3/5" />
            <Line className="w-[85%]" />
          </span>
          <span className="absolute top-[30%] left-[48%] h-[42%] w-[36%] rounded-sm border border-border bg-card" />
        </span>
      )}
    </span>
  );
}
