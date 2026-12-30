import { useOAuthConsent } from "@clerk/react";
import {
  Button,
  cn,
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
import { ArrowUpRight } from "lucide-react";
import { useTranslation } from "react-i18next";
import { ROUTES } from "../../signals/route-paths.ts";
import { detachedNavigateTo$ } from "../../signals/route.ts";
import { settingsIcon } from "../okou-page/components/settings/settings-icon-assets.ts";
import { McpIllustration } from "./mcp-illustration.tsx";

const CLAUDE_CODE_CLIENT_ID =
  "https://claude.ai/oauth/claude-code-client-metadata";

const examples = ["computer", "agents", "files", "apps"] as const;

/**
 * The Claude Code metadata document omits the logo. Match its exact ID,
 * never a self-reported display name or a localhost redirect.
 */
export function fallbackMcpClientLogo(
  clientId: string | null | undefined,
): string | undefined {
  return clientId === CLAUDE_CODE_CLIENT_ID
    ? settingsIcon("anthropic").url
    : undefined;
}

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
  const logo =
    app?.oauthApplicationLogoUrl || fallbackMcpClientLogo(app?.clientId);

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
                className="h-auto min-h-8 min-w-0 px-2.5 py-1 text-sm font-normal whitespace-normal @sm:px-3"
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
              className="mt-5 flex min-w-0 flex-col gap-4"
            >
              <McpIllustration
                client={client}
                logo={logo}
                example={id}
                target={t(($) => {
                  return $.auth.mcp[id].target;
                })}
              />
              <h1 className="text-2xl leading-tight font-semibold tracking-tight text-balance text-foreground">
                {t(($) => {
                  return $.auth.mcp[id].title;
                })}
              </h1>
              <ExamplePrompt
                client={client}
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
  prompt,
}: {
  readonly client: string;
  readonly prompt: string;
}) {
  const { t } = useTranslation();
  return (
    <div
      className={cn(
        surfaceVariants(),
        "flex min-w-0 flex-col gap-2.5 rounded-2xl p-4",
      )}
    >
      <p className="text-sm leading-relaxed font-normal text-foreground select-text">
        {prompt}
      </p>
      <div className="flex items-center justify-between gap-3">
        <span className="text-sm leading-normal font-normal wrap-anywhere text-muted-foreground">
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
            className="h-auto min-h-8 max-w-full text-sm font-normal whitespace-normal text-muted-foreground hover:text-foreground min-[52rem]:-ml-2.5"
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
