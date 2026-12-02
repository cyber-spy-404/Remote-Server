const http = require("http");
const fs = require("fs");
const path = require("path");
const crypto = require("crypto");
const { WebSocketServer, WebSocket } = require("ws");

const PORT = Number(process.env.PORT || 8080);
const HOST = process.env.HOST || "0.0.0.0";
const PUBLIC_DIR = path.join(__dirname, "public");
const ASSETS_DIR = path.join(__dirname, "..", "app", "src", "main", "assets");
const INDEX_HTML_PATH = fs.existsSync(path.join(PUBLIC_DIR, "index.html"))
  ? path.join(PUBLIC_DIR, "index.html")
  : path.join(ASSETS_DIR, "index.html");
const FILES_HTML_PATH = fs.existsSync(path.join(PUBLIC_DIR, "files.html"))
  ? path.join(PUBLIC_DIR, "files.html")
  : path.join(ASSETS_DIR, "files.html");
const MAX_VIEWER_BUFFER_BYTES = 2 * 1024 * 1024;
const MAX_BODY_BYTES = 25 * 1024 * 1024;

let phoneSocket = null;
let phonePaused = false;
let phoneTouch = false;
let latestFrame = null;
const viewers = new Set();
const pendingFsCalls = new Map();

function safeSendText(ws, text) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(text);
  }
}

function broadcastToViewersText(text) {
  for (const viewer of viewers) {
    safeSendText(viewer, text);
  }
}

function broadcastToViewersBinary(data) {
  for (const viewer of viewers) {
    if (viewer.readyState !== WebSocket.OPEN) continue;
    if (viewer.bufferedAmount > MAX_VIEWER_BUFFER_BYTES) continue;
    viewer.send(data, { binary: true });
  }
}

function sendJson(res, status, obj) {
  res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
  res.end(JSON.stringify(obj));
}

function readRawBody(req, limitBytes = MAX_BODY_BYTES) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on("data", (chunk) => {
      total += chunk.length;
      if (total > limitBytes) {
        reject(new Error("Payload exceeds 25 MB limit; use direct LAN port 8081 for larger APKs"));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

function callPhoneFs(payload) {
  return new Promise((resolve, reject) => {
    if (!phoneSocket || phoneSocket.readyState !== WebSocket.OPEN) {
      reject(new Error("Phone is not connected to relay"));
      return;
    }
    const id = crypto.randomUUID();
    const timeoutMs = payload.op === "write" ? 60000 : 20000;
    const timer = setTimeout(() => {
      pendingFsCalls.delete(id);
      reject(new Error("Phone file request timed out"));
    }, timeoutMs);
    pendingFsCalls.set(id, { resolve, reject, timer });
    safeSendText(phoneSocket, JSON.stringify({ type: "fs_req", id, ...payload }));
  });
}

function rejectPendingFsCalls(reason) {
  for (const [id, entry] of pendingFsCalls.entries()) {
    clearTimeout(entry.timer);
    entry.reject(new Error(reason));
    pendingFsCalls.delete(id);
  }
}

async function handleFileApi(req, res, parsedUrl) {
  const urlPath = parsedUrl.pathname;
  if (!phoneSocket || phoneSocket.readyState !== WebSocket.OPEN) {
    sendJson(res, 503, { ok: false, error: "Phone is not connected to relay" });
    return;
  }

  if (req.method === "POST" && urlPath === "/api/auth") {
    sendJson(res, 200, { ok: true });
    return;
  }

  try {
    let rpcPayload = null;
    if (req.method === "GET" && urlPath === "/api/list") {
      rpcPayload = { op: "list", path: parsedUrl.searchParams.get("path") || "" };
    } else if (req.method === "GET" && urlPath === "/api/read") {
      rpcPayload = { op: "read", path: parsedUrl.searchParams.get("path") || "" };
    } else if (req.method === "POST" && urlPath === "/api/write") {
      const bodyBuf = await readRawBody(req);
      rpcPayload = {
        op: "write",
        path: parsedUrl.searchParams.get("path") || "",
        dataBase64: bodyBuf.toString("base64"),
      };
    } else if (req.method === "POST" && urlPath === "/api/mkdir") {
      rpcPayload = { op: "mkdir", path: parsedUrl.searchParams.get("path") || "" };
    } else if (req.method === "POST" && urlPath === "/api/rename") {
      const bodyBuf = await readRawBody(req, 64 * 1024);
      let parsedBody;
      try {
        parsedBody = JSON.parse(bodyBuf.toString("utf8"));
      } catch (_e) {
        sendJson(res, 400, { ok: false, error: "Invalid JSON body" });
        return;
      }
      rpcPayload = { op: "rename", from: parsedBody.from || "", to: parsedBody.to || "" };
    } else if (req.method === "DELETE" && urlPath === "/api/delete") {
      rpcPayload = { op: "delete", path: parsedUrl.searchParams.get("path") || "" };
    } else if (req.method === "POST" && urlPath === "/api/install") {
      rpcPayload = { op: "install", path: parsedUrl.searchParams.get("path") || "" };
    } else {
      sendJson(res, 404, { ok: false, error: "Unknown endpoint" });
      return;
    }

    const result = await callPhoneFs(rpcPayload);
    const status = Number(result.status || 200);
    if (result.dataBase64 && status === 200) {
      const bytes = Buffer.from(result.dataBase64, "base64");
      const safeName = String(result.fileName || "file").replace(/"/g, "_");
      res.writeHead(200, {
        "Content-Type": "application/octet-stream",
        "Content-Disposition": `attachment; filename="${safeName}"`,
        "Content-Length": bytes.length,
      });
      res.end(bytes);
      return;
    }
    res.writeHead(status, { "Content-Type": "application/json; charset=utf-8" });
    res.end(result.bodyJson || JSON.stringify({ ok: false, error: "Empty response from phone" }));
  } catch (err) {
    sendJson(res, 502, { ok: false, error: err.message });
  }
}

function serveHtmlFile(res, filePath, isHead) {
  fs.readFile(filePath, "utf8", (err, html) => {
    if (err) {
      res.writeHead(500, { "Content-Type": "text/plain; charset=utf-8" });
      res.end(isHead ? undefined : "Failed to load page: " + err.message);
      return;
    }
    res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
    res.end(isHead ? undefined : html);
  });
}

const server = http.createServer((req, res) => {
  const parsedUrl = new URL(req.url || "/", `http://${req.headers.host || "localhost"}`);
  const urlPath = parsedUrl.pathname;
  const isGetOrHead = req.method === "GET" || req.method === "HEAD";

  if (isGetOrHead && urlPath === "/") {
    serveHtmlFile(res, INDEX_HTML_PATH, req.method === "HEAD");
    return;
  }

  if (isGetOrHead && urlPath === "/files") {
    serveHtmlFile(res, FILES_HTML_PATH, req.method === "HEAD");
    return;
  }

  if (isGetOrHead && urlPath === "/health") {
    if (req.method === "HEAD") {
      res.writeHead(200, { "Content-Type": "application/json; charset=utf-8" });
      res.end();
      return;
    }
    sendJson(res, 200, {
      ok: true,
      phoneConnected: Boolean(phoneSocket && phoneSocket.readyState === WebSocket.OPEN),
      viewers: viewers.size,
    });
    return;
  }

  if (urlPath.startsWith("/api/")) {
    handleFileApi(req, res, parsedUrl);
    return;
  }

  res.writeHead(404, { "Content-Type": "text/plain; charset=utf-8" });
  res.end("Not Found");
});

const wss = new WebSocketServer({ noServer: true, maxPayload: 40 * 1024 * 1024 });

server.on("upgrade", (request, socket, head) => {
  const urlPath = (request.url || "/").split("?")[0];
  if (urlPath !== "/phone" && urlPath !== "/stream") {
    socket.destroy();
    return;
  }
  wss.handleUpgrade(request, socket, head, (ws) => {
    ws.isAlive = true;
    ws.on("pong", () => {
      ws.isAlive = true;
    });

    if (urlPath === "/phone") {
      handlePhoneConnection(ws);
    } else {
      handleViewerConnection(ws);
    }
  });
});

function handlePhoneConnection(ws) {
  if (phoneSocket && phoneSocket !== ws && phoneSocket.readyState === WebSocket.OPEN) {
    phoneSocket.close(1000, "Replaced by newer phone connection");
  }
  phoneSocket = ws;
  let registered = false;
  console.log("[relay] Phone socket connected");

  ws.on("message", (data, isBinary) => {
    if (isBinary) {
      if (!registered) return;
      latestFrame = data;
      broadcastToViewersBinary(data);
      return;
    }

    const text = data.toString("utf8").trim();
    if (!registered) {
      try {
        const msg = JSON.parse(text);
        if (msg.type === "hello") {
          phonePaused = Boolean(msg.paused);
          phoneTouch = Boolean(msg.touch);
          registered = true;
          console.log(`[relay] Phone registered (paused=${phonePaused}, touch=${phoneTouch})`);

          broadcastToViewersText("AUTH_OK");
          broadcastToViewersText(phonePaused ? "CAPTURE_PAUSED" : "CAPTURE_RESUMED");
          if (!phonePaused) {
            broadcastToViewersText(phoneTouch ? "TOUCH_ON" : "TOUCH_OFF");
          }
          safeSendText(ws, viewers.size > 0 ? "VIEWER_JOINED" : "NO_VIEWERS");
        }
      } catch (_err) {
        // Ignore invalid hello
      }
      return;
    }

    if (text.startsWith("{")) {
      try {
        const msg = JSON.parse(text);
        if (msg.type === "fs_res" && msg.id && pendingFsCalls.has(msg.id)) {
          const entry = pendingFsCalls.get(msg.id);
          clearTimeout(entry.timer);
          pendingFsCalls.delete(msg.id);
          entry.resolve(msg);
          return;
        }
      } catch (_err) {
        // Ignore malformed JSON
      }
    }

    if (text === "CAPTURE_PAUSED") {
      phonePaused = true;
      broadcastToViewersText(text);
    } else if (text === "CAPTURE_RESUMED") {
      phonePaused = false;
      broadcastToViewersText(text);
    } else if (text === "TOUCH_ON") {
      phoneTouch = true;
      broadcastToViewersText(text);
    } else if (text === "TOUCH_OFF") {
      phoneTouch = false;
      broadcastToViewersText(text);
    }
  });

  ws.on("close", () => {
    if (phoneSocket === ws) {
      phoneSocket = null;
      phonePaused = false;
      phoneTouch = false;
      latestFrame = null;
      rejectPendingFsCalls("Phone disconnected from relay");
      console.log("[relay] Phone disconnected");
      broadcastToViewersText("PHONE_OFFLINE");
    }
  });

  ws.on("error", () => {
    if (phoneSocket === ws) {
      phoneSocket = null;
      rejectPendingFsCalls("Phone relay socket error");
    }
  });
}

function handleViewerConnection(ws) {
  viewers.add(ws);

  if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN) {
    safeSendText(ws, "AUTH_OK");
    if (phonePaused) {
      safeSendText(ws, "CAPTURE_PAUSED");
    } else {
      safeSendText(ws, phoneTouch ? "TOUCH_ON" : "TOUCH_OFF");
    }
    if (latestFrame) {
      ws.send(latestFrame, { binary: true });
    }
    safeSendText(phoneSocket, "VIEWER_JOINED");
  } else {
    safeSendText(ws, "PHONE_OFFLINE");
  }

  ws.on("message", (data, isBinary) => {
    if (isBinary) return;
    const text = data.toString("utf8").trim();

    if (text === "HELLO") {
      return;
    }

    if (text === "PING") {
      safeSendText(ws, "PONG");
      return;
    }

    if (phoneSocket && phoneSocket.readyState === WebSocket.OPEN) {
      safeSendText(phoneSocket, text);
    } else {
      safeSendText(ws, "PHONE_OFFLINE");
    }
  });

  function onViewerGone() {
    viewers.delete(ws);
    if (viewers.size === 0 && phoneSocket && phoneSocket.readyState === WebSocket.OPEN) {
      safeSendText(phoneSocket, "NO_VIEWERS");
    }
  }

  ws.on("close", onViewerGone);
  ws.on("error", onViewerGone);
}

const heartbeat = setInterval(() => {
  for (const ws of wss.clients) {
    if (ws.isAlive === false) {
      ws.terminate();
      continue;
    }
    ws.isAlive = false;
    ws.ping();
  }
}, 20000);

server.on("close", () => clearInterval(heartbeat));

server.listen(PORT, HOST, () => {
  console.log(`[relay] Remote Support relay listening on http://localhost:${PORT}`);
});
