import { randomUUID } from "node:crypto";
import {
  chatThreadDraftContract,
  chatThreadsContract,
  type UserMessageInputDocument,
} from "@okouai/api-contracts/contracts/chat-threads";
import { composerDraftContract } from "@okouai/api-contracts/contracts/composer-draft";
import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockNow, now } from "../../../lib/time";
import webClientCompatibility from "../../../lib/web-client-compatibility.json";
import { chatThreadRoutes } from "../chat-threads";
import { composerDraftRoutes } from "../composer-draft";
import { captureAblyPublications } from "./helpers/ably-publications";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";

const context = testContext();
const headers = Object.freeze({ authorization: "Bearer clerk-session" });
const client = setupApp({
  context,
  baseUrl: "https://api.test",
  routes: [...chatThreadRoutes, ...composerDraftRoutes],
});
const workspace = client(composerDraftContract);
const threads = client(chatThreadDraftContract);

async function signInNewRealtimeMember() {
  const member = {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
  };
  await updateFeatureSwitchesForUser(context, member, { realtimeDrafts: true });
  return member;
}

function ios(version: string) {
  return {
    "X-Client-Type": "iOS",
    "X-Client-Version": version,
    "X-Client-Session-Id": randomUUID(),
    "X-Client-Distribution": "unknown",
  };
}

function textDraft(text: string) {
  const draftUserMessage: UserMessageInputDocument = {
    version: 1,
    parts: [{ type: "text", text }],
  };
  return { draftUserMessage, draftAttachments: null };
}

// URLSession returns the cookies from the read on the next request to that path.
function cookies(response: { headers: Headers }) {
  return response.headers
    .getSetCookie()
    .map((value) => {
      return value.split(";")[0];
    })
    .join("; ");
}

test("the submitted iOS build saves a workspace draft that a realtime client can continue editing", async () => {
  const member = await signInNewRealtimeMember();
  const publications = captureAblyPublications(context);
  const old = { ...ios("0.105.0"), "X-Client-Distribution": "testflight" };
  const read = await accept(
    workspace.get({ headers, extraHeaders: old }),
    [200],
  );
  expect(read.headers.get("set-cookie")).toContain(
    "Path=/api/chat-drafts/composer;",
  );
  expect(read.headers.get("set-cookie")).toContain("; Secure");
  expect(read.headers.get("set-cookie")).toContain("; HttpOnly");
  expect(read.headers.get("cache-control")).toContain("no-store");
  const first = textDraft("On the phone");
  await accept(
    workspace.patch({
      headers,
      extraHeaders: { ...old, cookie: cookies(read) },
      body: first,
    }),
    [204],
  );
  const current = { headers, extraHeaders: ios("0.111.0") };
  const updated = await accept(workspace.get(current), [200]);
  expect(updated.headers.get("set-cookie")).toBeNull();
  expect(updated.body.draftUserMessage).toStrictEqual(first.draftUserMessage);
  expect(updated.body.sync?.revision).toBe(1);
  expect(updated.body.sync?.signature).toMatch(/\S/u);
  expect(publications).toContainEqual({
    channel: `user-org:${member.userId}:${member.orgId}`,
    name: "draftChanged:new",
    data: {
      epoch: 0,
      revision: 1,
      signature: updated.body.sync?.signature,
    },
  });
  const next = textDraft("On the phone and tablet");
  await accept(
    workspace.sync({ ...current, body: { ...next, sync: updated.body.sync } }),
    [200],
  );
  const fresh = await accept(
    workspace.get({ headers, extraHeaders: old }),
    [200],
  );
  expect(fresh.body.draftUserMessage).toStrictEqual(next.draftUserMessage);
  await accept(
    workspace.patch({
      headers,
      extraHeaders: { ...old, cookie: cookies(fresh) },
      body: { draftUserMessage: null },
    }),
    [204],
  );
  const cleared = await accept(workspace.get(current), [200]);
  expect(cleared.body.draftUserMessage).toBeNull();
  expect(cleared.body.sync?.revision).toBe(3);
});

test("an iOS editor can continue a Web draft with same-title artifacts in the body and a quoted note", async () => {
  await signInNewRealtimeMember();
  const { body: thread } = await accept(
    client(chatThreadsContract).create({ headers, body: {} }),
    [201],
  );
  const params = { id: thread.id };
  const first = {
    type: "artifact" as const,
    artifactId: randomUUID(),
    titleSnapshot: "Plan.pdf",
  };
  const second = { ...first, artifactId: randomUUID() };
  const draft: UserMessageInputDocument = {
    version: 1,
    parts: [first, { type: "feedback", quote: "Compare", note: [second] }],
  };
  const web = await accept(threads.readComposer({ headers, params }), [200]);
  await accept(
    threads.syncComposer({
      headers,
      params,
      body: { draftUserMessage: draft, sync: web.body.sync },
    }),
    [200],
  );
  const reader = ios("0.124.0");
  const old = await accept(
    threads.readComposer({ headers, params, extraHeaders: reader }),
    [200],
  );
  const label = { type: "text", text: "[Artifact: Plan.pdf]" };
  expect(old.body.draftUserMessage?.parts).toStrictEqual([
    label,
    { type: "feedback", quote: "Compare", note: [label] },
  ]);
  const current = await accept(
    threads.readComposer({
      headers,
      params,
      extraHeaders: { ...reader, "X-Okou-Draft-Artifacts": "1" },
    }),
    [200],
  );
  expect(current.body.draftUserMessage).toStrictEqual(draft);
  expect(current.body.sync).toStrictEqual(old.body.sync);
  const text = { type: "text" as const, text: " Please review" };
  await accept(
    threads.syncComposer({
      headers,
      params,
      extraHeaders: reader,
      body: {
        draftUserMessage: { version: 1, parts: [...draft.parts, text] },
        sync: current.body.sync,
      },
    }),
    [200],
  );
  const saved = await accept(threads.readComposer({ headers, params }), [200]);
  expect(saved.body.draftUserMessage?.parts).toStrictEqual([
    ...draft.parts,
    text,
  ]);
});

test("a thread edit on another device survives an older iOS clear and a fresh read permits saving", async () => {
  await signInNewRealtimeMember();
  const {
    body: { id },
  } = await accept(
    client(chatThreadsContract).create({ headers, body: {} }),
    [201],
  );
  const params = { id };
  const old = { headers, params, extraHeaders: ios("0.93.2") };
  const stale = await accept(threads.readComposer(old), [200]);
  expect(stale.headers.get("set-cookie")).toContain(
    `Path=/api/chat-threads/${id}/composer-draft;`,
  );
  const android = await accept(threads.get({ headers, params }), [200]);
  const remote = textDraft("Keep this change");
  const replacement = { id: randomUUID(), revision: 4 };
  const committed = await accept(
    threads.syncComposer({
      headers,
      params,
      body: {
        ...remote,
        sync: android.body.sync,
        sent: "replaceIfUnchanged",
        replacement,
      },
    }),
    [200],
  );
  await accept(
    threads.saveComposer({
      headers,
      params,
      extraHeaders: { ...old.extraHeaders, cookie: cookies(stale) },
      body: { draftUserMessage: null },
    }),
    [400],
  );
  const fresh = await accept(threads.readComposer(old), [200]);
  expect(fresh.body.draftUserMessage).toStrictEqual(remote.draftUserMessage);
  const local = textDraft("Chosen on the phone");
  await accept(
    threads.saveComposer({
      headers,
      params,
      extraHeaders: { ...old.extraHeaders, cookie: cookies(fresh) },
      body: local,
    }),
    [204],
  );
  const saved = await accept(threads.readComposer({ headers, params }), [200]);
  expect(saved.body.draftUserMessage).toStrictEqual(local.draftUserMessage);
  expect(saved.body.sync?.revision).toBe(2);
  expect(saved.body.replacement).toBeUndefined();
  const recovered = await accept(
    threads.get({ headers, params, query: { replacementId: replacement.id } }),
    [200],
  );
  expect(recovered.body.sync).toStrictEqual(saved.body.sync);
  expect(recovered.body.replacement).toStrictEqual({
    ...replacement,
    sync: committed.body.sync,
  });
});

test("only the old iOS session that read the draft can replace it during the read window", async () => {
  await signInNewRealtimeMember();
  const old = ios("0.110.0");
  const read = await accept(
    workspace.get({ headers, extraHeaders: old }),
    [200],
  );
  const cookie = cookies(read);
  const body = textDraft("Pending edit");
  const save = (extraHeaders: Record<string, string>) => {
    return workspace.patch({ headers, extraHeaders, body });
  };
  await accept(save(old), [400]);
  await accept(save({ ...ios("0.110.0"), cookie }), [400]);
  await accept(save({ ...old, cookie, "X-Client-Version": "0.111.0" }), [400]);
  await accept(
    save({
      ...old,
      cookie,
      "X-Client-Type": "App",
      "X-Client-Version": webClientCompatibility.minimumSupportedVersion,
    }),
    [400],
  );
  await accept(save({ ...old, cookie: cookie + "invalid" }), [400]);
  mockNow(now() + 121_000);
  await accept(save({ ...old, cookie }), [400]);
  const reloaded = await accept(
    workspace.get({ headers, extraHeaders: old }),
    [200],
  );
  expect(reloaded.body.draftUserMessage).toBeNull();
  await accept(save({ ...old, cookie: cookies(reloaded) }), [204]);
});

test("an iOS read only authorizes a plain replacement of that member's exact draft", async () => {
  await signInNewRealtimeMember();
  const old = ios("0.105.0");
  const read = await accept(
    workspace.get({ headers, extraHeaders: old }),
    [200],
  );
  const extraHeaders = { ...old, cookie: cookies(read) };
  const body = textDraft("Private edit");
  await accept(
    workspace.patch({
      headers,
      extraHeaders,
      body: { ...body, sync: read.body.sync },
    }),
    [400],
  );
  await accept(
    workspace.patch({
      headers,
      extraHeaders,
      body: { draftUserMessage: null, sent: true },
    }),
    [400],
  );
  const thread = await accept(
    client(chatThreadsContract).create({ headers, body: {} }),
    [201],
  );
  await accept(
    threads.saveComposer({
      headers,
      extraHeaders,
      params: { id: thread.body.id },
      body,
    }),
    [400],
  );

  // Even an empty draft at revision zero has a distinct owner.
  await signInNewRealtimeMember();
  await accept(workspace.patch({ headers, extraHeaders, body }), [400]);
  const other = await accept(workspace.get({ headers }), [200]);
  expect(other.body.draftUserMessage).toBeNull();
  expect(other.body.sync?.revision).toBe(0);
});

test("two older devices saving from the same workspace draft cannot overwrite each other", async () => {
  await signInNewRealtimeMember();
  const first = ios("0.105.0");
  const second = ios("0.110.0");
  const readFirst = await accept(
    workspace.get({ headers, extraHeaders: first }),
    [200],
  );
  const readSecond = await accept(
    workspace.get({ headers, extraHeaders: second }),
    [200],
  );
  const phone = textDraft("First device");
  const tablet = textDraft("Second device");
  const [left, right] = await Promise.all([
    workspace.patch({
      headers,
      extraHeaders: { ...first, cookie: cookies(readFirst) },
      body: phone,
    }),
    workspace.patch({
      headers,
      extraHeaders: { ...second, cookie: cookies(readSecond) },
      body: tablet,
    }),
  ]);
  expect([left.status, right.status].sort()).toStrictEqual([204, 400]);
  const saved = await accept(workspace.get({ headers }), [200]);
  expect(saved.body.draftUserMessage).toStrictEqual(
    left.status === 204 ? phone.draftUserMessage : tablet.draftUserMessage,
  );
  expect(saved.body.sync?.revision).toBe(1);
});
