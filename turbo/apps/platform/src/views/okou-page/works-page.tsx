import { WorksChannelCardContent } from "./components/works-channel-card-content.tsx";
import { EmailCard } from "./email-card.tsx";
import type { TeamsConnectStatus } from "@okouai/api-contracts/contracts/teams-connect";
import type { Command } from "ccstate";
import { ProviderCardMenu } from "./components/provider-card-menu.tsx";
import { ConnectedIndicator } from "./components/connected-indicator.tsx";
import {
  useLastResolved,
  useGet,
  useSet,
  useLastLoadable,
  type Loadable,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { AlertTriangle, Settings, Link2, RefreshCw } from "lucide-react";
import { surfaceVariants, Button, buttonVariants, cn } from "@okouai/ui";
import {
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
} from "@okouai/ui/components/ui/tooltip";
import { OFFICIAL_TELEGRAM_BOT_ID } from "@okouai/api-contracts/validators/integrations-telegram";
import type { TelegramBot } from "@okouai/api-contracts/contracts/integrations-telegram";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  Popover,
  PopoverClose,
  PopoverContent,
  PopoverItem,
  PopoverTrigger,
} from "@okouai/ui/components/ui/popover";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui/components/ui/dialog";
import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui/components/ui/select";
import { assistantName$, brandName$ } from "../../signals/branding.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import {
  slackOrgData$,
  disconnectSlackOrg$,
  uninstallSlackOrg$,
  showUninstallDialog$,
  setShowUninstallDialog$,
} from "../../signals/okou-page/slack.ts";
import {
  disconnectTeamsOrg$,
  teamsOrgData$,
  lastTeamsStatus$,
  showTeamsUninstallDialog$,
  setShowTeamsUninstallDialog$,
  uninstallTeamsOrg$,
} from "../../signals/okou-page/teams.ts";
import {
  connectGithubInstallation$,
  githubIntegrationData$,
} from "../../signals/okou-page/github.ts";
import {
  disconnectTelegramAccount$,
  telegramBots$,
} from "../../signals/okou-page/telegram.ts";
import { authorizeTelegramBot$ } from "../../signals/okou-page/telegram-authorization.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import { openFreshOAuth } from "../../lib/oauth-window.ts";
import { WechatCard } from "./wechat-card.tsx";
import { WhatsappCard } from "./whatsapp-card.tsx";
import { AgentPhoneCard } from "./agentphone-card.tsx";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { settingsIcon } from "./components/settings/settings-icon-assets.ts";
import { FeishuCard } from "./feishu-card.tsx";
import type { DiscordOrgStatus } from "@okouai/api-contracts/contracts/integrations-discord";
import { DiscordMark } from "./components/discord-mark.tsx";
import {
  discordDescription,
  DiscordAuthorizationActions,
  DiscordAuthorizationError,
} from "./discord-authorization-actions.tsx";
import {
  discordOrgData$,
  disconnectDiscordOrg$,
  selectDiscordDmBinding$,
  startDiscordAuthorization$,
} from "../../signals/okou-page/discord.ts";
import { useTranslation } from "react-i18next";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { ChannelAppDownloads } from "./channel-app-downloads.tsx";

const slackIcon = settingsIcon("slack");
const teamsIcon = settingsIcon("teams");
const githubIcon = settingsIcon("github");
const telegramIcon = settingsIcon("telegram");

type ProviderCardActionsProps = {
  isConnected: boolean;
  independentIdentity?: boolean;
  isInstalled: boolean;
  isAdmin: boolean;
  installUrl: string | null | undefined;
  connectUrl: string | null | undefined;
  connectedDetail?: string | null;
  connectedTestId: string;
  installTestId: string;
  connectTestId?: string;
  installLabel: string;
  moreOptionsLabel: string;
  disconnectLabel: string;
  uninstallLabel: string;
  onDisconnect: () => void;
  onUninstall: () => void;
  disconnecting: boolean;
};

function ProviderCardActions({
  isConnected,
  independentIdentity = false,
  isInstalled,
  isAdmin,
  installUrl,
  connectUrl,
  connectedDetail,
  connectedTestId,
  installTestId,
  connectTestId,
  installLabel,
  moreOptionsLabel,
  disconnectLabel,
  uninstallLabel,
  onDisconnect,
  onUninstall,
  disconnecting,
}: ProviderCardActionsProps) {
  const { t } = useTranslation();
  const needsInstallation = !isInstalled && isAdmin && !!installUrl;
  const connectionUrl = needsInstallation
    ? installUrl
    : isInstalled || independentIdentity
      ? connectUrl
      : null;
  return (
    <>
      {isConnected ? (
        <ConnectedIndicator
          variant="text"
          wrap
          testId={connectedTestId}
          connectedDetail={connectedDetail}
        />
      ) : null}
      {!isConnected && connectionUrl ? (
        <Button
          showTooltip
          data-testid={needsInstallation ? installTestId : connectTestId}
          variant="quiet"
          size="icon-xs"
          className="shrink-0 rounded-md border border-border/60"
          aria-label={t(($) => {
            return $.works.actions.connect;
          })}
          onClick={() => {
            return openFreshOAuth(connectionUrl);
          }}
        >
          <Link2 aria-hidden="true" />
        </Button>
      ) : null}
      {isConnected && (
        <ProviderCardMenu
          moreOptionsLabel={moreOptionsLabel}
          disconnectLabel={disconnectLabel}
          uninstallLabel={uninstallLabel}
          disconnecting={disconnecting}
          onDisconnect={onDisconnect}
          onUninstall={isAdmin && isInstalled ? onUninstall : undefined}
        >
          {independentIdentity && connectUrl ? (
            <PopoverClose
              render={<PopoverItem />}
              disabled={disconnecting}
              onClick={() => {
                openFreshOAuth(connectUrl);
              }}
            >
              {t(($) => {
                return $.connectors.card.updatePermissions;
              })}
            </PopoverClose>
          ) : null}
          {needsInstallation && installUrl ? (
            <button
              type="button"
              data-testid={installTestId}
              className="flex w-full items-center gap-2 rounded-md px-3 py-2 text-left text-sm transition-colors hover:bg-state-hover hover:text-accent-foreground"
              onClick={() => {
                return openFreshOAuth(installUrl);
              }}
            >
              {installLabel}
            </button>
          ) : null}
        </ProviderCardMenu>
      )}
    </>
  );
}

function PermissionWarning({
  reinstallUrl,
  message,
}: {
  reinstallUrl: string | null | undefined;
  message: string;
}) {
  const { t } = useTranslation();
  if (!reinstallUrl) {
    return null;
  }

  return (
    <div className="flex flex-col gap-2 border-t border-border/50 px-4 py-3">
      <div className="flex items-start gap-2">
        <AlertTriangle size={16} className="shrink-0 text-amber-500" />
        <span className="min-w-0 flex-1 text-xs text-amber-600 dark:text-amber-400">
          {message}
        </span>
      </div>
      <Button
        showTooltip
        variant="quiet"
        size="icon-xs"
        className="shrink-0 self-end"
        aria-label={t(($) => {
          return $.works.actions.updatePermissions;
        })}
        onClick={() => {
          return openFreshOAuth(reinstallUrl);
        }}
      >
        <RefreshCw aria-hidden="true" />
      </Button>
    </div>
  );
}

function UninstallConfirmDialog({
  open,
  setOpen,
  uninstall$,
  title,
  description,
}: {
  open: boolean;
  setOpen: (open: boolean) => void;
  uninstall$: Command<Promise<unknown>, [AbortSignal]>;
  title: string;
  description: string;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const [uninstallLoadable, uninstall] = useLoadableSet(uninstall$);
  const uninstalling = uninstallLoadable.state === "loading";
  return (
    <Dialog
      open={open}
      onOpenChange={(v) => {
        if (!uninstalling) {
          setOpen(v);
        }
      }}
    >
      <DialogContent>
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
          <DialogDescription>{description}</DialogDescription>
        </DialogHeader>
        <DialogFooter>
          <Button
            variant="outline"
            disabled={uninstalling}
            onClick={() => {
              return setOpen(false);
            }}
          >
            {t(($) => {
              return $.works.actions.cancel;
            })}
          </Button>
          <Button
            variant="destructive"
            disabled={uninstalling}
            onClick={() => {
              detach(uninstall(pageSignal), Reason.DomCallback);
            }}
          >
            {uninstalling
              ? t(($) => {
                  return $.works.actions.uninstalling;
                })
              : t(($) => {
                  return $.works.actions.uninstall;
                })}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

type SlackCardProps = { displayName: string };

function SlackCard({ displayName }: SlackCardProps) {
  const { t } = useTranslation();
  // useLastLoadable keeps the prior resolved value during the polling refetch
  // so the card text doesn't flicker back to defaults on every poll cycle.
  const slackDataLoadable = useLastLoadable(slackOrgData$);
  const slackData =
    slackDataLoadable.state === "hasData" ? slackDataLoadable.data : null;
  const [disconnectLoadable, disconnect] = useLoadableSet(disconnectSlackOrg$);
  const disconnecting = disconnectLoadable.state === "loading";
  const pageSignal = useGet(pageSignal$);

  const showUninstallDialog = useGet(showUninstallDialog$);
  const setShowUninstallDialog = useSet(setShowUninstallDialog$);

  const isConnected = slackData?.isConnected ?? false;
  const isInstalled = slackData?.isInstalled ?? isConnected;
  const isAdmin = slackData?.isAdmin ?? false;
  const scopeMismatch = slackData?.scopeMismatch === true;
  const reinstallUrl = slackData?.reinstallUrl;

  return (
    <>
      <div
        data-slot="integration-card"
        className={surfaceVariants({ className: "flex min-w-0 flex-col" })}
      >
        <WorksChannelCardContent
          loading={slackDataLoadable.state === "loading"}
          actionsPlacement={isConnected ? "footer" : "header"}
          icon={<ConnectorIcon icon={slackIcon} size={20} />}
          title={t(($) => {
            return $.works.slack.title;
          })}
          description={
            !isInstalled && !isAdmin
              ? t(($) => {
                  return $.works.slack.adminInstall;
                })
              : t(($) => {
                  return $.works.channelExamples.slack;
                })
          }
          actions={
            <>
              <ProviderCardActions
                isConnected={isConnected}
                isInstalled={isInstalled}
                isAdmin={isAdmin}
                installUrl={slackData?.installUrl}
                connectUrl={slackData?.connectUrl}
                connectedDetail={slackData?.workspaceName}
                connectedTestId="slack-connected-indicator"
                installTestId="slack-install-button"
                installLabel={t(($) => {
                  return $.works.slack.install;
                })}
                moreOptionsLabel={t(($) => {
                  return $.works.actions.moreOptions;
                })}
                disconnectLabel={t(($) => {
                  return $.works.actions.disconnect;
                })}
                uninstallLabel={t(($) => {
                  return $.works.actions.uninstall;
                })}
                disconnecting={disconnecting}
                onDisconnect={() => {
                  return detach(disconnect(pageSignal), Reason.DomCallback);
                }}
                onUninstall={() => {
                  return setShowUninstallDialog(true);
                }}
              />
            </>
          }
        />

        <PermissionWarning
          reinstallUrl={scopeMismatch && isAdmin ? reinstallUrl : null}
          message={t(($) => {
            return $.works.slack.permissionsUpdated;
          })}
        />
      </div>

      <UninstallConfirmDialog
        open={showUninstallDialog}
        setOpen={setShowUninstallDialog}
        uninstall$={uninstallSlackOrg$}
        title={t(($) => {
          return $.works.slack.uninstallTitle;
        })}
        description={t(
          ($) => {
            return $.works.slack.uninstallDescription;
          },
          { displayName },
        )}
      />
    </>
  );
}

function DiscordDmSelection({
  data,
  saving,
  onSelect,
}: {
  data: DiscordOrgStatus;
  saving: boolean;
  onSelect: (connectionId: string) => void;
}) {
  const { t } = useTranslation();
  const items = data.dmBindings.map((binding) => {
    return {
      value: binding.connectionId,
      label: binding.workspaceName,
    };
  });
  return (
    <div className="flex flex-col gap-2 border-t border-border p-4">
      <label
        htmlFor="discord-workspace"
        className="text-sm font-medium text-foreground"
      >
        {t(($) => {
          return $.works.discord.defaultWorkspace;
        })}
      </label>
      <Select
        items={items}
        value={data.dmSelectionConnectionId}
        disabled={saving}
        onValueChange={(connectionId, details) => {
          if (
            connectionId === null ||
            !items.some((item) => {
              return item.value === connectionId;
            })
          ) {
            details.cancel();
            return;
          }
          if (connectionId !== data.dmSelectionConnectionId) {
            onSelect(connectionId);
          }
        }}
      >
        <SelectTrigger id="discord-workspace" variant="neutral">
          <SelectValue
            placeholder={t(($) => {
              return $.works.discord.chooseWorkspace;
            })}
          />
        </SelectTrigger>
        <SelectContent>
          {items.map((item) => {
            return (
              <SelectItem key={item.value} value={item.value}>
                {item.label}
              </SelectItem>
            );
          })}
        </SelectContent>
      </Select>
    </div>
  );
}

function DiscordCardDescription({ data }: { data: DiscordOrgStatus | null }) {
  const { t } = useTranslation();
  return (
    <p>
      {data
        ? discordDescription(data)
        : t(($) => {
            return $.works.discord.description;
          })}
    </p>
  );
}

function DiscordCard() {
  const { t } = useTranslation();
  const title = t(($) => {
    return $.works.discord.title;
  });
  const status = useLastLoadable(discordOrgData$);
  const [disconnectState, disconnect] = useLoadableSet(disconnectDiscordOrg$);
  const [installation, install] = useLoadableSet(startDiscordAuthorization$);
  const [selectionState, selectBinding] = useLoadableSet(
    selectDiscordDmBinding$,
  );
  const pageSignal = useGet(pageSignal$);
  const data = status.state === "hasData" ? status.data : null;

  const cardActions = (
    <ProviderCardMenu
      moreOptionsLabel={t(($) => {
        return $.works.actions.moreOptions;
      })}
      disconnectLabel={t(($) => {
        return $.works.discord.disconnect;
      })}
      disconnecting={disconnectState.state === "loading"}
      disabled={installation.state === "loading"}
      onDisconnect={() => {
        detach(disconnect(pageSignal), Reason.DomCallback);
      }}
    >
      {data?.isAvailable ? (
        <button
          type="button"
          disabled={
            disconnectState.state === "loading" ||
            installation.state === "loading"
          }
          className="flex w-full items-center gap-2 rounded-md px-3 py-2 text-sm text-left hover:bg-state-hover hover:text-accent-foreground transition-colors disabled:opacity-50 disabled:pointer-events-none"
          onClick={() => {
            detach(
              install({ flow: "install" }, pageSignal),
              Reason.DomCallback,
            );
          }}
        >
          {t(($) => {
            return $.works.discord.addNewServer;
          })}
        </button>
      ) : null}
    </ProviderCardMenu>
  );

  return (
    <>
      <section
        data-slot="integration-card"
        aria-label={title}
        className={surfaceVariants({ className: "flex min-w-0 flex-col" })}
      >
        <WorksChannelCardContent
          loading={status.state === "loading"}
          actionsPlacement={data?.isConnected ? "footer" : "header"}
          showDescription={!data?.isConnected || !data.isAvailable}
          icon={<DiscordMark size={20} />}
          title={title}
          description={<DiscordCardDescription data={data} />}
          actions={
            <>
              <DiscordAuthorizationActions
                data={data}
                disabled={disconnectState.state === "loading"}
              />
              {data?.isConnected ? (
                <>
                  <ConnectedIndicator
                    variant="text"
                    wrap
                    testId="discord-connected-indicator"
                  />
                  {cardActions}
                </>
              ) : null}
            </>
          }
        />
        {installation.state === "hasError" && (
          <DiscordAuthorizationError error={installation.error} />
        )}
        {data?.isConnected && data.dmBindings.length > 1 ? (
          <DiscordDmSelection
            data={data}
            saving={selectionState.state === "loading"}
            onSelect={(connectionId) => {
              detach(
                selectBinding(connectionId, pageSignal),
                Reason.DomCallback,
              );
            }}
          />
        ) : null}
      </section>
    </>
  );
}

function teamsCardConnection(data: TeamsConnectStatus | null) {
  if (!data) {
    return {
      isConnected: false,
      isInstalled: false,
      isAdmin: false,
      connectedDetail: null,
      installUrl: null,
      connectUrl: null,
    };
  }
  const isConnected = data.isConnected;
  const isInstalled = data.isInstalled;
  const isAdmin = data.isAdmin;
  const connectedDetail =
    data.linkedAccounts[0]?.displayName ?? data.tenantName;
  return {
    isConnected,
    isInstalled,
    isAdmin,
    connectedDetail,
    installUrl: data.installUrl,
    connectUrl: data.connectUrl,
  };
}

function TeamsCard({ displayName }: { displayName: string }) {
  const { t } = useTranslation();
  const brandName = useGet(brandName$);
  // Keep the settled status visible while realtime refreshes are in flight so
  // a connected card does not collapse into its loading layout and back.
  const teamsDataLoadable = useLastLoadable(teamsOrgData$);
  const snapshot = useGet(lastTeamsStatus$);
  const teamsData =
    teamsDataLoadable.state === "hasData"
      ? teamsDataLoadable.data
      : teamsDataLoadable.state === "loading"
        ? snapshot
        : null;
  const [disconnectLoadable, disconnect] = useLoadableSet(disconnectTeamsOrg$);
  const disconnecting = disconnectLoadable.state === "loading";
  const pageSignal = useGet(pageSignal$);

  const showUninstallDialog = useGet(showTeamsUninstallDialog$);
  const setShowUninstallDialog = useSet(setShowTeamsUninstallDialog$);

  const connection = teamsCardConnection(teamsData);
  const { isConnected, isInstalled, isAdmin, connectedDetail } = connection;
  const permissionMismatch = teamsData?.permissionMismatch === true;
  const description = teamsData
    ? t(($) => {
        return $.works.channelExamples.teams;
      })
    : t(($) => {
        return $.connectors.providerConnect.teams.statusFailed;
      });

  const cardActions = (
    <ProviderCardActions
      independentIdentity
      isConnected={isConnected}
      isInstalled={isInstalled}
      isAdmin={isAdmin}
      installUrl={connection.installUrl}
      connectUrl={connection.connectUrl}
      connectedDetail={connectedDetail}
      connectedTestId="teams-connected-indicator"
      installTestId="teams-install-button"
      connectTestId="teams-connect-button"
      installLabel={t(($) => {
        return $.works.teams.install;
      })}
      moreOptionsLabel={t(($) => {
        return $.works.teams.moreOptions;
      })}
      disconnectLabel={t(($) => {
        return $.works.teams.disconnect;
      })}
      uninstallLabel={t(($) => {
        return $.works.teams.uninstall;
      })}
      disconnecting={disconnecting}
      onDisconnect={() => {
        return detach(disconnect(pageSignal), Reason.DomCallback);
      }}
      onUninstall={() => {
        return setShowUninstallDialog(true);
      }}
    />
  );

  return (
    <>
      <div
        data-slot="integration-card"
        className={surfaceVariants({ className: "flex min-w-0 flex-col" })}
      >
        <WorksChannelCardContent
          loading={teamsDataLoadable.state === "loading" && !teamsData}
          actionsPlacement={isConnected ? "footer" : "header"}
          icon={<ConnectorIcon icon={teamsIcon} size={20} />}
          title={t(($) => {
            return $.works.teams.title;
          })}
          description={description}
          actions={cardActions}
        />

        <PermissionWarning
          reinstallUrl={
            isAdmin && permissionMismatch
              ? INTEGRATION_SETTINGS_PATHS.teams
              : null
          }
          message={t(($) => {
            return $.works.teams.permissionsUpdated;
          })}
        />
      </div>

      <UninstallConfirmDialog
        open={showUninstallDialog}
        setOpen={setShowUninstallDialog}
        uninstall$={uninstallTeamsOrg$}
        title={t(($) => {
          return $.works.teams.uninstallTitle;
        })}
        description={t(
          ($) => {
            return $.works.teams.uninstallDescription;
          },
          { brandName, displayName },
        )}
      />
    </>
  );
}

function githubAccountLabel(username: string | null | undefined) {
  const name = username?.trim();
  if (!name) {
    return null;
  }
  return name.startsWith("@") ? name : `@${name}`;
}

function GithubCard() {
  const { t } = useTranslation();
  const githubDataLoadable = useLastLoadable(githubIntegrationData$);
  const githubData =
    githubDataLoadable.state === "hasData" ? githubDataLoadable.data : null;
  const [connectLoadable, connect] = useLoadableSet(connectGithubInstallation$);
  const pageSignal = useGet(pageSignal$);
  const connecting = connectLoadable.state === "loading";
  const connectedDetail = githubAccountLabel(
    githubData?.connectedGithubUsername,
  );
  const adminInstallRequired =
    githubData !== null && !githubData.isInstalled && !githubData.installUrl;

  return (
    <div
      data-slot="integration-card"
      data-testid="github-integration-card"
      className={surfaceVariants({ className: "flex min-w-0 flex-col" })}
    >
      <WorksChannelCardContent
        loading={githubDataLoadable.state === "loading"}
        actionsPlacement={githubData?.isConnected ? "footer" : "header"}
        showDescription={!githubData?.isConnected || adminInstallRequired}
        icon={<ConnectorIcon icon={githubIcon} size={20} />}
        title={t(($) => {
          return $.works.github.title;
        })}
        description={
          adminInstallRequired
            ? t(($) => {
                return $.works.github.adminInstall;
              })
            : t(($) => {
                return $.works.channelExamples.github;
              })
        }
        actions={
          <>
            {githubData?.isConnected ? (
              <ConnectedIndicator
                variant="text"
                wrap
                testId="github-connected-indicator"
                connectedDetail={connectedDetail}
              />
            ) : null}
            {githubData && !githubData.isInstalled && githubData.installUrl ? (
              <TooltipProvider>
                <Tooltip>
                  <TooltipTrigger
                    render={
                      <a
                        data-testid="github-install-button"
                        href={githubData.installUrl}
                        target="_blank"
                        rel="noreferrer"
                        aria-label={t(($) => {
                          return $.works.actions.connect;
                        })}
                        className={cn(
                          buttonVariants({ variant: "quiet", size: "icon-xs" }),
                          "shrink-0 rounded-md border border-border/60",
                        )}
                      >
                        <Link2 size={16} aria-hidden="true" />
                      </a>
                    }
                  />
                  <TooltipContent>
                    {t(($) => {
                      return $.works.actions.connect;
                    })}
                  </TooltipContent>
                </Tooltip>
              </TooltipProvider>
            ) : null}
            {githubData?.isInstalled && !githubData.isConnected ? (
              <Button
                showTooltip
                data-testid="github-connect-button"
                type="button"
                variant="quiet"
                size="icon-xs"
                className="shrink-0 rounded-md border border-border/60"
                aria-label={t(($) => {
                  return $.works.actions.connect;
                })}
                disabled={connecting}
                onClick={() => {
                  return detach(
                    connect(githubData.connectUrl, pageSignal),
                    Reason.DomCallback,
                  );
                }}
              >
                <Link2 aria-hidden="true" />
              </Button>
            ) : null}
          </>
        }
      />
    </div>
  );
}

function TelegramConnectionFeedback({
  connected,
  connection,
}: {
  connected: boolean;
  connection: Loadable<unknown> | { state: "idle" };
}) {
  const { t } = useTranslation();
  if (
    connected ||
    !(
      connection.state === "hasError" ||
      (connection.state === "hasData" && !connection.data)
    )
  ) {
    return null;
  }
  return (
    <p role="status" className="px-4 pb-2 text-sm text-muted-foreground">
      {t(($) => {
        return $.connectors.providerConnect.telegram.interrupted;
      })}
    </p>
  );
}

function telegramConnectedDetail(bot: TelegramBot | undefined) {
  const connectedUser = bot?.connectedUser;
  const username = connectedUser?.telegramUsername?.trim().replace(/^@+/, "");
  return username
    ? `@${username}`
    : connectedUser?.telegramDisplayName?.trim() ||
        connectedUser?.telegramUserId;
}

function TelegramCard() {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  // Keep the settled bot list visible while realtime refreshes are in flight
  // so a connected card does not collapse into its setup layout and back.
  const botsLoadable = useLastLoadable(telegramBots$);
  const bot =
    botsLoadable.state === "hasData"
      ? botsLoadable.data.find((entry) => {
          return entry.id === OFFICIAL_TELEGRAM_BOT_ID;
        })
      : undefined;
  const [connectLoadable, connect] = useLoadableSet(authorizeTelegramBot$);
  const [disconnectLoadable, disconnect] = useLoadableSet(
    disconnectTelegramAccount$,
  );
  const connecting = connectLoadable.state === "loading";
  const disconnecting = disconnectLoadable.state === "loading";
  const configured = bot && bot.official?.configured !== false;
  const connectedDetail = telegramConnectedDetail(bot);

  return (
    <div
      data-slot="integration-card"
      className={surfaceVariants({ className: "flex min-w-0 flex-col" })}
    >
      <WorksChannelCardContent
        loading={botsLoadable.state === "loading"}
        actionsPlacement={bot?.isConnected ? "footer" : "header"}
        showDescription={!bot?.isConnected || !configured}
        icon={<ConnectorIcon icon={telegramIcon} size={20} />}
        title={t(($) => {
          return $.works.telegram.title;
        })}
        description={
          botsLoadable.state === "hasError"
            ? t(($) => {
                return $.connectors.providerSettings.telegram.loadError;
              })
            : !configured
              ? t(($) => {
                  return $.connectors.providerSettings.telegram.officialMissing;
                })
              : t(($) => {
                  return $.works.channelExamples.telegram;
                })
        }
        actions={
          <>
            {bot?.isConnected ? (
              <>
                <ConnectedIndicator
                  variant="text"
                  wrap
                  testId="telegram-connected-indicator"
                  connectedDetail={connectedDetail}
                />
                <Popover>
                  <PopoverTrigger
                    render={
                      <Button
                        showTooltip
                        type="button"
                        variant="quiet"
                        size="icon-xs"
                        className="shrink-0"
                        aria-label={t(($) => {
                          return $.works.actions.moreOptions;
                        })}
                      >
                        <Settings />
                      </Button>
                    }
                  />
                  <PopoverContent
                    align="end"
                    className="flex w-40 flex-col gap-0.5 p-2"
                  >
                    <button
                      type="button"
                      disabled={disconnecting}
                      className="flex w-full items-center gap-2 rounded-md px-3 py-2 text-left text-sm transition-colors hover:bg-state-hover hover:text-accent-foreground disabled:pointer-events-none disabled:opacity-50"
                      onClick={() => {
                        detach(
                          disconnect(OFFICIAL_TELEGRAM_BOT_ID, pageSignal),
                          Reason.DomCallback,
                        );
                      }}
                    >
                      {disconnecting
                        ? t(($) => {
                            return $.works.actions.disconnecting;
                          })
                        : t(($) => {
                            return $.works.actions.disconnect;
                          })}
                    </button>
                  </PopoverContent>
                </Popover>
              </>
            ) : (
              <Button
                showTooltip
                data-testid="telegram-connect-button"
                variant="quiet"
                size="icon-xs"
                className="shrink-0 rounded-md border border-border/60"
                aria-label={t(($) => {
                  return $.works.actions.connect;
                })}
                disabled={!configured || connecting}
                onClick={() => {
                  detach(
                    connect(OFFICIAL_TELEGRAM_BOT_ID, "works", pageSignal),
                    Reason.DomCallback,
                  );
                }}
              >
                <Link2 aria-hidden="true" />
              </Button>
            )}
          </>
        }
      />
      <TelegramConnectionFeedback
        connected={bot?.isConnected === true}
        connection={connectLoadable}
      />
    </div>
  );
}

function ChannelCards({ className }: { readonly className: string }) {
  const assistantName = useGet(assistantName$);
  // Owner-scoped cards remount per account so retained statuses never carry
  // over to a newly selected organization or user.
  const owner = useGet(authenticatedSessionKey$) ?? "";
  const features = useLastResolved(featureSwitches$);
  const larkEnabled = features?.[FeatureSwitchKey.LarkIntegration] ?? false;

  // Reserve two-line setup space before the first statuses arrive.
  return (
    <div
      className={cn(
        "grid auto-rows-[minmax(7rem,auto)] grid-cols-1 gap-3",
        className,
      )}
    >
      <SlackCard displayName={assistantName} />
      <TeamsCard key={`teams:${owner}`} displayName={assistantName} />
      <DiscordCard />
      <GithubCard />
      {features?.[FeatureSwitchKey.FeishuIntegration] ? <FeishuCard /> : null}
      {larkEnabled ? <FeishuCard platform="lark" /> : null}
      <TelegramCard key={`telegram:${owner}`} />
      <AgentPhoneCard />
      <EmailCard />
      <WhatsappCard />
      {features?.[FeatureSwitchKey.WechatIntegration] ? <WechatCard /> : null}
    </div>
  );
}

/** The channels inside Settings, whose dialog supplies title and scrolling. */
export function ChannelsSection() {
  const { t } = useTranslation();
  return (
    <div className="@container">
      <ChannelAppDownloads />
      <h3 className="mb-3 mt-5 border-t border-border pt-5 text-sm font-medium">
        {t(($) => {
          return $.works.apps.otherChannels;
        })}
      </h3>
      <ChannelCards className="@xl:grid-cols-2 @3xl:grid-cols-3" />
    </div>
  );
}

export function WorksPage() {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);

  return (
    <div className="flex flex-1 flex-col min-h-0">
      <header className="hidden md:block shrink-0 bg-transparent px-4 sm:px-6 pt-10 pb-3 mac-window:[app-region:drag] mac-control:[app-region:no-drag]">
        <div className="mx-auto max-w-[900px]">
          <h1 className="hidden md:block text-lg font-semibold tracking-tight text-foreground">
            {t(
              ($) => {
                return $.works.header.title;
              },
              { displayName: assistantName },
            )}
          </h1>
          <p className="hidden md:block mt-0.5 text-sm text-muted-foreground">
            {t(
              ($) => {
                return $.works.apps.description;
              },
              { displayName: assistantName },
            )}
          </p>
        </div>
      </header>

      <main className="flex min-h-0 flex-1 flex-col">
        <PageScrollArea className="px-4 pt-3 pb-safe-or-8 sm:px-6">
          <div className="mx-auto mb-5 max-w-[900px]">
            <ChannelAppDownloads />
          </div>
          <h2 className="mx-auto mb-3 max-w-[900px] border-t border-border pt-5 text-sm font-medium">
            {t(($) => {
              return $.works.apps.otherChannels;
            })}
          </h2>
          <ChannelCards className="mx-auto max-w-[900px] sm:grid-cols-2 lg:grid-cols-3" />
        </PageScrollArea>
      </main>
    </div>
  );
}
