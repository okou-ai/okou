import { localAgentMentionSchema } from "@okouai/api-contracts/validators/chat-threads";
import { createInlineMentionNode } from "./composer-artifact-mention-node.ts";
import { LOCAL_AGENT_MENTION_NODE_NAME } from "./user-message-document-codec.ts";

export interface LocalAgentChip {
  readonly key: number;
  readonly host: HTMLElement;
  readonly deviceId: string;
  readonly name: string;
}

export function createLocalAgentMentionNode(runtime: {
  trackAgent(chip: LocalAgentChip, mounted: boolean): void;
}) {
  let nextKey = 0;
  return createInlineMentionNode({
    name: LOCAL_AGENT_MENTION_NODE_NAME,
    addAttributes() {
      return { deviceId: { default: "" }, name: { default: "" } };
    },
    parseHTML() {
      return [
        {
          tag: "span[data-local-agent-mention]",
          getAttrs(element) {
            const deviceId = element.dataset.deviceId;
            const name = element.dataset.localAgentMention;
            return localAgentMentionSchema.safeParse({
              type: "local_agent",
              deviceId,
              name,
            }).success
              ? { deviceId, name }
              : false;
          },
        },
      ];
    },
    renderHTML({ node }) {
      return [
        "span",
        {
          "data-local-agent-mention": node.attrs.name,
          "data-device-id": node.attrs.deviceId,
        },
        "@Agent",
      ];
    },
    renderText() {
      return "@Agent";
    },
    addNodeView() {
      return ({ node }) => {
        const host = document.createElement("span");
        host.contentEditable = "false";
        const target = localAgentMentionSchema.parse({
          type: "local_agent",
          ...node.attrs,
        });
        const chip = { key: nextKey++, host, ...target };
        runtime.trackAgent(chip, true);
        return {
          dom: host,
          destroy() {
            runtime.trackAgent(chip, false);
          },
          ignoreMutation() {
            return true;
          },
        };
      };
    },
  });
}
