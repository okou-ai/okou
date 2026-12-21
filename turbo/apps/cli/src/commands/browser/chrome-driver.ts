import { WebSocket } from "ws";
import {
  boolean,
  number,
  object,
  record,
  string,
  unknown as unknownValue,
} from "zod";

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

const localSession = "okou-page";
const targetId = "okou-target";

// One driver sees one virtual target. Chrome never listens on a debugging
// port. The extension independently validates every operation on its tab.
export function connectChromeDriver(
  ws: WebSocket,
  origin: string,
  exchange: (request: unknown) => Promise<unknown>,
) {
  let attached = false;
  let location = origin;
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
  async function dispatch(raw: string) {
    const { id, method, params, sessionId } = command.parse(JSON.parse(raw));
    const reply = (result: unknown) => {
      return ws.send(JSON.stringify({ id, sessionId, result }));
    };
    const reject = () => {
      return ws.send(
        JSON.stringify({
          id,
          sessionId,
          error: {
            code: -32000,
            message:
              "Action unavailable. Check the current page and do not replay uncertain input.",
          },
        }),
      );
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
    if (!attached || sessionId !== localSession) return reject();
    if (
      [
        "Target.setAutoAttach",
        "Runtime.runIfWaitingForDebugger",
        "Network.enable",
      ].includes(method)
    )
      return reply({});
    if (method === "WebMCP.enable") return reject();
    const result = response.parse(await exchange({ method, params }));
    if (result.error || result.closed) {
      reject();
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
    if (++queued > 64) {
      ws.terminate();
      return;
    }
    queue = queue
      .then(async () => {
        if (ws.readyState === WebSocket.OPEN) await dispatch(data.toString());
      })
      .catch(() => {
        ws.terminate();
      })
      .finally(() => {
        queued--;
      });
  });
}
