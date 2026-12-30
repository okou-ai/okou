import { useOAuthConsent } from "@clerk/react";
import {
  Button,
  CopyButton,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  surfaceVariants,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
} from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { useSet } from "ccstate-react";
import { ArrowUpRight, Terminal } from "lucide-react";
import { useTranslation } from "react-i18next";
import { ROUTES } from "../../signals/route-paths.ts";
import { detachedNavigateTo$ } from "../../signals/route.ts";
import { settingsIcon } from "../okou-page/components/settings/settings-icon-assets.ts";
import { McpIllustration } from "./mcp-illustration.tsx";

const examples = ["computer", "agents", "files", "apps"] as const;

export function McpExamples({
  request,
}: {
  readonly request: Parameters<typeof useOAuthConsent>[0];
}) {
  const { t } = useTranslation();
  const { data } = useOAuthConsent({ ...request, keepPreviousData: false });
  const app = data?.clientId === request.oauthClientId ? data : undefined;
  const client =
    app?.oauthApplicationName.trim() ||
    t(($) => {
      return $.auth.mcp.client;
    });
  // The Claude Code metadata document omits the logo. Match its exact ID,
  // never a self-reported display name or a localhost redirect.
  const logo =
    app?.oauthApplicationLogoUrl ||
    (app?.clientId === "https://claude.ai/oauth/claude-code-client-metadata"
      ? settingsIcon("anthropic").url
      : undefined);

  return (
    <aside className="min-w-0 min-[52rem]:col-start-1 min-[52rem]:row-start-2">
      <Tabs
        defaultValue="computer"
        className="@container flex min-w-0 flex-col"
      >
        <TabsList
          variant="plain"
          indicator
          className="inline-flex h-auto w-fit max-w-full flex-wrap justify-start gap-1 @max-xs:grid @max-xs:w-full @max-xs:grid-cols-2"
          aria-label={t(($) => {
            return $.auth.mcp.examples;
          })}
        >
          {examples.map((id) => {
            return (
              <TabsTrigger
                key={id}
                value={id}
                className="h-auto min-h-8 min-w-0 px-2.5 py-1 text-xs whitespace-normal @sm:px-3 @sm:text-sm"
              >
                {t(($) => {
                  return $.auth.mcp[id].tab;
                })}
              </TabsTrigger>
            );
          })}
        </TabsList>
        {examples.map((id) => {
          return (
            <TabsContent
              key={id}
              value={id}
              className="mt-7 flex min-w-0 flex-col gap-6 @sm:mt-8 @sm:gap-7"
            >
              <McpIllustration
                client={client}
                logo={logo}
                example={id}
                target={t(($) => {
                  return $.auth.mcp[id].target;
                })}
              />
              <div className="flex flex-col gap-1.5">
                <h1 className="text-2xl leading-[1.2] font-semibold tracking-[-0.02em] text-balance text-foreground @sm:text-[26px]">
                  {t(($) => {
                    return $.auth.mcp[id].title;
                  })}
                </h1>
                <p className="text-sm leading-relaxed text-muted-foreground @sm:text-[15px]">
                  {t(($) => {
                    return id === "apps"
                      ? $.auth.mcp.approveApp
                      : $.auth.mcp.approveComputer;
                  })}
                </p>
              </div>
              <ExamplePrompt
                client={client}
                logo={logo}
                prompt={t(($) => {
                  return $.auth.mcp[id].prompt;
                })}
              />
            </TabsContent>
          );
        })}
      </Tabs>
    </aside>
  );
}

function ExamplePrompt({
  client,
  logo,
  prompt,
}: {
  readonly client: string;
  readonly logo: string | undefined;
  readonly prompt: string;
}) {
  const { t } = useTranslation();
  return (
    <div
      className={surfaceVariants({
        className:
          "flex min-w-0 flex-col gap-3 rounded-2xl p-4 @sm:px-5 @sm:py-4",
      })}
    >
      <p className="text-sm leading-relaxed text-foreground select-text @sm:text-[15px]">
        {prompt}
      </p>
      <div className="flex items-center justify-between gap-3">
        <span className="inline-flex min-w-0 items-center gap-1.5 text-xs wrap-anywhere text-muted-foreground">
          <span
            aria-hidden="true"
            className="relative inline-grid size-3.5 shrink-0 place-items-center"
          >
            <Terminal className="size-3.5 text-muted-foreground" />
            {logo?.startsWith("https://") && (
              <img
                key={logo}
                src={logo}
                alt=""
                referrerPolicy="no-referrer"
                className="absolute inset-0 size-full bg-card object-contain"
                onError={(event) => {
                  event.currentTarget.hidden = true;
                }}
              />
            )}
          </span>
          {t(
            ($) => {
              return $.auth.mcp.paste;
            },
            { client },
          )}
        </span>
        <CopyButton
          text={prompt}
          onCopyFailed={() => {
            toast.error(
              t(($) => {
                return $.onboarding.sourcesFirst.skills.copyError;
              }),
            );
          }}
          render={({ ref, onClick, children }, { copied }) => {
            return (
              <Button
                ref={ref}
                showTooltip
                variant="quiet"
                size="icon-sm"
                aria-label={t(($) => {
                  return copied ? $.chat.actions.copied : $.chat.actions.copy;
                })}
                onClick={onClick}
                aria-live="polite"
              >
                {children}
              </Button>
            );
          }}
        />
      </div>
    </div>
  );
}

export function ContinueOnWeb() {
  const { t } = useTranslation();
  const navigate = useSet(detachedNavigateTo$);
  return (
    <Dialog>
      <DialogTrigger
        render={
          <Button
            variant="quiet"
            size="sm"
            className="h-auto min-h-8 max-w-full whitespace-normal text-muted-foreground hover:text-foreground min-[52rem]:-ml-2.5"
          />
        }
      >
        {t(($) => {
          return $.auth.mcp.web;
        })}
        <ArrowUpRight aria-hidden />
      </DialogTrigger>
      <DialogContent
        maxWidth="md"
        closeLabel={t(($) => {
          return $.actions.close;
        })}
      >
        <DialogHeader>
          <DialogTitle className="pr-7 max-sm:pl-7">
            {t(($) => {
              return $.auth.mcp.leaveTitle;
            })}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.auth.mcp.leaveDescription;
            })}
          </DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <DialogClose render={<Button variant="quiet" />}>
            {t(($) => {
              return $.auth.mcp.stay;
            })}
          </DialogClose>
          <Button
            onClick={() => {
              navigate(ROUTES.onboarding, {
                searchParams: new URLSearchParams({ flow: "developer" }),
                replace: true,
              });
            }}
          >
            {t(($) => {
              return $.auth.mcp.leave;
            })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
