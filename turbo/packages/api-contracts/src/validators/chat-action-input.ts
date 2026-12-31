import { v5 as uuidv5 } from "uuid";
import { array, literal, object, uuid, type infer as Infer } from "zod";
import { computerAccessDurationSchema } from "./computer-access";
import { computerServiceSchema } from "./remote-device-approval";

export function chatActionInputId(actionId: string) {
  return uuidv5("chat-action-input", actionId);
}

const deviceReceipt = object({
  actionId: uuid(),
  duration: computerAccessDurationSchema,
  results: array(
    object({
      deviceId: uuid(),
      service: computerServiceSchema,
      status: literal(["granted", "offline"]),
    }).strict(),
  )
    .min(1)
    .max(20),
}).strict();

export type DeviceReceipt = Infer<typeof deviceReceipt>;

const resultsMarker =
  "\nDevice access results. Use only granted devices. Report offline devices without requesting access again.\n";

export function deviceReceiptText(
  prompt: string | null,
  receipt: DeviceReceipt,
) {
  return (prompt ?? "") + resultsMarker + JSON.stringify(receipt);
}

// Read only the final result line. The preceding callback belongs to the agent.
// Match the input that was queued, even after admission replaces its event ID.
export function readDeviceReceipt(text: string, inputId: string) {
  const start = text.lastIndexOf(resultsMarker);
  if (start < 0) return;
  let value: unknown;
  try {
    value = JSON.parse(text.slice(start + resultsMarker.length));
  } catch {
    return;
  }
  const { data } = deviceReceipt.safeParse(value);
  return data && chatActionInputId(data.actionId) === inputId
    ? data
    : undefined;
}
