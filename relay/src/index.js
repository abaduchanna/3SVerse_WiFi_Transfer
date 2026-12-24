// Blind relay for the "Internet" lane of 3SVerse WiFi Transfer.
//
// The PC keeps one WebSocket open while Internet transfer is switched on.
// The phone POSTs an encrypted request; the relay hands the bytes to the PC
// and returns the PC's encrypted answer. Everything is AES-256-GCM with a key
// both ends derive from the code shown on the PC. The relay only ever sees a
// hash of that code, and stores nothing.
//
//   GET  /v1/<room>/ws        PC: signalling + answers
//   POST /v1/<room>/rpc       phone: one encrypted request
//   GET  /v1/<room>/body/<n>  PC: pick up the request body
import { DurableObject } from "cloudflare:workers";

const MAX_BODY = 20 * 1024 * 1024;
const PICKUP_TIMEOUT = 30_000; // the PC must fetch the request
const UPLOAD_TIMEOUT = 480_000; // a slow phone may take this long to send it
const ANSWER_TIMEOUT = 100_000; // counted from the moment the PC has all of it
const PING_LIMIT = 100_000; // the PC pings every 25 s
const fail = (status, error) => Response.json({ ok: false, error }, { status });

export default {
  async fetch(req, env) {
    const m = new URL(req.url).pathname.match(/^\/v1\/([0-9a-f]{64})\/(ws|rpc|body\/[0-9a-f-]{36})$/);
    if (!m) return fail(404, "not found");
    if (req.method !== (m[2] === "rpc" ? "POST" : "GET")) return fail(405, "bad method");
    return env.ROOM.get(env.ROOM.idFromName(m[1])).fetch(req);
  },
};

export class Room extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.pending = new Map(); // n -> { body, answer }
    this.allowance = 0;
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  async fetch(req) {
    const [, , , kind, n] = new URL(req.url).pathname.split("/");
    if (kind === "ws") return this.connectPC(req);
    if (kind === "body") {
      const p = this.pending.get(n);
      if (!p?.body) return fail(404, "gone");
      const { readable, writable } = new FixedLengthStream(p.size);
      const body = p.body;
      p.body = null;
      p.wait(UPLOAD_TIMEOUT);
      this.ctx.waitUntil(body.pipeTo(writable).then(() => p.wait(ANSWER_TIMEOUT), () => p.answer(null)));
      return new Response(readable, { headers: { "Content-Type": "application/octet-stream" } });
    }
    return this.rpc(req);
  }

  connectPC(req) {
    if (req.headers.get("Upgrade") !== "websocket") return fail(426, "websocket only");
    for (const old of this.ctx.getWebSockets()) old.close(4000, "replaced");
    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server);
    server.serializeAttachment(Date.now());
    return new Response(null, { status: 101, webSocket: client });
  }

  async rpc(req) {
    const size = Number(req.headers.get("Content-Length"));
    if (!(size > 0 && size <= MAX_BODY)) return fail(413, "bad size");
    const pc = this.ctx.getWebSockets().find((w) => w.readyState === WebSocket.OPEN);
    // a PC that went to sleep leaves an open socket without pings
    const seen = pc && Math.max(pc.deserializeAttachment() ?? 0, this.ctx.getWebSocketAutoResponseTimestamp(pc)?.getTime() ?? 0);
    if (!pc || Date.now() - seen > PING_LIMIT) return fail(503, "pc offline");
    // The account's daily request quota is shared with other services, so the
    // relay takes its share in blocks from one counter and stops at the cap.
    if (this.allowance <= 0) {
      const granted = await this.env.BUDGET.get(this.env.BUDGET.idFromName("day")).take(50);
      if (!granted) return fail(429, "daily internet limit reached");
      this.allowance += granted;
    }
    this.allowance--;

    const n = crypto.randomUUID();
    let timer;
    const answer = new Promise((resolve) => {
      const wait = (ms) => {
        clearTimeout(timer);
        if (this.pending.has(n)) timer = setTimeout(() => resolve(null), ms);
      };
      this.pending.set(n, { body: req.body, size, answer: resolve, wait });
      wait(PICKUP_TIMEOUT);
    });
    try {
      pc.send(n);
      const data = await answer;
      return data ? new Response(data, { headers: { "Content-Type": "application/octet-stream" } }) : fail(504, "pc did not answer");
    } catch {
      return fail(502, "relay error");
    } finally {
      clearTimeout(timer);
      this.pending.delete(n);
    }
  }

  // PC answer: 36 bytes of request id, then the encrypted response.
  webSocketMessage(ws, msg) {
    if (typeof msg === "string" || msg.byteLength < 36) return;
    const n = new TextDecoder().decode(msg.slice(0, 36));
    this.pending.get(n)?.answer(msg.slice(36));
  }

  webSocketClose() {
    if (this.ctx.getWebSockets().some((w) => w.readyState === WebSocket.OPEN)) return;
    for (const p of this.pending.values()) p.answer(null);
  }
}

export class Budget extends DurableObject {
  async take(count) {
    const day = new Date().toISOString().slice(0, 10);
    const s = (await this.ctx.storage.get("s")) ?? { day, used: 0 };
    if (s.day !== day) Object.assign(s, { day, used: 0 });
    if (s.used + count > Number(this.env.DAILY_CALLS)) return 0;
    s.used += count;
    await this.ctx.storage.put("s", s);
    return count;
  }
}
