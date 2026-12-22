import {
  ActionError,
  bytesToBase64,
  check,
  decode,
  maxFile,
  newScope,
  safeName,
  text,
} from "./common.js";
import { catalog, edits, describeChange, performCatalog } from "./catalog.js";
import { pages, performPage } from "./pages.js";
import { files, performFile, reviewFile } from "./files.js";

const operations = {
  "capabilities.get": "",
  "task.name": "name",
  "task.status": "",
  "task.handoff": "",
  "task.resume": "",
  "task.finish": "",
  "task.stop": "",
  "tabs.release": "tab",
  notify: "",
  "clipboard.write": "text",
  "clipboard.read": "",
  ...pages,
  ...files,
  ...catalog,
};
const reviews = [
  "history.search",
  "sessions.recent",
  "topSites.list",
  "dialog.respond",
  "uploads.attach",
  "downloads.deliver",
  "downloads.save",
  "assets.bundle",
  "media.save",
  "changes.apply",
  ...Object.keys(catalog).filter((op) => op.startsWith("bookmarks.")),
  ...Object.keys(edits),
];
function validate(op, args) {
  check(
    typeof op === "string" && Object.hasOwn(operations, op),
    "Unsupported operation. Check capabilities.get.",
  );
  check(args && typeof args === "object" && !Array.isArray(args));
  const fields = operations[op].split(" ").filter(Boolean);
  check(fields.every((k) => k.endsWith("?") || Object.hasOwn(args, k)));
  check(
    Object.keys(args).every(
      (k) => fields.includes(k) || fields.includes(k + "?"),
    ),
  );
}

async function review(job) {
  const { ctx, op, args: a } = job;
  if (Object.hasOwn(edits, op))
    return { detail: await describeChange(ctx, op, a) };
  if (Object.hasOwn(files, op)) return reviewFile(ctx, op, a);
  if (op === "dialog.respond") {
    const b = await ctx.bound(a.tab);
    check(b.dialog && typeof a.accept === "boolean");
    ctx.reviewedDialog = b.dialog;
    return {
      detail:
        (a.accept ? "Accept" : "Dismiss") +
        " " +
        b.dialog.type +
        " · " +
        b.dialog.origin,
    };
  }
  if (op === "history.search") {
    return {
      detail:
        "Search history for “" +
        safeName(text(a.query)) +
        "”\n" +
        (a.from ? text(a.from, 48) : "Previous 24 hours") +
        " → " +
        (a.until ? text(a.until, 48) : "now") +
        " · Up to " +
        (a.limit ?? 10) +
        " results",
    };
  }
  return {
    detail: a.query
      ? "Search for “" + safeName(text(a.query)) + "”"
      : "Share the requested titles and sites with your agent.",
  };
}

async function perform(job) {
  const { ctx, op, args: a, upload } = job;
  const scope = ctx.scope;
  if (Object.hasOwn(edits, op)) {
    check(
      job.review.detail === (await describeChange(ctx, op, a)),
      "Targets changed. Review them again.",
    );
    ctx.check();
  }
  switch (op) {
    case "capabilities.get": {
      const granted = await chrome.permissions.getAll();
      return {
        protocol: 2,
        version: chrome.runtime.getManifest().version,
        operations,
        reviewInPanel: [...new Set(reviews)],
        granted,
        missing: chrome.runtime
          .getManifest()
          .permissions.filter((p) => !granted.permissions.includes(p)),
        limits: {
          fileBytes: maxFile,
          tabs: 8,
          assetBundle: 8,
          referenceSeconds: 600,
        },
        usage: [
          "Fields ending in ? are optional. Use browser use --tab to hold a tab for input, uploads, viewport, dialogs, logs and network.policy.",
          "Read access requires Chrome site access. Open extension settings to allow a site.",
          "Use tab IDs from tabs.search. Use ref for tabs.create and bookmarks.create. Use tabs arrays for tab edits.",
          "Use selector (tag, .class or #id), role, text and zero-based index for elements. For subframes use frame from page.frames.",
          "Use element.openBackground on a held tab to open a plain HTTP(S) link without firing click handlers. Plain new-tab links also open in the background on click. After agent-browser click, task.status opened lists the last verified result per held source. Use browser use --tab on its tab ID. Inspect uncertain outcomes without replaying.",
          "Use --out for screenshots, content.export (text or pdf), downloads.deliver and assets.bundle (JSON). Pick a field with uploads.choose, then attach with --file.",
          "Use network.policy block with image, media or font. An empty array restores loading. Clipboard and logs are task-local.",
        ],
      };
    }
    case "changes.preview": {
      validate(a.op, a.args);
      const detail = await describeChange(ctx, a.op, a.args);
      return {
        op: a.op,
        detail,
        preview: scope.save("preview", { ...a, detail }),
      };
    }
    case "changes.list":
      return { items: scope.audit.slice() };
    case "task.status":
      return {
        name: scope.name,
        paused: !!scope.paused,
        held: ctx.held(),
        opened: ctx.opened(),
        changes: scope.audit.length,
      };
    case "task.name":
      scope.name = safeName(text(a.name, 80));
      return { name: scope.name };
    case "task.handoff":
      scope.paused = true;
      await ctx.detach();
      return { paused: true };
    case "task.resume":
      check(!scope.paused, "Resume in the extension first.");
      return { paused: false };
    case "task.stop":
    case "task.finish":
      await ctx.detach();
      return { released: true };
    case "tabs.release":
      return ctx.releaseTab(a.tab);
    case "notify":
      await chrome.notifications.create({
        type: "basic",
        iconUrl: "icon.png",
        title: "Okou",
        message: "Open the Okou side panel to check your browser task.",
      });
      return { requested: true };
    case "clipboard.write":
      scope.clipboard = text(a.text, 24000);
      return { written: true };
    case "clipboard.read":
      return { text: scope.clipboard };
  }
  if (Object.hasOwn(catalog, op)) return performCatalog(ctx, op, a);
  if (Object.hasOwn(pages, op)) return performPage(ctx, op, a);
  return performFile(ctx, op, a, upload);
}

function output(job, offset) {
  const { bytes, mime } = job.file;
  check(
    offset === job.offset && bytes.length <= maxFile,
    "Invalid or oversized transfer.",
  );
  const block = bytes.subarray(offset, offset + 384 * 1024);
  job.offset += block.length;
  return {
    chunk: bytesToBase64(block),
    offset,
    ...(job.offset === bytes.length
      ? { result: { size: bytes.length, mime } }
      : { next: "read" }),
  };
}

async function advance(job, message) {
  const { ctx, op, args } = job;
  ctx.check();
  if (job.file) return output(job, message.offset);
  if (job.review) {
    check(!job.denied, "Request declined in Chrome.");
    if (!job.approved) return { next: "approve" };
  }
  if (op === "uploads.attach" && !job.running) {
    if (!job.upload) {
      job.upload = new Uint8Array(args.file.size);
      return { next: "write", offset: 0 };
    }
    check(
      message.offset === job.offset &&
        typeof message.chunk === "string" &&
        message.chunk.length <= 49152,
    );
    const block = decode(message.chunk);
    check(block.length > 0 && job.offset + block.length <= job.upload.length);
    job.upload.set(block, job.offset);
    job.offset += block.length;
    if (job.offset < job.upload.length)
      return { next: "write", offset: job.offset };
  }
  if (!job.running) {
    // Poll the same operation instead of reissuing a slow command.
    job.running = perform(job).then(
      (result) => {
        job.result = result;
      },
      (error) => {
        job.error = error;
      },
    );
  }
  await Promise.race([
    job.running,
    new Promise((resolve) => setTimeout(resolve, 250)),
  ]);
  ctx.check();
  if (job.error) throw job.error;
  if (!job.result) return { next: "wait" };
  if (job.result.bytes instanceof Uint8Array) {
    job.file = job.result;
    job.offset = 0;
    return output(job, 0);
  }
  return { result: job.result };
}

export function actionManager(worker) {
  const jobs = new Map();
  const scopes = new Map();
  const completed = new Map();
  function pending() {
    return [...jobs.values()].filter(
      (j) => j.review && !j.approved && !j.denied,
    );
  }
  function refresh() {
    const count = pending().length;
    void chrome.action.setBadgeText({ text: count ? String(count) : "" });
    worker.status();
  }
  function release(id) {
    if (jobs.delete(id)) refresh();
  }
  function stop(run) {
    for (const [id, job] of jobs) if (!run || run === job.run) jobs.delete(id);
    for (const [id, item] of completed)
      if (!run || run === item.run) completed.delete(id);
    if (run) scopes.delete(run);
    else scopes.clear();
    refresh();
  }
  function prune() {
    for (const [run, scope] of scopes) {
      if (scope.lastUse + 600000 < Date.now() && !worker.held(run).length)
        stop(run);
    }
  }
  function permitted(run) {
    return !scopes.get(run)?.paused;
  }
  function register(run, group) {
    prune();
    const scope = scopes.get(run) ?? newScope();
    check(scopes.has(run) || scopes.size < 32, "Too many active tasks.");
    scope.group = group;
    scope.lastUse = Date.now();
    scopes.set(run, scope);
    return scope;
  }
  function create(message) {
    const { binding, run, op, args, group } = message;
    validate(op, args);
    check(
      run && binding && !jobs.has(binding) && jobs.size < 16,
      "Missing task or too many actions.",
    );
    const scope = register(run, group);
    const job = { binding, run, op, args, offset: 0, locked: true };
    const current = () => {
      check(jobs.get(binding) === job, "Request stopped.");
      check(
        permitted(run) ||
          [
            "task.status",
            "task.stop",
            "task.finish",
            "task.resume",
            "task.handoff",
          ].includes(op),
        "Task paused. Resume in Chrome.",
      );
    };
    job.ctx = {
      ...worker.context(run, current, (owner) => {
        if (op === "tabs.release") return;
        check(
          !job.owner || job.owner === owner,
          "Tab control changed. Review the target again.",
        );
        job.owner = owner;
      }),
      scope,
      check: current,
      completed(id, name) {
        if (completed.size >= 16)
          completed.delete(completed.keys().next().value);
        completed.set(id, { run, name });
      },
      detach() {
        for (const [id, item] of jobs)
          if (item !== job && item.run === run) release(id);
        return worker.detach(run);
      },
    };
    jobs.set(binding, job);
    refresh();
    return job;
  }
  async function prepare(job) {
    if (job.op === "changes.apply") {
      const saved = job.ctx.scope.get("preview", job.args.preview, true);
      check(
        saved.detail === (await describeChange(job.ctx, saved.op, saved.args)),
        "Preview expired. Inspect the targets again.",
      );
      job.op = saved.op;
      job.args = saved.args;
    }
    if (reviews.includes(job.op)) {
      job.review = await review(job);
      job.ctx.check();
      refresh();
    }
  }
  async function request(message) {
    const { binding } = message;
    let job;
    try {
      if (message.kind === "action") {
        job = create(message);
        await prepare(job);
      } else {
        job = jobs.get(binding);
        check(job && !job.locked, "Request expired or already complete.");
      }
      job.locked = true;
      job.ctx.scope.lastUse = Date.now();
      const result = await advance(job, message);
      job.locked = false;
      if (!result.next) {
        const { scope } = job.ctx;
        if (Object.hasOwn(edits, job.op)) {
          scope.audit.push({
            op: job.op,
            time: Date.now(),
            count: job.args.tabs?.length ?? 1,
          });
          if (scope.audit.length > 100) scope.audit.shift();
        }
        if (
          !job.op.startsWith("task.") &&
          !["changes.list", "capabilities.get"].includes(job.op)
        )
          scope.last = job.op;
        release(binding);
        if (["task.stop", "task.finish"].includes(job.op)) stop(job.run);
      }
      return result;
    } catch (error) {
      release(binding);
      return {
        error:
          error instanceof ActionError
            ? error.message
            : "Action unavailable. Check the outcome before proceeding.",
      };
    }
  }
  async function panel(m) {
    if (m.kind === "decision") {
      const job = pending().find((j) => j.binding === m.id);
      if (!job) return;
      if (m.approve === true) {
        if (job.review.choose) {
          check(
            typeof m.data === "string" &&
              m.data.length <= Math.ceil(maxFile / 3) * 4,
          );
          job.upload = decode(m.data);
          check(job.upload.length === job.review.choose.size);
        }
        job.approved = true;
      } else job.denied = true;
      refresh();
    }
    if (m.kind === "resume" && scopes.has(m.run))
      scopes.get(m.run).paused = false;
    if (m.kind === "stopTask" && scopes.has(m.run)) {
      stop(m.run);
      await worker.detach(m.run);
    }
  }
  return {
    request,
    release,
    unpin(owner) {
      for (const [id, job] of jobs) if (job.owner === owner) release(id);
    },
    stop,
    permitted,
    register,
    panel,
    prune,
    active: () => jobs.size,
    state: () => ({
      pending: pending().map((j) => ({
        id: j.binding,
        op: j.op,
        ...j.review,
        run: j.run,
      })),
      tasks: [...scopes].map(([run, s]) => ({
        run,
        group: s.group,
        name: s.name,
        paused: !!s.paused,
        last: s.last,
        changes: s.audit.length,
        held: worker.held(run).length,
      })),
      downloads: [...completed].map(([id, d]) => ({ id, name: d.name })),
    }),
  };
}
