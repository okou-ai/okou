import { escapeUTF8 } from "entities";
import { DomUtils, parseDocument } from "htmlparser2";
import { HttpResponse, http } from "msw";
import { expect } from "vitest";
import type { TestContext } from "../../../../__tests__/test-context";
import { env } from "../../../../lib/env";
import { server } from "../../../../mocks/server";

export function r2UserStoragesOrigin(): string {
  return `https://${env("R2_USER_STORAGES_BUCKET_NAME")}.${env("R2_ACCOUNT_ID")}.r2.cloudflarestorage.com`;
}

export function parseDeleteObjectKeys(xml: string): string[] {
  const body = parseDocument(xml, { xmlMode: true });
  return DomUtils.getElementsByTagName("Key", body.children).map((node) => {
    return DomUtils.textContent(node);
  });
}

export function deleteObjectsXmlResponse(keys: readonly string[]) {
  const deleted = keys.map((key) => {
    return `<Deleted><Key>${escapeUTF8(key)}</Key></Deleted>`;
  });
  return HttpResponse.xml(
    `<DeleteResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">${deleted.join("")}</DeleteResult>`,
  );
}

export function installHomeBackupDeleteHttp(
  context: TestContext,
  options: {
    readonly expectedKey: string;
    readonly onDelete?: (keys: readonly string[]) => void;
  },
): void {
  context.mocks.s3.useRealHeadAndDelete.mockReturnValue(true);
  server.use(
    http.post(`${r2UserStoragesOrigin()}/`, async ({ request }) => {
      if (!new URL(request.url).searchParams.has("delete")) {
        return;
      }
      const keys = parseDeleteObjectKeys(await request.text());
      expect(keys).toStrictEqual([options.expectedKey]);
      options.onDelete?.(keys);
      return deleteObjectsXmlResponse(keys);
    }),
  );
}
