import type { NodeViewRendererProps } from "@tiptap/core";
import type { Node as ProseMirrorNode } from "@tiptap/pm/model";
import { Plugin } from "@tiptap/pm/state";
import { Decoration, DecorationSet } from "@tiptap/pm/view";
import { i18n } from "../../i18n/index.ts";
import { remoteDeviceMentionSchema } from "@okouai/api-contracts/validators/chat-threads";
import { type Command, command } from "ccstate";
import { createInlineMentionNode } from "./composer-artifact-mention-node.ts";
import { DEVICE_MENTION_NODE_NAME } from "./user-message-document-codec.ts";

export type ChromeSelection = { profileId: string; name: string }[];
export interface DeviceChip {
  readonly chromeProfiles?: ChromeSelection;
  readonly selectProfiles$: Command<void, [ChromeSelection]>;
  readonly host: HTMLElement;
  readonly key: number;
  readonly deviceId: string;
  readonly nameSnapshot: string;
  readonly remove$: Command<void, []>;
}

export function createRemoveReference({
  node,
  editor,
  getPos,
}: NodeViewRendererProps) {
  return command(() => {
    const from = getPos();
    if (from !== undefined) {
      editor
        .chain()
        .deleteRange({ from, to: from + node.nodeSize })
        .focus()
        .run();
    }
  });
}

export function isComputerOnly(doc: ProseMirrorNode) {
  const line = doc.firstChild;
  return (
    doc.childCount === 1 &&
    line?.firstChild?.type.name === DEVICE_MENTION_NODE_NAME &&
    (line.childCount === 1 ||
      (line.childCount === 2 &&
        line.lastChild?.isText &&
        !line.lastChild.textContent.trim()))
  );
}

// A decoration leaves the caret after the chip and the hint out of the draft.
function computerTaskHint() {
  return new Plugin({
    props: {
      decorations({ doc }) {
        if (!isComputerOnly(doc)) {
          return null;
        }
        return DecorationSet.create(doc, [
          Decoration.node(0, doc.content.size, {
            class:
              "after:pointer-events-none after:select-none after:text-muted-foreground/80 after:content-[attr(data-computer-task-hint)]",
            "data-computer-task-hint": i18n.t(($) => {
              return $.remoteDevices.taskHint;
            }),
          }),
        ]);
      },
    },
  });
}

export function createDeviceMentionNode(runtime: {
  trackDevice(chip: DeviceChip, mounted: boolean): void;
}) {
  let nextKey = 0;
  return createInlineMentionNode({
    name: DEVICE_MENTION_NODE_NAME,
    addProseMirrorPlugins() {
      return [computerTaskHint()];
    },
    addAttributes() {
      return {
        chromeProfiles: { default: null, rendered: false },
        deviceId: { default: "" },
        nameSnapshot: { default: "" },
      };
    },
    parseHTML() {
      return [
        {
          tag: "span[data-device-mention]",
          getAttrs(element) {
            const deviceId = element.dataset.deviceMention;
            const nameSnapshot = element.dataset.deviceName;
            return remoteDeviceMentionSchema.safeParse({
              type: "remote_device",
              deviceId,
              nameSnapshot,
            }).success
              ? { deviceId, nameSnapshot }
              : false;
          },
        },
      ];
    },
    renderHTML({ node }) {
      return [
        "span",
        {
          "data-device-mention": node.attrs.deviceId,
          "data-device-name": node.attrs.nameSnapshot,
        },
        `@${String(node.attrs.nameSnapshot)}`,
      ];
    },
    renderText({ node }) {
      return `@${String(node.attrs.nameSnapshot)}`;
    },
    addNodeView() {
      return (props) => {
        const { node, getPos, editor } = props;
        const host = document.createElement("span");
        host.contentEditable = "false";
        const { deviceId, nameSnapshot, chromeProfiles } =
          remoteDeviceMentionSchema.parse({
            type: "remote_device",
            deviceId: node.attrs.deviceId,
            nameSnapshot: node.attrs.nameSnapshot,
            ...(node.attrs.chromeProfiles && {
              chromeProfiles: node.attrs.chromeProfiles,
            }),
          });
        host.dataset.deviceMention = deviceId;
        host.dataset.deviceName = nameSnapshot;
        const selectProfiles$ = command((_ctx, selected: ChromeSelection) => {
          const from = getPos();
          if (from === undefined || editor.state.doc.nodeAt(from) !== node) {
            return;
          }
          editor.view.dispatch(
            editor.state.tr.setNodeMarkup(from, undefined, {
              ...node.attrs,
              chromeProfiles: selected.length ? selected : null,
            }),
          );
        });
        const chip = {
          chromeProfiles,
          selectProfiles$,
          key: nextKey++,
          host,
          deviceId,
          nameSnapshot,
          remove$: createRemoveReference(props),
        };
        runtime.trackDevice(chip, true);
        return {
          dom: host,
          destroy() {
            runtime.trackDevice(chip, false);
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
