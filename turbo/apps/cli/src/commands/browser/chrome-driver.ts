import { WebSocket } from "ws";
import {
  array,
  base64,
  boolean,
  type infer as Infer,
  literal,
  number,
  object,
  record,
  strictObject,
  string,
  unknown as unknownValue,
  uuid,
} from "zod";

// Protocol 2 predates virtual form commits and the upstream CLI probes.
// Do not expose an older binding to a client that could silently save stale data.
export const chromePageBinding = object({
  origin: string(),
  background: boolean(),
  pageDriver: literal(1),
  safeFormEnter: boolean().optional(),
});

const command = object({
  id: number().int(),
  sessionId: string().optional(),
  method: string(),
  params: record(string(), unknownValue()).default({}),
});
const response = object({
  result: unknownValue().optional(),
  error: string().optional(),
  closed: boolean().optional(),
});

const blockSize = 384 * 1024;
const snapshotChunk = strictObject({
  snapshotId: uuid(),
  offset: number().int().nonnegative(),
  total: number()
    .int()
    .positive()
    .max(16 * 1024 * 1024),
  chunk: string().max(512 * 1024),
  done: boolean(),
});
const snapshot = strictObject({ nodes: array(unknownValue()) });
const screenshot = strictObject({ data: base64() });
type Exchange = (request: unknown) => Promise<unknown>;

// Protocol 2 extensions that predate chunking ignore the opt-in. The first
// exchange still returns a normal CDP result for every small snapshot.
async function exchangeCommand(
  exchange: Exchange,
  method: string,
  params: Record<string, unknown>,
): Promise<Infer<typeof response>> {
  const image = method === "Page.captureScreenshot";
  if (!image && method !== "Accessibility.getFullAXTree")
    return response.parse(await exchange({ method, params }));

  const invalid = { error: "SNAPSHOT_INVALID" };
  let raw = await exchange({
    method,
    params: { ...(image ? params : {}), okouSnapshotChunks: true },
  });
  let transfer: { id: string; bytes: Buffer } | undefined;
  let offset = 0;
  for (;;) {
    const reply = response.parse(raw);
    if (reply.error || reply.closed) return reply;
    if (!transfer && reply.result !== undefined) return reply;
    const part = snapshotChunk.safeParse(raw);
    if (!part.success) return invalid;
    const { snapshotId, total, chunk, done } = part.data;
    if (part.data.offset !== offset) return invalid;
    transfer ??= { id: snapshotId, bytes: Buffer.alloc(total) };
    if (transfer.id !== snapshotId || transfer.bytes.length !== total)
      return invalid;
    const block = Buffer.from(chunk, "base64");
    if (
      block.length !== Math.min(blockSize, total - offset) ||
      block.toString("base64") !== chunk
    )
      return invalid;
    block.copy(transfer.bytes, offset);
    offset += block.length;
    if (done !== (offset === total)) return invalid;
    if (done) {
      try {
        const text = new TextDecoder("utf-8", { fatal: true }).decode(
          transfer.bytes,
        );
        return {
          result: (image ? screenshot : snapshot).parse(JSON.parse(text)),
        };
      } catch {
        return invalid;
      }
    }
    raw = await exchange({
      method: "Okou.readSnapshotChunk",
      params: { snapshotId, offset },
    });
  }
}

// Never expose arbitrary debugger errors, which can contain private page data.
function driverError(reason?: string) {
  switch (reason) {
    case "FORM_ENTER_UNSUPPORTED":
      return "Enter was not sent to this form. Inspect the page. Only click a specific control if the requested action is clear.";
    case "ENTER_UNCONFIRMED":
      return "Enter delivery unconfirmed. Inspect the page and do not replay Enter or submit again.";
    case "CLICK_UNCONFIRMED":
      return "Click delivery unconfirmed. Inspect the page and do not replay the click.";
    case "CHECK_UNCONFIRMED":
      return "Checked state unconfirmed after clicking. Inspect the page and do not replay the click.";
    case "CLICK_BLOCKED":
      return "Click blocked before dispatch. Check the target and any focused field or user edits before continuing.";
    case "NAVIGATION_PENDING":
      return "Navigation in progress. Wait for a fresh snapshot before interacting. Do not replay the click.";
    case "NUMBER_REQUIRES_FILL":
      return "Cannot append to a number field. Use fill with the complete number if replacing the value is intended.";
    case "INVALID_NUMBER":
      return "Invalid number. Supply a complete number.";
    case "NUMBER_CHANGED":
      return "Number changed during input. Check the page before continuing.";
    case "SNAPSHOT_TOO_LARGE":
      return "SNAPSHOT_TOO_LARGE. The snapshot or screenshot exceeds 16 MiB.";
    case "SNAPSHOT_EXPIRED":
      return "SNAPSHOT_EXPIRED. Check the page and take a fresh snapshot.";
    case "SNAPSHOT_INVALID":
      return "SNAPSHOT_INVALID. Discarded an incomplete or invalid snapshot.";
    case "Response exceeds the Chrome message limit":
      return "The response exceeds the Chrome message limit. Check the extension version.";
    default:
      return "Action unavailable. Check the current page and do not replay uncertain input.";
  }
}

const localSession = "okou-page";
const targetId = "okou-target";
const maxPending = 64;

// agent-browser 0.45.1 sends only backendNodeId for optional snapshot hints
// and URLs. Ref operations also specify an object group or execution context.
const snapshotLookup = strictObject({ backendNodeId: number().int() });

// One driver sees one virtual target. Chrome never listens on a debugging
// port. The extension independently validates every operation on its tab.
export function connectChromeDriver(
  ws: WebSocket,
  binding: Infer<typeof chromePageBinding>,
  exchange: Exchange,
) {
  let attached = false;
  let location = binding.origin;
  const page = () => {
    return {
      targetId,
      type: "page",
      url: location,
      title: "",
      attached,
      canAccessOpener: false,
    };
  };
  function emit(method: string, params: unknown, sessionId?: string) {
    ws.send(JSON.stringify({ method, params, sessionId }));
  }
  function reject(
    { id, sessionId }: Infer<typeof command>,
    message = driverError(),
  ) {
    const payload = JSON.stringify({
      id,
      sessionId,
      error: { code: -32000, message },
    });
    // A client that stops reading must not turn immediate errors into an
    // unbounded outbound queue. Resume intake once this reply has flushed.
    if (!ws.bufferedAmount || ws.isPaused) return ws.send(payload);
    ws.pause();
    ws.send(payload, () => {
      ws.resume();
    });
  }
  async function dispatch(request: Infer<typeof command>) {
    const { id, method, params, sessionId } = request;
    const reply = (result: unknown) => {
      return ws.send(JSON.stringify({ id, sessionId, result }));
    };
    if (method === "Browser.getVersion")
      return reply({
        protocolVersion: "1.3",
        product: "Chrome",
        userAgent: "Okou Chrome Extension",
        revision: "",
        jsVersion: "",
      });
    if (method === "Target.getTargets") return reply({ targetInfos: [page()] });
    if (method === "Target.getTargetInfo") return reply({ targetInfo: page() });
    if (method === "Target.getBrowserContexts")
      return reply({ browserContextIds: [] });
    if (method === "Target.setDiscoverTargets") {
      if (params.discover) emit("Target.targetCreated", { targetInfo: page() });
      return reply({});
    }
    if (method === "Target.attachToTarget" && params.targetId === targetId) {
      if (!attached) {
        attached = true;
        emit("Target.attachedToTarget", {
          targetInfo: page(),
          sessionId: localSession,
          waitingForDebugger: false,
        });
      }
      return reply({ sessionId: localSession });
    }
    if (method === "Target.detachFromTarget" || method === "Browser.close") {
      reply({});
      ws.close();
      return;
    }
    if (!attached || sessionId !== localSession) return reject(request);
    if (
      [
        "Target.setAutoAttach",
        "Runtime.runIfWaitingForDebugger",
        "Network.enable",
      ].includes(method)
    )
      return reply({});
    if (["WebMCP.enable", "Okou.readSnapshotChunk"].includes(method))
      return reject(request);
    const result = await exchangeCommand(exchange, method, params);
    if (result.error || result.closed) {
      reject(request, driverError(result.error));
      if (result.closed) ws.close();
      return;
    }
    if (method === "Page.navigate") {
      const { committed, ...navigation } = object({
        committed: object({
          id: string(),
          url: string(),
          loaderId: string(),
        }).passthrough(),
      })
        .passthrough()
        .parse(result.result);
      location = committed.url;
      reply(navigation);
      emit("Target.targetInfoChanged", { targetInfo: page() });
      emit(
        "Page.frameNavigated",
        { frame: committed, type: "Navigation" },
        sessionId,
      );
      emit(
        "Page.domContentEventFired",
        { timestamp: performance.now() / 1000 },
        sessionId,
      );
      emit(
        "Page.loadEventFired",
        { timestamp: performance.now() / 1000 },
        sessionId,
      );
      emit("Page.frameStoppedLoading", { frameId: committed.id }, sessionId);
      return;
    }
    reply(result.result);
  }
  let queue = Promise.resolve();
  let queued = 0;
  ws.on("message", (data) => {
    if (ws.readyState !== WebSocket.OPEN) return;
    let request: Infer<typeof command>;
    try {
      request = command.parse(JSON.parse(data.toString()));
    } catch {
      ws.terminate();
      return;
    }
    if (queued >= maxPending) {
      // CDP correlates replies by ID. Fail before dispatch, without queuing
      // more work or dropping the one-use connection and its accepted input.
      return reject(
        request,
        `Chrome command queue full (${maxPending} pending). Command not dispatched.`,
      );
    }
    // Older extensions guess a form's submitter. Only the extension knows
    // whether the virtual target belongs to a form, so block both key halves.
    if (
      request.method === "Input.dispatchKeyEvent" &&
      request.params.key === "Enter" &&
      !binding.safeFormEnter
    )
      return reject(
        request,
        "Enter was not sent. Update the Okou Chrome extension and reconnect before using Enter.",
      );
    // Avoid a round trip and a remote object for metadata the extension
    // deliberately withholds. The client still renders the filtered AX tree.
    if (
      request.method === "DOM.resolveNode" &&
      snapshotLookup.safeParse(request.params).success
    )
      return reject(request);
    queued++;
    queue = queue
      .then(async () => {
        if (ws.readyState === WebSocket.OPEN) await dispatch(request);
      })
      .catch(() => {
        ws.terminate();
      })
      .finally(() => {
        queued--;
      });
  });
}
