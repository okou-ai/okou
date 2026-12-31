import type { ReactNode } from "react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
  surfaceVariants,
} from "@okouai/ui";
import { ArrowLeftRight, ChevronDown, Play } from "lucide-react";
import {
  type DeveloperApp,
  developerGuide$,
  chooseDeveloperTarget$,
  developerTarget$,
  selectedTask$,
  selectTask$,
  showingTaskPreview$,
  showTaskPreview$,
} from "../../signals/onboarding/developer-guide.ts";
import { CopyExample, SwitchDevice } from "./developer-guide-parts.tsx";
import { ClientMark } from "./developer-guide-visual.tsx";

const taskExamples = {
  remote: ["agents", "build", "disk"],
  github: ["reviews", "checks"],
  slack: ["mentions", "actions"],
  vercel: ["deploy", "previewBuild"],
} as const;
type DeveloperTaskExample =
  (typeof taskExamples)[keyof typeof taskExamples][number];

const sources = {
  agents: "Claude Code · pnpm test",
  build: "acme/web · pnpm build · 38s",
  disk: "/dev/disk1 · df -h",
  reviews: "acme/web · #142, #145",
  checks: "acme/web · #141 · 375 px",
  mentions: "#engineering · @alex",
  actions: "#engineering · acme/web#142",
  deploy: "acme-web · main · 39s",
  previewBuild: "acme-web · fix/login · 3/3",
} as const;

function PreviewResponse({ primary }: { readonly primary: boolean }) {
  const { t } = useTranslation();
  const show = useSet(showTaskPreview$);
  const { client } = useGet(developerGuide$);
  return (
    <Button
      variant={primary ? "default" : "neutral"}
      className="mt-4 h-auto min-h-9 w-full py-1.5 whitespace-normal"
      onClick={() => {
        show(true);
      }}
    >
      <Play aria-hidden />
      {t(
        ($) => {
          return $.onboarding.developer.preview;
        },
        {
          client: t(($) => {
            return $.onboarding.developer.clients[client];
          }),
        },
      )}
    </Button>
  );
}

export function TaskExamples({
  name,
  icon,
  app,
}: {
  readonly name: string;
  readonly icon: ReactNode;
  readonly app?: DeveloperApp;
}) {
  const { t } = useTranslation();

  const selected = useGet(selectedTask$);
  const select = useSet(selectTask$);
  const choose = useSet(chooseDeveloperTarget$);
  const preview = useGet(showingTaskPreview$);
  const demo = useGet(developerTarget$)?.kind === "demo";
  const options = taskExamples[app ?? "remote"];
  const active =
    options.find((key) => {
      return key === selected;
    }) ?? options[0];
  const prompt =
    active === "build" ||
    active === "disk" ||
    active === "checks" ||
    active === "actions" ||
    active === "previewBuild"
      ? t(
          ($) => {
            return $.onboarding.developer.questions[active];
          },
          { name },
        )
      : t(
          ($) => {
            return app
              ? $.onboarding.developer.prompts[app]
              : $.onboarding.developer.remotePrompt;
          },
          { name },
        );
  if (preview) {
    return (
      <ExampleResult
        name={name}
        icon={icon}
        app={app}
        active={active}
        prompt={prompt}
      />
    );
  }
  return (
    <>
      <div className="flex flex-wrap items-center gap-3">
        <span
          aria-hidden
          className="grid size-11 shrink-0 place-items-center rounded-xl bg-nested-fill"
        >
          {icon}
        </span>
        <h2 className="min-w-0 flex-1 text-lg font-medium wrap-anywhere">
          {name}
        </h2>
        {app ? (
          <Button
            variant="neutral"
            size="sm"
            onClick={() => {
              choose(null);
            }}
          >
            <ArrowLeftRight aria-hidden className="hidden min-[360px]:block" />
            {t(($) => {
              return $.onboarding.developer.changeApp;
            })}
          </Button>
        ) : (
          <SwitchDevice />
        )}
      </div>
      <Tabs value={active} onValueChange={select}>
        <TabsList
          className="h-auto w-full flex-wrap"
          aria-label={t(($) => {
            return $.onboarding.developer.copyPrompt;
          })}
        >
          {options.map((key) => {
            return (
              <TabsTrigger
                value={key}
                key={key}
                className="h-auto min-h-8 grow px-1 min-[360px]:px-2 sm:px-3"
              >
                {t(($) => {
                  return $.onboarding.developer.labels[key];
                })}
              </TabsTrigger>
            );
          })}
        </TabsList>
        <TabsContent
          value={active}
          className={surfaceVariants({
            className: "mt-4 min-w-0 p-5 sm:mt-6 sm:p-6",
          })}
        >
          <CopyExample
            primary={!demo}
            title={t(($) => {
              return $.chat.promptDocumentTitle;
            })}
            text={prompt}
            label={t(($) => {
              return $.onboarding.developer.copyPrompt;
            })}
          />
          <PreviewResponse primary={demo} />
        </TabsContent>
      </Tabs>
    </>
  );
}

function ExampleResult({
  name,
  icon,
  app,
  active,
  prompt,
}: {
  readonly name: string;
  readonly icon: ReactNode;
  readonly app?: DeveloperApp;
  readonly active: DeveloperTaskExample;
  readonly prompt: string;
}) {
  const { t } = useTranslation();
  const { client } = useGet(developerGuide$);

  return (
    <div
      className={surfaceVariants({
        className: "grid min-w-0 grid-cols-1 gap-4 p-5 sm:gap-5 sm:p-6",
      })}
    >
      <p className="ml-auto max-w-[94%] rounded-xl bg-nested-fill p-4 text-sm leading-6 wrap-anywhere sm:text-base">
        {prompt}
      </p>
      <div className="flex items-center gap-2 font-medium">
        <ClientMark client={client} className="size-6" />
        {t(($) => {
          return $.onboarding.developer.clients[client];
        })}
      </div>
      <p className="text-base leading-7 wrap-anywhere">
        {t(($) => {
          return $.onboarding.developer.answers[active];
        })}
      </p>
      <div className="flex min-w-0 items-center gap-3 rounded-xl bg-nested-fill p-4">
        <span aria-hidden className="shrink-0">
          {icon}
        </span>
        <div className="min-w-0 wrap-anywhere">
          <p className="text-sm font-medium">
            {t(($) => {
              return $.onboarding.developer.mcp;
            })}{" "}
            → {name}
          </p>
          <p className="mt-1 text-sm text-muted-foreground">
            {sources[active]}
          </p>
        </div>
      </div>
      <details className="group">
        <summary className="flex min-h-9 items-center justify-between gap-2 text-sm font-medium">
          {t(($) => {
            return $.onboarding.developer.source;
          })}
          <ChevronDown
            size={16}
            aria-hidden
            className="shrink-0 group-open:rotate-180"
          />
        </summary>
        <p className="mt-2 font-mono text-sm leading-6 wrap-anywhere" dir="ltr">
          {t(($) => {
            return $.onboarding.developer.clients[client];
          })}{" "}
          →{" "}
          {t(($) => {
            return $.onboarding.developer.mcp;
          })}{" "}
          → {app ? "connector_search" : "remote_list"} → {name} →{" "}
          {sources[active]}
        </p>
        <p className="mt-2 text-sm leading-6 text-muted-foreground">
          {t(($) => {
            return $.onboarding.developer.exampleHint;
          })}
        </p>
      </details>
    </div>
  );
}
