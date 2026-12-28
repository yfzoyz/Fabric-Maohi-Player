// gf-bridge: WebSocket bridge between vless-ws clients and a Maohi agent
// behind NAT. Agent keeps one outbound WS to /agent; clients connect to
// /vless-argo. Frames on the agent socket: [type:1][streamId:4 BE][payload]
// type 1=open (payload=early data), 2=data, 3=close.

export class Bridge {
  constructor(ctx, env) {
    this.ctx = ctx;
    this.env = env;
  }

  agentSocket() {
    const socks = this.ctx.getWebSockets("agent");
    return socks.length ? socks[socks.length - 1] : null;
  }

  clientSocket(id) {
    const socks = this.ctx.getWebSockets("client:" + id);
    return socks.length ? socks[0] : null;
  }

  frame(type, id, payload) {
    const buf = new Uint8Array(5 + payload.length);
    buf[0] = type;
    new DataView(buf.buffer).setUint32(1, id);
    buf.set(payload, 5);
    return buf;
  }

  async fetch(request) {
    const url = new URL(request.url);
    if (request.headers.get("Upgrade") !== "websocket") {
      return new Response("gf-bridge ok", { status: 200 });
    }
    const pair = new WebSocketPair();
    const [client, server] = Object.values(pair);

    if (url.pathname === "/agent") {
      const key = request.headers.get("Authorization") || "";
      if (!this.env.BRIDGE_KEY || key !== "Bearer " + this.env.BRIDGE_KEY) {
        return new Response("unauthorized", { status: 401 });
      }
      const old = this.agentSocket();
      if (old) { try { old.close(1000, "replaced"); } catch (e) {} }
      this.ctx.acceptWebSocket(server, ["agent"]);
      server.serializeAttachment({ role: "agent" });
      return new Response(null, { status: 101, webSocket: client });
    }

    if (url.pathname === "/vless-argo") {
      const agent = this.agentSocket();
      if (!agent) return new Response("agent offline", { status: 503 });
      let id = (Math.random() * 0xffffffff) >>> 0;
      while (this.clientSocket(id)) id = (Math.random() * 0xffffffff) >>> 0;
      this.ctx.acceptWebSocket(server, ["client:" + id]);
      server.serializeAttachment({ role: "client", id });
      let early = new Uint8Array(0);
      const proto = request.headers.get("Sec-WebSocket-Protocol") || "";
      if (proto) {
        try {
          const b64 = proto.replace(/-/g, "+").replace(/_/g, "/");
          const bin = atob(b64 + "=".repeat((4 - b64.length % 4) % 4));
          early = Uint8Array.from(bin, (c) => c.charCodeAt(0));
        } catch (e) {}
      }
      try {
        agent.send(this.frame(1, id, early));
      } catch (e) {
        try { server.close(1011, "agent send failed"); } catch (e2) {}
      }
      const headers = {};
      if (proto) headers["Sec-WebSocket-Protocol"] = proto;
      return new Response(null, { status: 101, webSocket: client, headers });
    }

    return new Response("not found", { status: 404 });
  }

  async webSocketMessage(ws, message) {
    const att = ws.deserializeAttachment() || {};
    if (att.role === "agent") {
      if (typeof message === "string") {
        if (message === "ping") { try { ws.send("pong"); } catch (e) {} }
        return;
      }
      // agent 一条消息可含多帧：[len:4 BE][frame]...
      const buf = new Uint8Array(message);
      let off = 0;
      while (off + 4 <= buf.length) {
        const len = new DataView(buf.buffer, buf.byteOffset + off).getUint32(0);
        off += 4;
        if (len < 5 || off + len > buf.length) break;
        const type = buf[off];
        const id = new DataView(buf.buffer, buf.byteOffset + off + 1).getUint32(0);
        const target = this.clientSocket(id);
        if (target) {
          if (type === 2) {
            try { target.send(buf.slice(off + 5, off + len)); } catch (e) {}
          } else if (type === 3) {
            try { target.close(1000, "closed by agent"); } catch (e) {}
          }
        }
        off += len;
      }
      return;
    }
    if (att.role === "client") {
      const agent = this.agentSocket();
      if (!agent) { try { ws.close(1011, "agent offline"); } catch (e) {} return; }
      const payload = typeof message === "string"
        ? new TextEncoder().encode(message) : new Uint8Array(message);
      try { agent.send(this.frame(2, att.id, payload)); } catch (e) {}
    }
  }

  async webSocketClose(ws) {
    const att = ws.deserializeAttachment() || {};
    if (att.role === "client") {
      const agent = this.agentSocket();
      if (agent) {
        try { agent.send(this.frame(3, att.id, new Uint8Array(0))); } catch (e) {}
      }
    } else if (att.role === "agent") {
      for (const sock of this.ctx.getWebSockets()) {
        const a = sock.deserializeAttachment() || {};
        if (a.role === "client") {
          try { sock.close(1011, "agent disconnected"); } catch (e) {}
        }
      }
    }
  }

  async webSocketError(ws) {
    await this.webSocketClose(ws);
  }
}

export default {
  async fetch(request, env) {
    const id = env.BRIDGE.idFromName("main");
    return env.BRIDGE.get(id).fetch(request);
  },
};
