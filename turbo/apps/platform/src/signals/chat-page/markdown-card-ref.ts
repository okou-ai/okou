import type { ArtifactSignals } from "./artifact-card-signals.ts";
import type { BrowserSessionSignals } from "./browser-session-block.ts";
import type { BrowserAuthorizationSignals } from "./browser-authorization-block.ts";
import type { BrowserUserActionSignals } from "./browser-user-action-block.ts";
import type { ElicitationActionSignals } from "./elicitation-action-block.ts";
import type { OptionsActionSignals } from "./options-action-block.ts";
import type { BankingSignals } from "./banking-action-block.ts";
import type { ConnectorSignals } from "./connector-action-block.ts";
import type { ConnectorAccountActionSignals } from "./connector-account-action-block.ts";
import type { RemoteDeviceApprovalSignals } from "./remote-device-approval-block.ts";
import type { MailDraftSignals } from "./mail-draft.ts";
import type { MailDraftBatchSignals } from "./mail-draft-batch.ts";
import type { PermissionSignals } from "./permission-card-signals.ts";
import type { PermissionBatchSignals } from "./permission-batch-signals.ts";
import type { PlanUpgradeSignals } from "./plan-upgrade-block.ts";
import type { SubscriptionResetSignals } from "./subscription-reset-block.ts";
import type { WalletActionSignals } from "./wallet-action-block.ts";

/**
 * The signals behind one resource occurrence in an event's markdown tree.
 * Action slots resolve against cards registered ahead of parsing; artifact
 * links and images register after parsing and keep their original tags.
 * The ref rides on the hast node's
 * `data`, which `rehype-raw` cannot produce, so quoted HTML cannot forge one.
 */
export type MarkdownCardRef =
  | {
      readonly kind: "gmail-trigger";
      readonly signals: import("./gmail-trigger.ts").GmailTriggerSignals;
    }
  | {
      readonly kind: "gmail-attachment";
      readonly signals: import("./gmail-attachment.ts").GmailAttachmentSignals;
    }
  | {
      readonly kind: "artifact";
      readonly signals: ArtifactSignals;
      /** The occurrence owns navigation; the URL-keyed card can appear in several groups. */
      readonly eventId: string;
      readonly threadId: string;
    }
  | {
      readonly kind: "subscription-reset";
      readonly signals: SubscriptionResetSignals;
    }
  | {
      readonly kind: "integration-action";
      readonly signals: import("./integration-action-block.ts").IntegrationActionSignals;
    }
  | { readonly kind: "connector-action"; readonly signals: ConnectorSignals }
  | {
      readonly kind: "connector-account-action";
      readonly signals: ConnectorAccountActionSignals;
    }
  | {
      readonly kind: "remote-device-approval";
      readonly signals: RemoteDeviceApprovalSignals;
    }
  | { readonly kind: "permission-action"; readonly signals: PermissionSignals }
  | {
      readonly kind: "permission-batch-action";
      readonly originalUrl: string;
      readonly signals: PermissionBatchSignals;
    }
  | { readonly kind: "banking-action"; readonly signals: BankingSignals }
  | {
      readonly kind: "wallet-action";
      readonly signals: WalletActionSignals;
    }
  | { readonly kind: "unavailable-action" }
  | {
      readonly kind: "browser-authorization";
      readonly signals: BrowserAuthorizationSignals;
    }
  | { readonly kind: "plan-upgrade"; readonly signals: PlanUpgradeSignals }
  | {
      readonly kind: "mail-draft-batch";
      readonly signals: MailDraftBatchSignals;
    }
  | { readonly kind: "mail-draft"; readonly signals: MailDraftSignals }
  | {
      readonly kind: "browser-session";
      readonly signals: BrowserSessionSignals;
    }
  | {
      readonly kind: "browser-user-action";
      readonly signals: BrowserUserActionSignals;
    }
  | {
      readonly kind: "elicitation-action";
      readonly signals: ElicitationActionSignals;
    }
  | {
      readonly kind: "options-action";
      readonly signals: OptionsActionSignals;
    };

declare module "hast" {
  interface Data {
    /** Resource signals for an action slot, artifact link, or artifact image. */
    card?: MarkdownCardRef;
    /** The last question is rendered by the thread's status tail, outside the body. */
    question?: ElicitationActionSignals;
  }
}
