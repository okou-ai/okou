import { randomUUID } from "node:crypto";
import { Readable } from "node:stream";
import { GetObjectCommand } from "@aws-sdk/client-s3";
import { artifactReferencesContract } from "@okouai/api-contracts/contracts/artifact-references";
import { uploadsContract } from "@okouai/api-contracts/contracts/uploads";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { describe, expect, it } from "vitest";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { artifactReferenceRoutes } from "../artifact-references";
import { uploadsCompleteRoutes } from "../uploads-complete";
import { uploadsPrepareRoutes } from "../uploads-prepare";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import {
  elementAnimation,
  encryptedPresentationFixture,
  initializationOnly,
  mediaOnlyTiming,
  notePlaceholder,
  noteText,
  PPTX_CONTENT_TYPE,
  presentationFixture,
  selfTimedVisibilityEffect,
  visibilityEffect,
} from "./helpers/presentation-inspection-fixture";
import { createRouteMocks } from "./helpers/route-test";
import { installSharedThreadStorage } from "./helpers/shared-thread-storage";

const context = testContext();
const mocks = createRouteMocks(context);
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const routes = Object.freeze([
  ...uploadsPrepareRoutes,
  ...uploadsCompleteRoutes,
  ...artifactReferenceRoutes,
]);
const relationshipNamespace =
  "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

function api() {
  return setupApp({ context, routes });
}

async function owner(enabled = true) {
  installSharedThreadStorage(context);
  const actor = {
    userId: `user_${randomUUID()}`,
    orgId: "org_3ANttyrbWYJk6JKRSTRLEsbsDLe",
  };
  mocks.clerk.session(actor.userId, actor.orgId);
  await updateFeatureSwitchesForUser(context, actor, {
    [FeatureSwitchKey.PresentationDeliveryActions]: enabled,
  });
  return actor;
}

async function upload(bytes: Buffer, filename = "deck.pptx") {
  const contentType = filename.endsWith(".pptx")
    ? PPTX_CONTENT_TYPE
    : "application/pdf";
  const prepared = await accept(
    api()(uploadsContract).prepare({
      headers,
      body: { filename, contentType, size: bytes.length, purpose: "artifact" },
    }),
    [200],
  );
  if (!("uploadUrl" in prepared.body)) {
    throw new Error("Expected a single-part fixture upload");
  }
  const response = await fetch(prepared.body.uploadUrl, {
    method: "PUT",
    headers: prepared.body.uploadHeaders,
    body: new Uint8Array(bytes),
  });
  expect(response.status).toBe(200);
  await accept(
    api()(uploadsContract).complete({
      headers,
      body: { id: prepared.body.id },
    }),
    [200],
  );
  return prepared.body;
}

async function detail(url: string) {
  return (
    await accept(
      api()(artifactReferencesContract).byUrl({ headers, query: { url } }),
      [200],
    )
  ).body;
}

const emptyInspection = Object.freeze({
  hasSpeakerNotes: false,
  hasElementAnimations: false,
});

describe("owned PPTX inspection through by-url", () => {
  it("inspects only referenced slides and ignores unrelated links and duplicate shape IDs without timing", async () => {
    await owner();
    const duplicateShape =
      '<s:sp><s:nvSpPr><s:cNvPr id="6" name="Shape"/><s:cNvSpPr/><s:nvPr/></s:nvSpPr><s:spPr/></s:sp>';
    const file = await upload(
      presentationFixture(
        [
          {
            shapes: duplicateShape + duplicateShape,
            relationships: `<Relationship Id="hyperlink" Type="${relationshipNamespace}/hyperlink" Target="https://example.org/" TargetMode="External"/>`,
          },
        ],
        {
          // Orphan parts do not add slides, notes or animation to the presentation.
          "ppt/slides/slide1.xml": "<orphan/>",
          "ppt/notesSlides/notesSlide1.xml": "<orphan/>",
        },
      ),
    );
    expect((await detail(file.url)).presentationInspection).toStrictEqual(
      emptyInspection,
    );
  });

  it.each([
    { name: "fade", timing: elementAnimation },
    { name: "ancestor-timed visibility", timing: visibilityEffect },
    { name: "self-timed visibility", timing: selfTimedVisibilityEffect },
  ])(
    "finds notes and $name element effects with changed XML prefixes",
    async ({ timing }) => {
      await owner();
      const file = await upload(
        presentationFixture([
          { notes: notePlaceholder("body", noteText), timing },
        ]),
      );
      const result = await detail(file.url);
      expect(result.presentationInspection).toStrictEqual({
        hasSpeakerNotes: true,
        hasElementAnimations: true,
      });
      expect(JSON.stringify(result)).not.toContain("Speaker text");
    },
  );

  it("finds notes beyond a note-free cover without treating transitions as element animations", async () => {
    await owner();
    const file = await upload(
      presentationFixture([
        { transition: true },
        { notes: notePlaceholder("body", noteText), transition: true },
      ]),
    );
    expect((await detail(file.url)).presentationInspection).toStrictEqual({
      hasSpeakerNotes: true,
      hasElementAnimations: false,
    });
  });

  it("stops before later slide XML once both kinds of content are found", async () => {
    await owner();
    const file = await upload(
      presentationFixture(
        [
          {
            notes: notePlaceholder("body", noteText),
            timing: elementAnimation,
          },
          {},
        ],
        { "ppt/slides/slide89.xml": "<unread-later-slide" },
      ),
    );
    expect((await detail(file.url)).presentationInspection).toStrictEqual({
      hasSpeakerNotes: true,
      hasElementAnimations: true,
    });
  });

  it("keeps looking for animation after finding notes without reading later notes", async () => {
    await owner();
    const file = await upload(
      presentationFixture(
        [
          {},
          { notes: notePlaceholder("body", noteText) },
          {
            notes: notePlaceholder("body", noteText),
            timing: elementAnimation,
          },
          {},
        ],
        {
          "ppt/notesSlides/notesSlide42.xml": "<unread-later-notes",
          "ppt/slides/slide87.xml": "<unread-later-slide",
        },
      ),
    );
    expect((await detail(file.url)).presentationInspection).toStrictEqual({
      hasSpeakerNotes: true,
      hasElementAnimations: true,
    });
  });

  it("keeps looking for notes after finding animation without reading later slide XML", async () => {
    await owner();
    const file = await upload(
      presentationFixture(
        [
          { timing: elementAnimation },
          { notes: notePlaceholder("body", noteText) },
        ],
        { "ppt/slides/slide89.xml": "<unread-later-slide" },
      ),
    );
    expect((await detail(file.url)).presentationInspection).toStrictEqual({
      hasSpeakerNotes: true,
      hasElementAnimations: true,
    });
  });

  it("excludes notes chrome, whitespace and automatic slide/date fields", async () => {
    await owner();
    const chrome = ["sldImg", "sldNum", "dt", "hdr", "ftr"]
      .map((type) => {
        return notePlaceholder(type, noteText);
      })
      .join("");
    const automatic =
      '<d:p><d:fld id="{33333333-3333-4333-8333-333333333333}" type="slidenum"><d:t>1</d:t></d:fld><d:fld id="{44444444-4444-4444-8444-444444444444}" type="datetime1"><d:t>2026-12-02</d:t></d:fld><d:r><d:t> &#xA0; &#x200B;&#xFEFF;&#x200D;</d:t></d:r></d:p>';
    const file = await upload(
      presentationFixture([
        { notes: chrome + notePlaceholder("body", automatic) },
      ]),
    );
    expect((await detail(file.url)).presentationInspection).toStrictEqual(
      emptyInspection,
    );
  });

  it("does not count empty timing, media, triggers, build lists or an isolated visibility initialization", async () => {
    await owner();
    const file = await upload(
      presentationFixture([
        { timing: "<s:timing/>" },
        { timing: mediaOnlyTiming },
        { timing: initializationOnly },
      ]),
    );
    expect((await detail(file.url)).presentationInspection).toStrictEqual(
      emptyInspection,
    );
  });

  it.each([
    {
      name: "corrupted",
      bytes: () => {
        return Buffer.from("not a ZIP, but still an accepted upload");
      },
    },
    { name: "encrypted", bytes: encryptedPresentationFixture },
    {
      name: "expanded XML over limit",
      bytes: () => {
        return presentationFixture([
          {
            notes: notePlaceholder(
              "body",
              `<d:p><d:r><d:t>${"x".repeat(2 * 1024 * 1024)}</d:t></d:r></d:p>`,
            ),
          },
        ]);
      },
    },
  ])(
    "keeps $name PPTX uploads readable with unknown inspection",
    async ({ bytes }) => {
      await owner();
      const file = await upload(bytes());
      await expect(detail(file.url)).resolves.toMatchObject({
        filename: "deck.pptx",
        owner: { fileId: file.id },
        presentationInspection: null,
      });
    },
  );

  it("preserves unknown for DTDs, alternate content and unresolved inspection relationships", async () => {
    await owner();
    const invalid = [
      presentationFixture([{}], {
        "ppt/slides/slide90.xml":
          '<s:sld xmlns:s="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:mc="http://schemas.openxmlformats.org/markup-compatibility/2006"><mc:AlternateContent><mc:Fallback/></mc:AlternateContent></s:sld>',
      }),
      presentationFixture([{}], {
        "ppt/presentation.xml":
          '<!DOCTYPE presentation [<!ENTITY injected "value">]><presentation/>',
      }),
      presentationFixture([{}], {
        "ppt/_rels/presentation.xml.rels": `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="ordered-0" Type="${relationshipNamespace}/slide" Target="slides/missing.xml"/></Relationships>`,
      }),
      presentationFixture([{}], {
        "ppt/slides/_rels/slide90.xml.rels": `<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="notes" Type="${relationshipNamespace}/notesSlide" Target="https://example.org/notes.xml" TargetMode="External"/></Relationships>`,
      }),
    ];
    for (const bytes of invalid) {
      expect(
        (await detail((await upload(bytes)).url)).presentationInspection,
      ).toBeNull();
    }
  });

  it("treats a bounded storage size rejection as unknown rather than blocking the artifact", async () => {
    await owner();
    const file = await upload(presentationFixture([{}]));
    const send = context.mocks.s3.send.getMockImplementation()!;
    context.mocks.s3.send.mockImplementation(async (command) => {
      if (
        command instanceof GetObjectCommand &&
        command.input.Key?.startsWith(`private-artifacts/${file.id}/`)
      ) {
        return {
          ContentLength: 33 * 1024 * 1024,
          Body: Readable.from([Buffer.from("oversize")]),
        };
      }
      return await send(command);
    });
    expect((await detail(file.url)).presentationInspection).toBeNull();
  });

  it("gates inspection by the actor and file type while retaining real storage failures and ownership", async () => {
    const actor = await owner(false);
    const file = await upload(presentationFixture([{}]));
    const pdf = await upload(Buffer.from("existing PDF fixture"), "report.pdf");
    const send = context.mocks.s3.send.getMockImplementation()!;
    context.mocks.s3.send.mockImplementation(async (command) => {
      if (
        command instanceof GetObjectCommand &&
        command.input.Key?.startsWith(`private-artifacts/${file.id}/`)
      ) {
        throw Object.assign(new Error("Object storage denied access"), {
          name: "AccessDenied",
          $metadata: { httpStatusCode: 403 },
        });
      }
      return await send(command);
    });
    expect((await detail(file.url)).presentationInspection).toBeUndefined();
    await updateFeatureSwitchesForUser(context, actor, {
      [FeatureSwitchKey.PresentationDeliveryActions]: true,
    });
    expect((await detail(pdf.url)).presentationInspection).toBeUndefined();
    await accept(
      api()(artifactReferencesContract).byUrl({
        headers,
        query: { url: file.url },
      }),
      [500],
    );
    mocks.clerk.session(`user_${randomUUID()}`, actor.orgId);
    await accept(
      api()(artifactReferencesContract).byUrl({
        headers,
        query: { url: file.url },
      }),
      [404],
    );
  });

  it("inspects an owned legacy public upload using the public storage bucket", async () => {
    const actor = await owner();
    const bytes = presentationFixture([
      { notes: notePlaceholder("body", noteText), timing: elementAnimation },
    ]);
    // Public uploads remain supported and can be claimed by the same user's workspace.
    mocks.clerk.session(actor.userId, null);
    const prepared = await accept(
      api()(uploadsContract).prepare({
        headers,
        body: {
          filename: "legacy.pptx",
          contentType: PPTX_CONTENT_TYPE,
          size: bytes.length,
          purpose: "artifact",
        },
      }),
      [200],
    );
    if (!("uploadUrl" in prepared.body)) {
      throw new Error("Expected a single-part fixture upload");
    }
    expect(
      (
        await fetch(prepared.body.uploadUrl, {
          method: "PUT",
          headers: prepared.body.uploadHeaders,
          body: new Uint8Array(bytes),
        })
      ).status,
    ).toBe(200);
    mocks.clerk.session(actor.userId, actor.orgId);
    await accept(
      api()(uploadsContract).complete({
        headers,
        body: { id: prepared.body.id },
      }),
      [200],
    );
    // A Clerk completion without a run creates the owned file, not a catalog
    // entry mapping the short public URL. Use the existing file-ID lookup.
    expect(
      (await detail(`/api/web/file-url?file_id=${prepared.body.id}`))
        .presentationInspection,
    ).toStrictEqual({
      hasSpeakerNotes: true,
      hasElementAnimations: true,
    });
  });
});
