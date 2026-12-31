import {
  createRemoveReference,
  type DeviceChip,
} from "./composer-device-mention-node.ts";
import { localAgentMentionSchema } from "@okouai/api-contracts/validators/local-agent-mention";
import { createInlineMentionNode } from "./composer-artifact-mention-node.ts";
import { LOCAL_AGENT_MENTION_NODE_NAME } from "./user-message-document-codec.ts";

export interface LocalAgentChip extends Pick<
  DeviceChip,
  "key" | "host" | "deviceId" | "remove$"
> {
  readonly sessionName: string;
}

export function createLocalAgentMentionNode(runtime: {
  trackAgent(chip: LocalAgentChip, mounted: boolean): void;
}) {
  let nextKey = 0;
  return createInlineMentionNode({
    name: LOCAL_AGENT_MENTION_NODE_NAME,
    addAttributes() {
      return { deviceId: { default: "" }, sessionName: { default: "" } };
    },
    parseHTML() {
      return [
        {
          tag: "span[data-local-agent-mention]",
          getAttrs(element) {
            const deviceId = element.dataset.deviceId;
            const sessionName = element.dataset.localAgentMention;
            return localAgentMentionSchema.safeParse({
              type: "agent_session",
              deviceId,
              sessionName,
            }).success
              ? { deviceId, sessionName }
              : false;
          },
        },
      ];
    },
    renderHTML({ node }) {
      return [
        "span",
        {
          "data-local-agent-mention": node.attrs.sessionName,
          "data-device-id": node.attrs.deviceId,
        },
        `@${String(node.attrs.sessionName)}`,
      ];
    },
    renderText({ node }) {
      return `@${String(node.attrs.sessionName)}`;
    },
    addNodeView() {
      return (props) => {
        const host = document.createElement("span");
        host.contentEditable = "false";
        const target = localAgentMentionSchema.safeParse({
          type: "agent_session",
          ...props.node.attrs,
        });
        if (!target.success) {
          return { dom: host };
        }
        const chip = {
          key: nextKey++,
          host,
          ...target.data,
          remove$: createRemoveReference(props),
        };
        runtime.trackAgent(chip, true);
        return {
          dom: host,
          destroy() {
            runtime.trackAgent(chip, false);
          },
          stopEvent() {
            return true;
          },
          ignoreMutation() {
            return true;
          },
        };
      };
    },
  });
}
