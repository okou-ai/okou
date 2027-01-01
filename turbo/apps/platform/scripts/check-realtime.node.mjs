import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import path from "node:path";
import test from "node:test";
import { ESLint } from "eslint";

const root = path.resolve(import.meta.dirname, "..");
const guide = "docs/app/realtime.md";

await test("Platform reserves browser connectivity events for the SDK", async () => {
  const eslint = new ESLint({ cwd: root, allowInlineConfig: false });
  async function violations(source, filePath = "src/signals/realtime.ts") {
    const [result] = await eslint.lintText(source, { filePath });
    assert.equal(result.fatalErrorCount, 0, JSON.stringify(result.messages));
    return result.messages.filter(({ message }) => {
      return message.includes(guide);
    });
  }
  for (const source of [
    'window.addEventListener("online", refresh)',
    'window.addEventListener("offline", pause)',
    "window.online",
    'addEventListener("offline", pause)',
    "globalThis.addEventListener(`online`, refresh)",
    'self["addEventListener"]("online", refresh)',
    "window.ononline = refresh",
    'window["onoffline"] = pause',
  ]) {
    assert.equal((await violations(source)).length, 1, source);
  }
  const helper = await violations(
    'window.addEventListener("online", refresh)',
    "src/signals/utils.ts",
  );
  assert.equal(helper.length, 1);
  for (const source of [
    'window.addEventListener("pageshow", refresh)',
    'document.addEventListener("visibilitychange", refresh)',
    'device.addEventListener("online", refresh)',
    'window.dispatchEvent(new Event("online"))',
  ]) {
    assert.deepEqual(await violations(source), [], source);
  }
});

// Scan only SDK adapters. Other transports have their own lifecycle contracts.
const manualRecovery = Object.freeze([
  /\b(?:ably|realtime)\s*\.\s*(?:connect|auth\s*\.\s*authorize)\s*\(/,
  /\bconnection\s*\.\s*(?:on|connect)\s*\(/,
  /\bchannel\s*\.\s*(?:on|once)\s*\(/,
  /\b(?:channelRetryTimeout|disconnectedRetryTimeout|suspendedRetryTimeout|connectionStateTtl|attachOnSubscribe)\b/,
  /\b(?:onChannelGap|onSubscribed|watchRecovery)\b|\.\s*resumed\b/,
]);

await test("Recovery checks distinguish SDK setup from manual retries", () => {
  for (const source of [
    "ably.connection.on(recover)",
    'channel.once("attached", refresh)',
    "if (!change.resumed) reload()",
    "client.connection.connect()",
    "const options = { disconnectedRetryTimeout: 500 }",
  ]) {
    assert.ok(
      manualRecovery.some((pattern) => {
        return pattern.test(source);
      }),
      source,
    );
  }
  for (const source of [
    'ably.connection.once("connected", ready)',
    "await channel.attach()",
    "await channel.presence.subscribe(refresh)",
  ]) {
    assert.ok(
      manualRecovery.every((pattern) => {
        return !pattern.test(source);
      }),
      source,
    );
  }
});

await test("Ably adapters delegate reconnection and continuity to the SDK", () => {
  for (const file of [
    "src/lib/ably-auth.ts",
    "src/lib/ably-realtime.ts",
    "src/signals/realtime.ts",
  ]) {
    const source = readFileSync(path.join(root, file), "utf8");
    for (const pattern of manualRecovery) {
      const match = pattern.exec(source);
      if (match) {
        const line = source.slice(0, match.index).split("\n").length;
        assert.fail(
          `${file}:${line} Leave ${match[0]} to the Ably SDK. See ${guide}.`,
        );
      }
    }
  }
});
