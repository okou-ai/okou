import { accept } from "../../../../__tests__/test-context";
import { flushApiTasksForTest } from "../../../../__tests__/api-task-host";

export const REPORT_TYPE =
  'multipart/report; report-type=delivery-status; boundary="report"';

interface BounceCheckCounts {
  readonly due: number;
  readonly checked: number;
  readonly bounced: number;
  readonly skipped: number;
  readonly failed: number;
}

export const CRON_HEADERS = Object.freeze({
  authorization: "Bearer test-cron-secret",
});

export async function bounceCheck<
  T extends { readonly status: number; readonly body: unknown },
>(request: Promise<T>) {
  const response = await accept(request, [200]);
  await flushApiTasksForTest();
  return response.body;
}

export function checked(counts: Partial<BounceCheckCounts>): BounceCheckCounts {
  return {
    due: 0,
    checked: 0,
    bounced: 0,
    skipped: 0,
    failed: 0,
    ...counts,
  };
}

export function gmailBounceThread(threadId: string) {
  function threadMessage(
    id: string,
    labelIds: readonly string[],
    internalDate: number,
    headers: Readonly<Record<string, string>>,
  ) {
    return {
      id,
      threadId,
      labelIds,
      internalDate: String(internalDate),
      payload: {
        headers: Object.entries(headers).map(([name, value]) => {
          return { name, value };
        }),
      },
    };
  }

  function bounceReport(
    id: string,
    statusBody: { readonly data?: string; readonly attachmentId?: string },
    format: "flat" | "nested" = "flat",
  ) {
    const statusPart = {
      partId: "1",
      mimeType: "message/delivery-status",
      filename: "",
      headers: [{ name: "Content-Type", value: "message/delivery-status" }],
      body: { size: 1, ...statusBody },
    };
    return {
      id,
      threadId,
      payload: {
        partId: "",
        mimeType: "multipart/report",
        filename: "",
        headers: [{ name: "Content-Type", value: REPORT_TYPE }],
        body: { size: 0 },
        parts: [
          {
            partId: "0",
            mimeType: "text/plain",
            filename: "",
            headers: [],
            body: { size: 5, data: Buffer.from("Oops.").toString("base64url") },
          },
          format === "nested"
            ? {
                ...statusPart,
                body: { size: 0 },
                parts: [
                  {
                    partId: "1.0",
                    mimeType: "text/plain",
                    filename: "",
                    headers: [
                      { name: "Reporting-MTA", value: "dns; googlemail.com" },
                    ],
                    body: statusPart.body,
                  },
                ],
              }
            : statusPart,
        ],
      },
    };
  }

  return { threadMessage, bounceReport };
}

export function deliveryStatus(...recipients: readonly string[][]): string {
  return [["Reporting-MTA: dns; googlemail.com"], ...recipients]
    .map((block) => {
      return block.join("\r\n");
    })
    .join("\r\n\r\n");
}
