import type { GetStartedQuestKey } from "@okouai/api-contracts/contracts/get-started";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { INTEGRATION_SETTINGS_PATHS } from "@okouai/core/integration-routes";
import type { ReactNode } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  buttonVariants,
  cn,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import { assistantName$ } from "../../signals/branding.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import {
  getStartedQuests$,
  questIntroKey$,
  questIntroLastKey$,
  closeQuestIntro$,
  startQuestWorkflow$,
} from "../../signals/okou-page/get-started.ts";
import type { PlatformConnectorCatalogConnectItem } from "../../signals/connector-domain.ts";
import {
  selectedBuiltinConnectorCatalogItem$,
  selectedBuiltinConnectorSlug$,
  setSelectedBuiltinConnectorSlug$,
} from "../../signals/okou-page/settings/connectors.ts";
import { defaultBuiltinConnectorAccountOptions } from "../../signals/okou-page/settings/connector-account-dialogs.ts";
import { slackOrgData$ } from "../../signals/okou-page/slack.ts";
import { ConnectModal } from "./components/settings/add-connection-dialog.tsx";
import { QuestConnectorPicker } from "./get-started-connector-picker.tsx";
import { QuestWorkflowPicker } from "./get-started-workflow-picker.tsx";
import { openFreshOAuth } from "../../lib/oauth-window.ts";
import {
  QuestFigure,
  QuestRewardBadge,
  QuestSplitLayout,
} from "./get-started-quest-shell.tsx";

/**
 * The quests that explain themselves before they hand the user off.
 *
 * A quest earns a dialog only when it carries something its row cannot: what a
 * connector may read and how to take it back, that Slack turns a personal
 * account into an organization one, and which workflows an invited teammate
 * inherits. `checkin` confirms afterwards, so it is not introduced here.
 */
const INTRODUCED_QUESTS = Object.freeze([
  "connector",
  "slack",
  "imessage",
  "workflow",
  "invite",
] as const);
type IntroducedQuestKey = (typeof INTRODUCED_QUESTS)[number];

function isIntroduced(key: GetStartedQuestKey): key is IntroducedQuestKey {
  return INTRODUCED_QUESTS.some((candidate) => {
    return candidate === key;
  });
}

export function questHasIntro(key: GetStartedQuestKey): boolean {
  return isIntroduced(key);
}

/**
 * The sentence under the figure, for the quests where the reason to do it is
 * about the reader rather than about the feature. It is prose, not a list of
 * properties: what changes for them once the step is done.
 */
function IntroNote({ children }: { children: ReactNode }) {
  return (
    <p className="text-sm leading-relaxed text-muted-foreground">{children}</p>
  );
}

/**
 * The shape every quest intro takes: what it is worth, a drawing of it, the
 * detail the row could not hold, and one way forward that is not a dead end.
 */
function IntroLayout({
  title,
  description,
  reward,
  figure,
  secondaryLabel,
  onSecondary,
  confirm,
  confirmIsEscape = false,
  children,
}: {
  title: string;
  description: string;
  /** What the step pays, when the quest carries a reward. */
  reward?: number;
  figure?: ReactNode;
  secondaryLabel: string;
  onSecondary: () => void;
  confirm: ReactNode;
  /**
   * Whether confirm is the way *out* of the step rather than the way through
   * it. A step whose real action lives in its own body has no primary to give,
   * and dressing its escape hatch as one makes the loudest control on the
   * screen the one that leaves.
   */
  confirmIsEscape?: boolean;
  /** Only the quests that hand something over draw a body under the figure. */
  children?: ReactNode;
}) {
  const body = (
    <>
      <DialogHeader>
        {/* The close button is absolutely placed at the top right, so a title
            long enough to wrap runs underneath it without this inset. */}
        <DialogTitle className="pr-7">{title}</DialogTitle>
        <DialogDescription>{description}</DialogDescription>
      </DialogHeader>
      {/* The title is the argument and the price is a fact about it, so it
          sits directly under both. */}
      {reward !== undefined && reward > 0 && (
        <QuestRewardBadge amount={reward} />
      )}
      {children}
      {/* `sm:items-center` so a link and a button on the same row share a
          baseline: the link has no control height of its own, and a stretched
          text link draws its hover underline at the bottom of a 36px box. */}
      <DialogFooter className="mt-auto sm:items-center">
        {confirmIsEscape ? (
          <>
            {/* First in DOM order so it is first in the tab ring and, on the
                narrow `flex-col-reverse` footer, ends up under the button
                that is now the only one carrying a fill. */}
            {confirm}
            <Button type="button" variant="outline" onClick={onSecondary}>
              {secondaryLabel}
            </Button>
          </>
        ) : (
          <>
            <Button type="button" variant="outline" onClick={onSecondary}>
              {secondaryLabel}
            </Button>
            {confirm}
          </>
        )}
      </DialogFooter>
    </>
  );

  /*
   * A step whose body is already structured -- the connector catalog -- keeps
   * the plain padded shell. Only a step whose argument is otherwise just prose
   * earns the drawing, and then the dialog becomes two panels.
   */
  if (figure === undefined) {
    return body;
  }

  return <QuestSplitLayout figure={figure}>{body}</QuestSplitLayout>;
}

interface IntroProps {
  readonly onClose: () => void;
  /** What this step pays, read off the quest the panel already loaded. */
  readonly reward?: number;
}

function IntroLink({
  pathname,
  onClose,
  children,
}: {
  readonly onClose: () => void;
  readonly pathname:
    typeof ROUTES.connectors | typeof ROUTES.workflows | typeof ROUTES.works;
  readonly children: ReactNode;
}) {
  return (
    <Link
      pathname={pathname}
      className={cn(
        buttonVariants({ variant: "link" }),
        "px-0 text-muted-foreground hover:text-foreground sm:mr-auto",
      )}
      beforeNavigate={onClose}
      data-testid="quest-intro-confirm"
    >
      {children}
    </Link>
  );
}

function useLaterLabel(): string {
  const { t } = useTranslation();
  return t(($) => {
    return $.chat.homePage.getStarted.intro.later;
  });
}

function ConnectorIntro({
  onClose,
  reward,
  onNeedsChoice,
}: IntroProps & {
  readonly onNeedsChoice: (
    connector: PlatformConnectorCatalogConnectItem,
  ) => void;
}) {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);
  return (
    <IntroLayout
      title={t(
        ($) => {
          return $.chat.homePage.getStarted.intro.connector.title;
        },
        { assistantName },
      )}
      description={t(
        ($) => {
          return $.chat.homePage.getStarted.intro.connector.description;
        },
        { assistantName },
      )}
      reward={reward}
      secondaryLabel={useLaterLabel()}
      onSecondary={onClose}
      confirm={
        <IntroLink pathname={ROUTES.connectors} onClose={onClose}>
          {t(($) => {
            return $.chat.homePage.getStarted.intro.connector.confirm;
          })}
        </IntroLink>
      }
      // The step is finished by pressing a tile, and a tile is not a button
      // shape -- so the only control with a fill said `Browse all connectors`,
      // which is the exit. The catalog below is the action; leaving it is a
      // link.
      confirmIsEscape
    >
      {/* The connectors themselves are the illustration: every one of them
          connects in one press, which is the claim the abstract figure was
          making and these marks make better. They are body content rather than
          the figure slot, because that slot is now a full-bleed band above the
          header -- a scrolling grid does not belong there. */}
      <QuestConnectorPicker onNeedsChoice={onNeedsChoice} />
    </IntroLayout>
  );
}

/**
 * Start Slack authorization in the click so the chat and draft stay here.
 * Without an available install URL, the connection page owns status recovery
 * and any account-linking or admin choices.
 */
function SlackConfirm({ onClose }: { onClose: () => void }) {
  const { t } = useTranslation();
  const slack = useLastResolved(slackOrgData$);
  const installUrl =
    slack && slack.isAdmin && slack.isInstalled !== true
      ? (slack.installUrl ?? null)
      : null;
  const confirmLabel = t(($) => {
    return $.chat.homePage.getStarted.intro.slack.confirm;
  });
  return (
    <Button
      type="button"
      onClick={() => {
        openFreshOAuth(installUrl ?? INTEGRATION_SETTINGS_PATHS.slack);
        onClose();
      }}
      data-testid="quest-intro-confirm"
    >
      {confirmLabel}
    </Button>
  );
}

function MessagingIntro({
  onClose,
  reward,
  onImessage,
}: IntroProps & { onImessage: () => void }) {
  const { t } = useTranslation();
  return (
    <IntroLayout
      title={t(($) => {
        return $.chat.homePage.getStarted.messaging.name;
      })}
      description={t(($) => {
        return $.chat.homePage.getStarted.messaging.description;
      })}
      reward={reward}
      secondaryLabel={t(($) => {
        return $.chat.homePage.getStarted.imessage.name;
      })}
      onSecondary={() => {
        onClose();
        onImessage();
      }}
      confirm={<SlackConfirm onClose={onClose} />}
    />
  );
}

function SlackIntro({ onClose, reward }: IntroProps) {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);
  return (
    <IntroLayout
      title={t(($) => {
        return $.chat.homePage.getStarted.intro.slack.title;
      })}
      description={t(
        ($) => {
          return $.chat.homePage.getStarted.intro.slack.description;
        },
        { assistantName },
      )}
      reward={reward}
      figure={<QuestFigure art="slack" />}
      secondaryLabel={useLaterLabel()}
      onSecondary={onClose}
      confirm={<SlackConfirm onClose={onClose} />}
    >
      <IntroNote>
        {t(($) => {
          return $.chat.homePage.getStarted.intro.slack.note;
        })}
      </IntroNote>
    </IntroLayout>
  );
}

function InviteIntro({
  onConfirm,
  onClose,
  reward,
}: IntroProps & { readonly onConfirm: () => void }) {
  const { t } = useTranslation();
  return (
    <IntroLayout
      title={t(($) => {
        return $.chat.homePage.getStarted.intro.invite.title;
      })}
      description={t(($) => {
        return $.chat.homePage.getStarted.intro.invite.description;
      })}
      reward={reward}
      figure={<QuestFigure art="invite" />}
      secondaryLabel={useLaterLabel()}
      onSecondary={onClose}
      confirm={
        <Button
          type="button"
          onClick={onConfirm}
          data-testid="quest-intro-confirm"
        >
          {t(($) => {
            return $.chat.homePage.getStarted.intro.invite.confirm;
          })}
        </Button>
      }
    >
      <IntroNote>
        {t(($) => {
          return $.chat.homePage.getStarted.intro.invite.note;
        })}
      </IntroNote>
    </IntroLayout>
  );
}

/**
 * The workflows the step can start from.
 *
 * It was two screens: three steps described in prose, and then a single
 * suggested sentence. The prose screen spent a whole dialog explaining a
 * process the reader was about to be walked through anyway, and the one
 * sentence behind it made the step look like it had a single answer. The
 * recommendations the composer already ships are that answer, nine of them, so
 * the step shows them and keeps only the part a list cannot carry: what it
 * pays.
 *
 * Pressing a card hands its sentence to the composer, which is what the second
 * screen did with its own. Nothing is installed here: the workflow the
 * assistant writes from that sentence belongs to the reader, and that is the
 * one the reward is recorded against.
 */
function WorkflowIntro({ onClose, reward }: IntroProps) {
  const { t } = useTranslation();
  const assistantName = useGet(assistantName$);
  const startWorkflow = useSet(startQuestWorkflow$);
  const copy = t(
    ($) => {
      return $.chat.taskChips.workflows.items;
    },
    { returnObjects: true },
  );

  return (
    <IntroLayout
      title={t(
        ($) => {
          return $.chat.homePage.getStarted.intro.workflow.title;
        },
        { assistantName },
      )}
      description={t(($) => {
        return $.chat.homePage.getStarted.intro.workflow.description;
      })}
      reward={reward}
      secondaryLabel={useLaterLabel()}
      onSecondary={onClose}
      confirm={
        <IntroLink pathname={ROUTES.workflows} onClose={onClose}>
          {t(($) => {
            return $.chat.taskChips.workflows.browse;
          })}
        </IntroLink>
      }
      // The step is finished by pressing a card, and a card is not a button
      // shape, so the only control with a fill would have been the way out.
      confirmIsEscape
    >
      <QuestWorkflowPicker
        onSelect={(item) => {
          startWorkflow(copy[item.id].prompt);
        }}
      />
    </IntroLayout>
  );
}

/**
 * Says what a quest is worth before the app hands the user off.
 */
export function GetStartedQuestIntroDialog({
  onInvite,
  onImessage,
}: {
  onImessage: () => void;
  onInvite: () => void;
}) {
  const openKey = useGet(questIntroKey$);
  const lastOpenKey = useGet(questIntroLastKey$);
  const close = useSet(closeQuestIntro$);
  const isOpen = openKey !== null && isIntroduced(openKey);
  // While closing, keep rendering the last quest so the exit animation shows
  // the same content instead of an emptied shell.
  const shownKey = openKey ?? lastOpenKey;
  const introducedKey =
    shownKey !== null && isIntroduced(shownKey) ? shownKey : null;

  // The dialog stays mounted and closed rather than appearing already open:
  // a popup that is born open never runs its enter transition, so its portal
  // has nothing to show.
  return (
    <>
      <Dialog
        open={isOpen}
        onOpenChange={(next) => {
          if (!next) {
            close();
          }
        }}
      >
        <DialogContent
          // One width for every quest modal. The split layout holds the
          // drawing in its own column, so a wide shell no longer leaves a
          // centred illustration swimming -- which was the only reason the
          // illustrated steps were narrower than the catalog in the first
          // place.
          smMaxWidth={680}
        >
          {introducedKey && (
            <QuestIntroContent
              introducedKey={introducedKey}
              close={close}
              onImessage={onImessage}
              confirmInvite={onInvite}
            />
          )}
        </DialogContent>
      </Dialog>
      <QuestConnectModal />
    </>
  );
}

function QuestIntroContent({
  introducedKey,
  close,
  confirmInvite,
  onImessage,
}: {
  onImessage: () => void;
  introducedKey: IntroducedQuestKey;
  close: () => void;
  confirmInvite: () => void;
}) {
  const setSelectedSlug = useSet(setSelectedBuiltinConnectorSlug$);
  // The quest list the panel already loaded is where the price lives, so the
  // dialog reads it rather than being handed a second copy of the same number.
  const quests = useLastResolved(getStartedQuests$);
  const reward =
    quests !== undefined
      ? quests.find((quest) => {
          return quest.key === introducedKey;
        })?.rewardAmount
      : undefined;
  const props: IntroProps = { onClose: close, reward };
  const needsChoice = (connector: PlatformConnectorCatalogConnectItem) => {
    setSelectedSlug(connector.slug);
  };

  switch (introducedKey) {
    case "connector": {
      return <ConnectorIntro {...props} onNeedsChoice={needsChoice} />;
    }
    case "imessage": {
      return <MessagingIntro {...props} onImessage={onImessage} />;
    }
    case "slack": {
      return <SlackIntro {...props} />;
    }
    case "invite": {
      return <InviteIntro {...props} onConfirm={confirmInvite} />;
    }
    case "workflow": {
      return <WorkflowIntro {...props} />;
    }
  }
}

/**
 * The connect flow a picked connector opens.
 *
 * It is mounted beside the intro rather than inside it so that cancelling the
 * connection returns the reader to the list they picked from, and so the flow
 * is not unmounted mid-authorization if the intro closes underneath it.
 */
function QuestConnectModal() {
  const selectedSlug = useGet(selectedBuiltinConnectorSlug$);
  return selectedSlug === null ? null : (
    <SelectedQuestConnectModal connectorSlug={selectedSlug} />
  );
}

/** Mounted once a connector is picked; the only reader of its catalog entry. */
function SelectedQuestConnectModal({
  connectorSlug,
}: {
  connectorSlug: ConnectorSlug;
}) {
  const setSelectedSlug = useSet(setSelectedBuiltinConnectorSlug$);
  const selectedItem = useLastResolved(selectedBuiltinConnectorCatalogItem$);
  // The last value is kept across a reload, and dropped once the pick changes.
  const selected =
    selectedItem?.slug === connectorSlug ? selectedItem : undefined;
  const accountOptions = defaultBuiltinConnectorAccountOptions(selected);
  if (!selected || !accountOptions) {
    return null;
  }
  return (
    <ConnectModal
      item={selected}
      accountOptions={accountOptions}
      onClose={() => {
        setSelectedSlug(null);
      }}
      origin={{ kind: "selected-connector", captureOnboardingSource: false }}
    />
  );
}
