import type { ArtifactSignals } from "./artifact-card-signals.ts";
import type { BrowserSessionSignals } from "./browser-session-block.ts";
import type { BrowserUserActionSignals } from "./browser-user-action-block.ts";
import type { ElicitationActionSignals } from "./elicitation-action-block.ts";
import type { OptionsActionSignals } from "./options-action-block.ts";
import type { PlanUpgradeSignals } from "./plan-upgrade-block.ts";

/**
 * The signals behind one resource occurrence in an event's markdown tree.
 * Action slots resolve against cards registered ahead of parsing; artifact
 * links and images register after parsing and keep their original tags.
 * The ref rides on the hast node's
 * `data`, which `rehype-raw` cannot produce, so quoted HTML cannot forge one.
 */
export type MarkdownCardRef =
  | {
      readonly kind: "chat-action";
      readonly signals: import("./chat-action.ts").ChatActionSignals;
    }
  | {
      readonly kind: "artifact";
      readonly signals: ArtifactSignals;
      /** The occurrence owns navigation; the URL-keyed card can appear in several groups. */
      readonly eventId: string;
      readonly threadId: string;
    }
  | { readonly kind: "unavailable-action" }
  | { readonly kind: "plan-upgrade"; readonly signals: PlanUpgradeSignals }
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
