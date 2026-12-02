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

// deviceId -> { id, rawName, name, socket, paused, touch, cameraMode, audioInMode, latestFrame, latestCameraFrame, viewers, connectedAt }
const devices = new Map();
const allViewers = new Set();
const pendingFsCalls = new Map();

function safeSendText(ws, text) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(text);
  }
}

function broadcastToDeviceViewersText(device, text) {
  if (!device) return;
  for (const viewer of device.viewers) {
    safeSendText(viewer, text);
  }
}

function broadcastToDeviceViewersBinary(device, data) {
  if (!device) return;
  for (const viewer of device.viewers) {
    if (viewer.readyState !== WebSocket.OPEN) continue;
    if (viewer.bufferedAmount > MAX_VIEWER_BUFFER_BYTES) continue;
    viewer.send(data, { binary: true });
  }
}

function getDeviceSummaries() {
  return [...devices.values()]
    .filter((d) => d.socket && d.socket.readyState === WebSocket.OPEN)
    .map((d) => ({
      id: d.id,
      name: d.name,
      screenSharing: Boolean(d.screenSharing),
      paused: d.paused,
      touch: d.touch,
      cameraMode: d.cameraMode,
      audioInMode: d.audioInMode,
      viewers: d.viewers.size,
      connectedAt: d.connectedAt,
    }))
    .sort((a, b) => a.name.localeCompare(b.name));
}

function broadcastDevicesList() {
  const payload = JSON.stringify({
    type: "devices",
    devices: getDeviceSummaries(),
  });
  for (const viewer of allViewers) {
    safeSendText(viewer, payload);
  }
}

function ensureUniqueDeviceName(deviceId, rawName) {
  const base =
    String(rawName || "Android Device")
      .replace(/\s+/g, " ")
      .trim()
      .slice(0, 48) || "Android Device";
  const taken = new Set();
  for (const d of devices.values()) {
    if (d.id !== deviceId && d.socket && d.socket.readyState === WebSocket.OPEN) {
      taken.add(d.name.toLowerCase());
    }
  }
  if (!taken.has(base.toLowerCase())) {
    return base;
  }
  let idx = 2;
  while (taken.has(`${base} (${idx})`.toLowerCase())) {
    idx += 1;
  }
  return `${base} (${idx})`;
}

function findDeviceByKey(key) {
  if (!key) return null;
  const direct = devices.get(key);
  if (direct && direct.socket && direct.socket.readyState === WebSocket.OPEN) {
    return direct;
  }
  const lower = String(key).trim().toLowerCase();
  for (const d of devices.values()) {
    if (d.socket && d.socket.readyState === WebSocket.OPEN && d.name.toLowerCase() === lower) {
      return d;
    }
  }
  return null;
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

function callDeviceFs(device, payload) {
  return new Promise((resolve, reject) => {
    if (!device || !device.socket || device.socket.readyState !== WebSocket.OPEN) {
      reject(new Error("Selected device is not connected to relay"));
      return;
    }
    const id = crypto.randomUUID();
    const timeoutMs = payload.op === "write" ? 60000 : 20000;
    const timer = setTimeout(() => {
      pendingFsCalls.delete(id);
      reject(new Error("Phone file request timed out"));
    }, timeoutMs);
    pendingFsCalls.set(id, { deviceId: device.id, resolve, reject, timer });
    safeSendText(device.socket, JSON.stringify({ type: "fs_req", id, ...payload }));
  });
}

function rejectPendingFsCallsForDevice(deviceId, reason) {
  for (const [id, entry] of pendingFsCalls.entries()) {
    if (entry.deviceId === deviceId) {
      clearTimeout(entry.timer);
      entry.reject(new Error(reason));
      pendingFsCalls.delete(id);
    }
  }
}

function resolveTargetDeviceForApi(parsedUrl, req) {
  const key = String(
    parsedUrl.searchParams.get("device") || req.headers["x-device-id"] || ""
  ).trim();
  const online = getDeviceSummaries();
  if (key) {
    const matched = findDeviceByKey(key);
    if (!matched) {
      return {
        errorStatus: 404,
        errorBody: { ok: false, error: `Device "${key}" is offline`, devices: online },
      };
    }
    return { device: matched };
  }
  if (online.length === 0) {
    return {
      errorStatus: 503,
      errorBody: { ok: false, error: "Phone is not connected to relay", devices: [] },
    };
  }
  if (online.length === 1) {
    return { device: devices.get(online[0].id) };
  }
  return {
    errorStatus: 400,
    errorBody: {
      ok: false,
      error: "Multiple devices connected — select a device first",
      devices: online,
    },
  };
}

async function handleFileApi(req, res, parsedUrl) {
  const urlPath = parsedUrl.pathname;

  if (req.method === "GET" && urlPath === "/api/devices") {
    sendJson(res, 200, { ok: true, devices: getDeviceSummaries() });
    return;
  }

  const resolved = resolveTargetDeviceForApi(parsedUrl, req);
  if (!resolved.device) {
    sendJson(res, resolved.errorStatus, resolved.errorBody);
    return;
  }
  const targetDevice = resolved.device;

  if (req.method === "POST" && urlPath === "/api/auth") {
    sendJson(res, 200, { ok: true, deviceId: targetDevice.id, name: targetDevice.name });
    return;
  }

  try {
    let rpcPayload = null;
    if (req.method === "GET" && urlPath === "/api/list") {
      rpcPayload = { op: "list", path: parsedUrl.searchParams.get("path") || "" };
    } else if (req.method === "GET" && urlPath === "/api/search") {
      rpcPayload = {
        op: "search",
        path: parsedUrl.searchParams.get("path") || "",
        q: parsedUrl.searchParams.get("q") || "",
      };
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

    const result = await callDeviceFs(targetDevice, rpcPayload);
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
    res.writeHead(200, {
      "Content-Type": "text/html; charset=utf-8",
      "Cache-Control": "no-store, no-cache, must-revalidate",
    });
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
    const online = getDeviceSummaries();
    sendJson(res, 200, {
      ok: true,
      phoneConnected: online.length > 0,
      deviceCount: online.length,
      devices: online,
      viewers: allViewers.size,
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
  const parsedUrl = new URL(request.url || "/", `http://${request.headers.host || "localhost"}`);
  const urlPath = parsedUrl.pathname;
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
      const requestedDevice = (parsedUrl.searchParams.get("device") || "").trim() || null;
      handleViewerConnection(ws, requestedDevice);
    }
  });
});

function detachViewerFromDevice(ws) {
  if (!ws.selectedDeviceId) return;
  const prev = devices.get(ws.selectedDeviceId);
  ws.selectedDeviceId = null;
  if (prev) {
    prev.viewers.delete(ws);
    if (prev.viewers.size === 0 && prev.socket && prev.socket.readyState === WebSocket.OPEN) {
      safeSendText(prev.socket, "NO_VIEWERS");
    }
  }
}

function attachViewerToDevice(ws, device) {
  if (!device || !device.socket || device.socket.readyState !== WebSocket.OPEN) return;
  if (ws.selectedDeviceId && ws.selectedDeviceId !== device.id) {
    detachViewerFromDevice(ws);
  }
  ws.selectedDeviceId = device.id;
  device.viewers.add(ws);

  safeSendText(
    ws,
    JSON.stringify({
      type: "selected",
      deviceId: device.id,
      name: device.name,
    })
  );
  safeSendText(ws, "AUTH_OK");
  if (!device.screenSharing) {
    safeSendText(ws, "SCREEN_IDLE");
  } else if (device.paused) {
    safeSendText(ws, "CAPTURE_PAUSED");
  } else {
    safeSendText(ws, device.touch ? "TOUCH_ON" : "TOUCH_OFF");
  }
  safeSendText(ws, `AUDIO_IN:${String(device.audioInMode || "off").toUpperCase()}`);
  safeSendText(
    ws,
    device.cameraMode && device.cameraMode !== "off"
      ? `CAMERA_ON:${device.cameraMode}`
      : "CAMERA_OFF"
  );
  if (device.latestFrame) {
    ws.send(device.latestFrame, { binary: true });
  }
  if (device.latestCameraFrame && device.cameraMode !== "off") {
    ws.send(device.latestCameraFrame, { binary: true });
  }
  safeSendText(device.socket, "VIEWER_JOINED");
}

function handlePhoneConnection(ws) {
  let device = null;
  console.log("[relay] Phone socket connected");

  ws.on("message", (data, isBinary) => {
    if (isBinary) {
      if (!device) return;
      const buf = Buffer.isBuffer(data) ? data : Buffer.from(data);
      if (buf.length === 0) return;
      const tag = buf[0];
      if (tag === 0x02) {
        device.latestCameraFrame = buf;
      } else if (tag !== 0x03) {
        device.latestFrame = buf;
      }
      broadcastToDeviceViewersBinary(device, buf);
      return;
    }

    const text = data.toString("utf8").trim();
    if (!device) {
      try {
        const msg = JSON.parse(text);
        if (msg.type === "hello") {
          const deviceId =
            String(msg.deviceId || "")
              .trim()
              .slice(0, 64) || `dev-${crypto.randomUUID().slice(0, 8)}`;
          const rawName = String(msg.name || "Android Device").trim() || "Android Device";
          const assignedName = ensureUniqueDeviceName(deviceId, rawName);

          const existing = devices.get(deviceId);
          const preservedViewers = existing ? existing.viewers : new Set();
          if (existing && existing.socket && existing.socket !== ws && existing.socket.readyState === WebSocket.OPEN) {
            existing.socket.close(1000, "Replaced by newer phone connection");
          }

          device = {
            id: deviceId,
            rawName,
            name: assignedName,
            socket: ws,
            screenSharing: msg.screenSharing !== false,
            paused: Boolean(msg.paused),
            touch: Boolean(msg.touch),
            cameraMode: "off",
            audioInMode: "off",
            latestFrame: existing ? existing.latestFrame : null,
            latestCameraFrame: null,
            viewers: preservedViewers,
            connectedAt: Date.now(),
          };
          devices.set(deviceId, device);
          console.log(
            `[relay] Registered "${device.name}" (${device.id}, total=${devices.size})`
          );

          safeSendText(
            ws,
            JSON.stringify({
              type: "registered",
              deviceId: device.id,
              name: device.name,
            })
          );

          // Notify previously attached viewers + waiting viewers pinned/auto-attaching
          for (const v of device.viewers) {
            attachViewerToDevice(v, device);
          }
          const onlineCount = getDeviceSummaries().length;
          for (const v of allViewers) {
            if (v.selectedDeviceId) continue;
            if (v.pinnedDeviceId && (v.pinnedDeviceId === device.id || v.pinnedDeviceId.toLowerCase() === device.name.toLowerCase())) {
              attachViewerToDevice(v, device);
            } else if (!v.pinnedDeviceId && onlineCount === 1) {
              attachViewerToDevice(v, device);
            }
          }

          safeSendText(ws, device.viewers.size > 0 ? "VIEWER_JOINED" : "NO_VIEWERS");
          broadcastDevicesList();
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

    if (text === "SCREEN_IDLE") {
      device.screenSharing = false;
      device.paused = false;
      device.latestFrame = null;
      broadcastToDeviceViewersText(device, text);
      broadcastDevicesList();
    } else if (text === "CAPTURE_PAUSED") {
      device.screenSharing = true;
      device.paused = true;
      broadcastToDeviceViewersText(device, text);
      broadcastDevicesList();
    } else if (text === "CAPTURE_RESUMED") {
      device.screenSharing = true;
      device.paused = false;
      broadcastToDeviceViewersText(device, text);
      broadcastDevicesList();
    } else if (text === "TOUCH_ON") {
      device.touch = true;
      broadcastToDeviceViewersText(device, text);
      broadcastDevicesList();
    } else if (text === "TOUCH_OFF") {
      device.touch = false;
      broadcastToDeviceViewersText(device, text);
      broadcastDevicesList();
    } else if (text.startsWith("CAMERA_ON:")) {
      device.cameraMode = text.slice("CAMERA_ON:".length) || "back";
      broadcastToDeviceViewersText(device, text);
      broadcastDevicesList();
    } else if (text === "CAMERA_OFF") {
      device.cameraMode = "off";
      device.latestCameraFrame = null;
      broadcastToDeviceViewersText(device, text);
      broadcastDevicesList();
    } else if (text.startsWith("AUDIO_IN:")) {
      device.audioInMode = text.slice("AUDIO_IN:".length).toLowerCase();
      broadcastToDeviceViewersText(device, text);
      broadcastDevicesList();
    } else {
      broadcastToDeviceViewersText(device, text);
    }
  });

  function cleanupPhone() {
    if (!device) return;
    const current = devices.get(device.id);
    if (!current || current.socket !== ws) return;
    devices.delete(device.id);
    rejectPendingFsCallsForDevice(device.id, "Phone disconnected from relay");
    console.log(`[relay] Disconnected "${device.name}" (${device.id}, remaining=${devices.size})`);
    for (const v of device.viewers) {
      v.selectedDeviceId = null;
      safeSendText(v, "PHONE_OFFLINE");
    }
    device.viewers.clear();
    broadcastDevicesList();
  }

  ws.on("close", cleanupPhone);
  ws.on("error", cleanupPhone);
}

function handleViewerConnection(ws, requestedDeviceKey) {
  ws.pinnedDeviceId = requestedDeviceKey;
  ws.selectedDeviceId = null;
  allViewers.add(ws);

  const online = getDeviceSummaries();
  safeSendText(
    ws,
    JSON.stringify({
      type: "devices",
      devices: online,
    })
  );

  if (requestedDeviceKey) {
    const matched = findDeviceByKey(requestedDeviceKey);
    if (matched) {
      attachViewerToDevice(ws, matched);
      broadcastDevicesList();
    } else {
      safeSendText(ws, "PHONE_OFFLINE");
    }
  } else if (online.length === 1) {
    attachViewerToDevice(ws, devices.get(online[0].id));
    broadcastDevicesList();
  } else if (online.length === 0) {
    safeSendText(ws, "PHONE_OFFLINE");
  } else {
    safeSendText(ws, "SELECT_DEVICE");
  }

  ws.on("message", (data, isBinary) => {
    if (isBinary) {
      const target = ws.selectedDeviceId ? devices.get(ws.selectedDeviceId) : null;
      if (target && target.socket && target.socket.readyState === WebSocket.OPEN) {
        target.socket.send(data, { binary: true });
      }
      return;
    }

    const text = data.toString("utf8").trim();
    if (text === "HELLO") return;
    if (text === "PING") {
      safeSendText(ws, "PONG");
      return;
    }

    if (text.startsWith("{")) {
      try {
        const msg = JSON.parse(text);
        if (msg.type === "select_device") {
          const wanted = String(msg.deviceId || "").trim();
          ws.pinnedDeviceId = wanted || null;
          detachViewerFromDevice(ws);
          const matched = findDeviceByKey(wanted);
          if (matched) {
            attachViewerToDevice(ws, matched);
          } else {
            safeSendText(ws, "PHONE_OFFLINE");
          }
          broadcastDevicesList();
          return;
        }
      } catch (_err) {
        // Fall through
      }
    }

    const target = ws.selectedDeviceId ? devices.get(ws.selectedDeviceId) : null;
    if (target && target.socket && target.socket.readyState === WebSocket.OPEN) {
      safeSendText(target.socket, text);
    } else {
      safeSendText(ws, "PHONE_OFFLINE");
    }
  });

  function onViewerGone() {
    allViewers.delete(ws);
    const hadDevice = Boolean(ws.selectedDeviceId);
    detachViewerFromDevice(ws);
    if (hadDevice) {
      broadcastDevicesList();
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
