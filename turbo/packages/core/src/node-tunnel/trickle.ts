import { LABEL, STUN, type AnswerNode } from "./webrtc";

// The host gathered the offer before this session. An agreed channel ID
// gives both sides a channel before the DTLS handshake completes.
export function answerNode(url: string): ReturnType<AnswerNode> {
  const peer = new RTCPeerConnection({ iceServers: [{ urls: STUN }] });
  const channel = peer.createDataChannel(LABEL, { negotiated: true, id: 0 });
  return {
    peer,
    channel,
    send: (data: Uint8Array<ArrayBuffer>) => {
      return channel.send(data);
    },
    async start({ signal, onStage, failed }) {
      const ws = new WebSocket(url);
      signal.addEventListener(
        "abort",
        () => {
          peer.onicecandidate = null;
          ws.close();
        },
        { once: true },
      );
      ws.addEventListener("close", failed);
      ws.addEventListener("error", failed);
      let count = 0;
      const send = (frame: object) => {
        if (signal.aborted) return;
        if (ws.readyState !== WebSocket.OPEN || count >= 128) {
          failed();
          return;
        }
        ws.send(JSON.stringify(frame));
        count++;
      };
      const accept = async (sdp: string) => {
        onStage?.("offer");
        await peer.setRemoteDescription({ type: "offer", sdp });
        signal.throwIfAborted();
        const answer = await peer.createAnswer();
        const pending: string[] = [];
        let sent = false;
        const candidate = (value: string) => {
          return send({ kind: "candidate", value });
        };
        peer.onicecandidate = ({ candidate: ice }) => {
          if (!ice) return;
          if (sent) candidate(ice.candidate);
          else pending.push(ice.candidate);
        };
        await peer.setLocalDescription(answer);
        signal.throwIfAborted();
        send({ kind: "answer", value: answer.sdp });
        sent = true;
        onStage?.("answer");
        for (const value of pending) candidate(value);
      };
      ws.addEventListener(
        "message",
        ({ data }) => {
          if (typeof data !== "string" || signal.aborted) {
            failed();
            return;
          }
          void accept(data).catch(failed);
        },
        { once: true },
      );
    },
  };
}
