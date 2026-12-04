const PROJECT_ID = "parentaudioconnect";
const encoder = new TextEncoder();

function base64url(bytes) {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function readJsonRequest(request, maxBytes = 16 * 1024) {
  if (!request.headers.get("content-type")?.toLowerCase().includes("application/json")) {
    return { error: "Content-Type must be application/json", status: 415 };
  }
  const declaredLength = Number(request.headers.get("content-length") || 0);
  if (declaredLength > maxBytes) {
    return { error: "Request body is too large", status: 413 };
  }
  if (!request.body) return { error: "Request body is required", status: 400 };

  const reader = request.body.getReader();
  const decoder = new TextDecoder();
  let total = 0;
  let bodyText = "";
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel();
        return { error: "Request body is too large", status: 413 };
      }
      bodyText += decoder.decode(value, { stream: true });
    }
    bodyText += decoder.decode();
    return { data: JSON.parse(bodyText) };
  } catch (_) {
    return { error: "Invalid JSON request body", status: 400 };
  }
}

function jsonResponse(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "Content-Type": "application/json", "Cache-Control": "no-store" }
  });
}

async function createLiveKitToken(apiKey, apiSecret, uid, room, canPublish, canPublishData = canPublish) {
  const now = Math.floor(Date.now() / 1000);
  const header = { alg: "HS256", typ: "JWT" };
  const payload = {
    iss: apiKey, sub: uid, iat: now, nbf: now - 5, exp: now + 600,
    video: { roomJoin: true, room, canPublish, canSubscribe: true, canPublishData }
  };
  const unsigned = base64url(encoder.encode(JSON.stringify(header))) + "." +
    base64url(encoder.encode(JSON.stringify(payload)));
  const key = await crypto.subtle.importKey("raw", encoder.encode(apiSecret),
    { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const signature = await crypto.subtle.sign("HMAC", key, encoder.encode(unsigned));
  return unsigned + "." + base64url(new Uint8Array(signature));
}

function addLiveKitProject(projects, id, key, secret, url) {
  if (typeof key === "string" && key && typeof secret === "string" && secret &&
      typeof url === "string" && /^wss:\/\/[a-z0-9.-]+$/i.test(url)) {
    projects.push({ id, apiKey: key, apiSecret: secret, url });
  }
}

// Existing Audio Live keeps its established, unnumbered/backup variable names.
function getLiveKitProjects(env) {
  const projects = [];
  addLiveKitProject(projects, "main", env.LIVEKIT_API_KEY, env.LIVEKIT_API_SECRET, env.LIVEKIT_URL);
  for (let i = 2; i <= 5; i++) {
    addLiveKitProject(projects, "backup-" + i, env["LIVEKIT_BACKUP_" + i + "_API_KEY"],
      env["LIVEKIT_BACKUP_" + i + "_API_SECRET"], env["LIVEKIT_BACKUP_" + i + "_URL"]);
  }
  return projects;
}

// Camera Live uses the same established ParentAudioConnect variable names
// as Audio Live. Keep this function separate so camera routing can evolve
// independently without introducing FamilyLink's numbered variable scheme.
function getCameraLiveKitProjects(env) {
  const projects = [];
  addLiveKitProject(projects, "main",
    env.LIVEKIT_API_KEY, env.LIVEKIT_API_SECRET, env.LIVEKIT_URL);
  for (let i = 2; i <= 5; i++) {
    addLiveKitProject(projects, "backup-" + i,
      env["LIVEKIT_BACKUP_" + i + "_API_KEY"],
      env["LIVEKIT_BACKUP_" + i + "_API_SECRET"],
      env["LIVEKIT_BACKUP_" + i + "_URL"]);
  }
  return projects;
}

async function createLiveKitCandidates(projects, uid, room, canPublish, canPublishData = canPublish) {
  const candidates = [];
  for (const project of projects) {
    try {
      const token = await createLiveKitToken(
        project.apiKey, project.apiSecret, uid, room, canPublish, canPublishData
      );
      candidates.push({ id: project.id, token, serverUrl: project.url });
    } catch (_) {
      // A misconfigured backup must not prevent other configured projects from working.
    }
  }
  if (candidates.length === 0) throw new Error("No usable LiveKit project credentials");
  return candidates;
}

async function authenticate(idToken, env) {
  if (typeof idToken !== "string" || idToken.length < 100 || !env.FIREBASE_WEB_API_KEY) return null;
  const response = await fetch(
    "https://identitytoolkit.googleapis.com/v1/accounts:lookup?key=" + encodeURIComponent(env.FIREBASE_WEB_API_KEY),
    { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ idToken }) }
  );
  if (!response.ok) return null;
  const data = await response.json();
  const user = data.users?.[0];
  if (!user?.localId || user.disabled === true) return null;
  return user.localId;
}

function pairingUrl(code) {
  return "https://firestore.googleapis.com/v1/projects/" + PROJECT_ID +
    "/databases/(default)/documents/pairings/" + encodeURIComponent(code);
}

function familyMemberUrl(uid) {
  return "https://firestore.googleapis.com/v1/projects/" + PROJECT_ID +
    "/databases/(default)/documents/familyMembers/" + encodeURIComponent(uid);
}

async function readFamilyMembership(uid, idToken) {
  const response = await fetch(familyMemberUrl(uid), {
    headers: { Authorization: "Bearer " + idToken }
  });
  if (!response.ok) return null;
  const fields = (await response.json()).fields || {};
  if (fields.status?.stringValue !== "active") return null;
  const permissionFields = fields.permissions?.mapValue?.fields || {};
  return {
    familyId: fields.familyId?.stringValue || "",
    permissions: {
      monitor: permissionFields.monitor?.booleanValue === true,
      audio: permissionFields.audio?.booleanValue === true,
      camera: permissionFields.camera?.booleanValue === true,
      location: permissionFields.location?.booleanValue === true,
      gallery: permissionFields.gallery?.booleanValue === true,
      appControl: permissionFields.appControl?.booleanValue === true
    }
  };
}

function pemToArrayBuffer(pem) {
  const body = pem.replace(/-----BEGIN PRIVATE KEY-----|-----END PRIVATE KEY-----|\s/g, "");
  const binary = atob(body);
  const bytes = new Uint8Array(binary.length);
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
  return bytes.buffer;
}

async function getFcmAccessToken(env) {
  if (!env.FCM_SERVICE_ACCOUNT_JSON) throw new Error("FCM service account is not configured");
  const account = JSON.parse(env.FCM_SERVICE_ACCOUNT_JSON);
  if (!account.client_email || !account.private_key || !account.project_id) {
    throw new Error("FCM service account is invalid");
  }
  const now = Math.floor(Date.now() / 1000);
  const unsigned = base64url(encoder.encode(JSON.stringify({ alg: "RS256", typ: "JWT" }))) + "." +
    base64url(encoder.encode(JSON.stringify({
      iss: account.client_email,
      scope: "https://www.googleapis.com/auth/firebase.messaging",
      aud: "https://oauth2.googleapis.com/token",
      iat: now,
      exp: now + 3600
    })));
  const key = await crypto.subtle.importKey(
    "pkcs8", pemToArrayBuffer(account.private_key),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" }, false, ["sign"]
  );
  const signature = await crypto.subtle.sign("RSASSA-PKCS1-v1_5", key, encoder.encode(unsigned));
  const assertion = unsigned + "." + base64url(new Uint8Array(signature));
  const response = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      grant_type: "urn:ietf:params:oauth:grant-type:jwt-bearer",
      assertion
    })
  });
  if (!response.ok) throw new Error("Could not obtain FCM access token");
  const result = await response.json();
  if (!result.access_token) throw new Error("FCM access token missing");
  return { accessToken: result.access_token, projectId: account.project_id };
}

async function sendCameraRequest(env, fcmToken, code, requestId, command, facing, serverId, resolution, sessionId) {
  const credentials = await getFcmAccessToken(env);
  const response = await fetch(
    "https://fcm.googleapis.com/v1/projects/" + encodeURIComponent(credentials.projectId) + "/messages:send",
    {
      method: "POST",
      headers: {
        Authorization: "Bearer " + credentials.accessToken,
        "Content-Type": "application/json"
      },
      body: JSON.stringify({
        message: {
          token: fcmToken,
          data: { command, code, requestId, sessionId: sessionId || "", facing, resolution: resolution || "720", serverId: serverId || "main" },
          android: { priority: "HIGH", ttl: "30s" }
        }
      })
    }
  );
  if (!response.ok) throw new Error("FCM rejected camera request");
  return await response.json();
}

export default {
  async fetch(request, env) {
    try {
      if (request.method !== "POST") return jsonResponse({ error: "Method not allowed" }, 405);
      const url = new URL(request.url);
      const allowedPaths = ["/token", "/register-device", "/request-camera", "/request-audio", "/camera-token", "/camera-audio-token", "/safe-zone-event", "/select-server"];
      if (!allowedPaths.includes(url.pathname)) return jsonResponse({ error: "Not found" }, 404);

      const parsedBody = await readJsonRequest(request);
      if (parsedBody.error) return jsonResponse({ error: parsedBody.error }, parsedBody.status);
      const body = parsedBody.data;
      if (!body || typeof body !== "object" || Array.isArray(body)) {
        return jsonResponse({ error: "JSON body must be an object" }, 400);
      }
      const code = String(body.code || "").trim().toUpperCase();
      if (!/^[A-HJ-NP-Z2-9]{8}$/.test(code)) return jsonResponse({ error: "Invalid pairing code" }, 400);

      const callerUid = await authenticate(body.idToken, env);
      if (!callerUid) return jsonResponse({ error: "Firebase authentication failed" }, 401);

      const firestoreResponse = await fetch(pairingUrl(code), {
        headers: { Authorization: "Bearer " + body.idToken }
      });
      if (!firestoreResponse.ok) return jsonResponse({ error: "Pairing not found or access denied" }, 403);

      const document = await firestoreResponse.json();
      const fields = document.fields || {};
      const parentUid = fields.parentUid?.stringValue;
      const childUid = fields.childUid?.stringValue;
      const familyMembership = callerUid && callerUid !== parentUid
        ? await readFamilyMembership(callerUid, body.idToken)
        : null;
      const isFamilyMember = callerUid !== parentUid &&
        familyMembership?.familyId === parentUid;
      const isParent = callerUid === parentUid || isFamilyMember;
      const hasPermission = (permission) =>
        callerUid === parentUid || familyMembership?.permissions?.[permission] === true;

      if (!parentUid || !childUid || parentUid === childUid ||
          (!isParent && callerUid !== childUid)) {
        return jsonResponse({ error: "Not a member of this pairing" }, 403);
      }

      // Apply a per-authenticated-user, per-endpoint rate limit. This avoids
      // penalizing unrelated users who share a mobile carrier IP address.
      if (env.USER_RATE_LIMITER) {
        const rateLimit = await env.USER_RATE_LIMITER.limit({
          key: callerUid + ":" + url.pathname
        });
        if (!rateLimit.success) {
          return jsonResponse({ error: "Too many requests. Please try again shortly." }, 429);
        }
      }

      if (url.pathname === "/register-device") {
        const fcmToken = body.fcmToken;
        if (typeof fcmToken !== "string" || fcmToken.length < 20 || fcmToken.length > 4096) {
          return jsonResponse({ error: "Invalid device token" }, 400);
        }
        if (isParent && callerUid !== parentUid) {
          // A family member must never replace the Owner's notification token.
          return jsonResponse({ registered: true, role: "member" });
        }
        const field = callerUid === parentUid ? "parentFcmToken" : "childFcmToken";
        const patchUrl = pairingUrl(code) + "?updateMask.fieldPaths=" + field;
        const saved = await fetch(patchUrl, {
          method: "PATCH",
          headers: {
            Authorization: "Bearer " + body.idToken,
            "Content-Type": "application/json"
          },
          body: JSON.stringify({ fields: { [field]: { stringValue: fcmToken } } })
        });
        if (!saved.ok) {
          return jsonResponse({ error: "Could not register device. Check Firestore permissions." }, 403);
        }
        return jsonResponse({ registered: true, role: callerUid === parentUid ? "parent" : "child" });
      }

      if (url.pathname === "/select-server") {
        const kind = body.kind === "camera" ? "camera" : body.kind === "audio" ? "audio" : null;
        const serverId = String(body.serverId || "");
        const projects = kind === "camera"
          ? getCameraLiveKitProjects(env)
          : getLiveKitProjects(env);
        if (!kind || !projects.some(project => project.id === serverId)) {
          return jsonResponse({ error: "Invalid LiveKit server selection" }, 400);
        }
        if (!hasPermission(kind)) {
          return jsonResponse({ error: kind === "camera"
            ? "Camera access is not enabled by the Owner"
            : "Audio access is not enabled by the Owner" }, 403);
        }
        const field = kind === "camera" ? "cameraLiveKitServerId" : "audioLiveKitServerId";
        if (isFamilyMember) {
          // Members may use the Owner's configured server, but must never change it.
          const ownerServerId = fields[field]?.stringValue || "main";
          if (serverId !== ownerServerId) {
            return jsonResponse({ error: "Family members must use the LiveKit server selected by the Owner" }, 409);
          }
          return jsonResponse({ saved: true, inherited: true, kind, serverId: ownerServerId });
        }
        if (callerUid !== parentUid) {
          return jsonResponse({ error: "Only the parent can select a LiveKit server" }, 403);
        }
        const saved = await fetch(pairingUrl(code) + "?updateMask.fieldPaths=" + field, {
          method: "PATCH",
          headers: { Authorization: "Bearer " + body.idToken, "Content-Type": "application/json" },
          body: JSON.stringify({ fields: { [field]: { stringValue: serverId } } })
        });
        if (!saved.ok) return jsonResponse({ error: "Could not save LiveKit server selection" }, 403);
        return jsonResponse({ saved: true, kind, serverId });
      }

      if (url.pathname === "/safe-zone-event") {
        if (callerUid !== childUid) return jsonResponse({ error: "Only the paired child can report safe-zone events" }, 403);
        const eventId = String(body.eventId || "");
        const zoneName = String(body.zoneName || "").trim().slice(0, 80);
        const transition = body.transition;
        if (!/^[A-Za-z0-9_-]{8,80}$/.test(eventId) || !zoneName ||
            !["ENTER", "EXIT"].includes(transition)) {
          return jsonResponse({ error: "Invalid safe-zone event" }, 400);
        }
        const parentFcmToken = fields.parentFcmToken?.stringValue;
        if (!parentFcmToken) return jsonResponse({ error: "Parent device has not registered for notifications" }, 409);
        const credentials = await getFcmAccessToken(env);
        const title = transition === "ENTER" ? "SantetHP • Masuk zona aman" : "SantetHP • Keluar zona aman";
        const notificationBody = transition === "ENTER"
          ? "Perangkat anak tiba di " + zoneName + "."
          : "Perangkat anak keluar dari " + zoneName + ".";
        const response = await fetch(
          "https://fcm.googleapis.com/v1/projects/" + encodeURIComponent(credentials.projectId) + "/messages:send",
          {
            method: "POST",
            headers: {
              Authorization: "Bearer " + credentials.accessToken,
              "Content-Type": "application/json"
            },
            body: JSON.stringify({
              message: {
                token: parentFcmToken,
                notification: { title, body: notificationBody },
                data: { command: "SAFE_ZONE_EVENT", code, eventId, zoneName, transition },
                android: {
                  priority: "HIGH",
                  ttl: "3600s",
                  notification: { channel_id: "santethp_safe_zone_events" }
                }
              }
            })
          }
        );
        if (!response.ok) {
          const detail = await response.text();
          return jsonResponse({ error: "FCM rejected safe-zone notification", detail: detail.slice(0, 300) }, 502);
        }
        return jsonResponse({ sent: true, eventId, transition });
      }

      if (url.pathname === "/request-audio") {
        if (!isParent) return jsonResponse({ error: "Only a family parent can control remote audio" }, 403);
        if (!hasPermission("audio")) return jsonResponse({ error: "Audio access is not enabled by the Owner" }, 403);
        const childFcmToken = fields.childFcmToken?.stringValue;
        if (!childFcmToken) return jsonResponse({ error: "Child device has not registered for notifications" }, 409);
        const action = body.action || "start";
        const commands = {
          start: "AUDIO_START",
          stop: "AUDIO_STOP",
          talk_start: "TALK_START",
          talk_stop: "TALK_STOP"
        };
        const command = commands[action];
        if (!command) return jsonResponse({ error: "Invalid audio action" }, 400);
        const credentials = await getFcmAccessToken(env);
        const response = await fetch(
          "https://fcm.googleapis.com/v1/projects/" + encodeURIComponent(credentials.projectId) + "/messages:send",
          {
            method: "POST",
            headers: {
              Authorization: "Bearer " + credentials.accessToken,
              "Content-Type": "application/json"
            },
            body: JSON.stringify({
              message: {
                token: childFcmToken,
                data: { command, code, serverId: fields.audioLiveKitServerId?.stringValue || "main" },
                android: { priority: "HIGH", ttl: "30s" }
              }
            })
          }
        );
        if (!response.ok) throw new Error("FCM rejected audio request");
        return jsonResponse({ sent: true, action });
      }

      if (url.pathname === "/request-camera") {
        if (!isParent) return jsonResponse({ error: "Only a family parent can request the camera" }, 403);
        if (!hasPermission("camera")) return jsonResponse({ error: "Camera access is not enabled by the Owner" }, 403);
        const childFcmToken = fields.childFcmToken?.stringValue;
        if (!childFcmToken) return jsonResponse({ error: "Child device has not registered for notifications" }, 409);
        if (typeof body.requestId !== "string" || !/^[A-Za-z0-9_-]{8,80}$/.test(body.requestId)) {
          return jsonResponse({ error: "Invalid request ID" }, 400);
        }
        const sessionId = typeof body.sessionId === "string" &&
          /^[A-Za-z0-9_-]{8,80}$/.test(body.sessionId) ? body.sessionId : "";
        if (body.sessionId != null && body.sessionId !== "" && !sessionId) {
          return jsonResponse({ error: "Invalid Camera Live session ID" }, 400);
        }
        const action = body.action || "start";
        if (action === "start" && !sessionId) {
          return jsonResponse({ error: "A new Camera Live session ID is required" }, 400);
        }
        if (action === "start" && fields.cameraLiveKitSessionId?.stringValue !== sessionId) {
          return jsonResponse({ error: "Camera Live session is no longer active; request a new session" }, 409);
        }
        if (action === "stop" && fields.cameraLiveKitSessionId?.stringValue !== sessionId) {
          return jsonResponse({ sent: false, stale: true, action });
        }
        const commands = { start: "CAMERA_START", switch: "CAMERA_SWITCH", stop: "CAMERA_STOP", resolution: "CAMERA_RESOLUTION", audio_start: "CAMERA_AUDIO_START", audio_stop: "CAMERA_AUDIO_STOP", camera_audio_mic_start: "CAMERA_AUDIO_MIC_START", camera_audio_mic_stop: "CAMERA_AUDIO_MIC_STOP", camera_audio_internal_start: "CAMERA_AUDIO_INTERNAL_START", camera_audio_internal_stop: "CAMERA_AUDIO_INTERNAL_STOP", camera_torch_on: "CAMERA_TORCH_ON", camera_torch_off: "CAMERA_TORCH_OFF" };
        const command = commands[action];
        if (!command) return jsonResponse({ error: "Invalid camera action" }, 400);
        const cameraAudioActions = [
          "audio_start", "audio_stop",
          "camera_audio_mic_start", "camera_audio_mic_stop",
          "camera_audio_internal_start", "camera_audio_internal_stop"
        ];
        if (cameraAudioActions.includes(action) && !hasPermission("audio")) {
          return jsonResponse({ error: "Camera audio access is not enabled by the Owner" }, 403);
        }
        const facing = body.facing === "front" ? "front" : "back";
        const resolution = ["240", "360", "480", "540", "720"].includes(String(body.resolution)) ? String(body.resolution) : "720";
        await sendCameraRequest(env, childFcmToken, code, body.requestId, command, facing, fields.cameraLiveKitServerId?.stringValue || "main", resolution, sessionId);
        if (action === "stop") {
          const cleared = await fetch(pairingUrl(code) + "?updateMask.fieldPaths=cameraLiveKitSessionId", {
            method: "PATCH",
            headers: { Authorization: "Bearer " + body.idToken, "Content-Type": "application/json" },
            body: JSON.stringify({ fields: {} })
          });
          if (!cleared.ok) return jsonResponse({ error: "Camera stopped but active session could not be cleared" }, 502);
        }
        return jsonResponse({ sent: true, requestId: body.requestId, sessionId, action });
      }

      const isCameraTokenRoute = url.pathname === "/camera-token" ||
        url.pathname === "/camera-audio-token";
      const liveKitProjects = isCameraTokenRoute
        ? getCameraLiveKitProjects(env)
        : getLiveKitProjects(env);
      if (liveKitProjects.length === 0) {
        return jsonResponse({ error: "No LiveKit server is configured" }, 500);
      }
      const digest = await crypto.subtle.digest("SHA-256", encoder.encode(code));
      const roomBase = "pair_" + Array.from(new Uint8Array(digest))
        .map(byte => byte.toString(16).padStart(2, "0")).join("");
      const requestedServerId = String(body.preferredServerId || "");
      const storedServerId = (url.pathname === "/camera-token" || url.pathname === "/camera-audio-token")
        ? fields.cameraLiveKitServerId?.stringValue
        : fields.audioLiveKitServerId?.stringValue;
      const preferredServerId = requestedServerId || storedServerId || "";
      const allowedServerIds = ["main", "backup-2", "backup-3", "backup-4", "backup-5"];
      if (storedServerId && !allowedServerIds.includes(storedServerId)) {
        return jsonResponse({ error: "Stored LiveKit server selection is invalid; parent must select a server again" }, 409);
      }
      if (requestedServerId && !allowedServerIds.includes(requestedServerId)) {
        return jsonResponse({ error: "Requested LiveKit server selection is invalid" }, 400);
      }
      if (storedServerId && requestedServerId && storedServerId !== requestedServerId) {
        return jsonResponse({ error: "Requested server does not match the paired device selection" }, 409);
      }
      if (preferredServerId) {
        const exact = liveKitProjects.filter(project => project.id === preferredServerId);
        if (callerUid === parentUid) {
          // Only the Owner may fail over and persist a different server selection.
          liveKitProjects.sort((a, b) =>
            Number(b.id === preferredServerId) - Number(a.id === preferredServerId)
          );
        } else {
          // Child devices and family members must use the exact server selected by the Owner.
          if (exact.length === 0) {
            return jsonResponse({ error: "Selected LiveKit server is not configured; the Owner must choose an available server" }, 409);
          }
          liveKitProjects.splice(0, liveKitProjects.length, ...exact);
        }
      }

      if (url.pathname === "/camera-token") {
        if (isParent && !hasPermission("camera")) return jsonResponse({ error: "Camera access is not enabled by the Owner" }, 403);
        const cameraSessionId = typeof body.sessionId === "string" &&
          /^[A-Za-z0-9_-]{8,80}$/.test(body.sessionId) ? body.sessionId : "";
        if (!cameraSessionId) return jsonResponse({ error: "A valid Camera Live session ID is required" }, 400);
        if (isParent) {
          // The Owner establishes the active session before requesting a token.
          // The paired child can only obtain a token for this exact session.
          const savedSession = await fetch(pairingUrl(code) + "?updateMask.fieldPaths=cameraLiveKitSessionId", {
            method: "PATCH",
            headers: { Authorization: "Bearer " + body.idToken, "Content-Type": "application/json" },
            body: JSON.stringify({ fields: { cameraLiveKitSessionId: { stringValue: cameraSessionId } } })
          });
          if (!savedSession.ok) return jsonResponse({ error: "Could not establish the new Camera Live session" }, 403);
        } else if (fields.cameraLiveKitSessionId?.stringValue !== cameraSessionId) {
          return jsonResponse({ error: "This Camera Live session has expired; wait for a new request from the Owner" }, 409);
        }
        const sessionDigest = await crypto.subtle.digest("SHA-256", encoder.encode(cameraSessionId));
        const sessionSuffix = Array.from(new Uint8Array(sessionDigest))
          .map(byte => byte.toString(16).padStart(2, "0")).join("").slice(0, 32);
        const cameraRoom = roomBase + "_camera_" + sessionSuffix;
        const servers = await createLiveKitCandidates(
          liveKitProjects, callerUid, cameraRoom, !isParent, true
        );
        const primary = servers[0];
        return jsonResponse({
          token: primary.token, serverUrl: primary.serverUrl, serverId: primary.id,
          preferredServerId: requestedServerId, servers, role: isParent ? "parent" : "child",
          permissions: { camera: hasPermission("camera"), audio: hasPermission("audio") },
          expiresIn: 600
        });
      }

      if (url.pathname === "/camera-audio-token") {
        if (isParent && (!hasPermission("camera") || !hasPermission("audio"))) {
          return jsonResponse({ error: "Camera audio access is not enabled by the Owner" }, 403);
        }
        // Separate audio transport follows the exact server selected for Camera Live.
        const cameraAudioRoom = roomBase + "_camera_audio";
        const servers = await createLiveKitCandidates(
          liveKitProjects, callerUid, cameraAudioRoom, !isParent
        );
        const primary = servers[0];
        return jsonResponse({
          token: primary.token, serverUrl: primary.serverUrl, serverId: primary.id,
          preferredServerId: requestedServerId, servers, role: isParent ? "parent" : "child", expiresIn: 600
        });
      }

      // A family member may receive audio tokens only when the Owner granted audio access.
      if (isParent && !hasPermission("audio")) return jsonResponse({ error: "Audio access is not enabled by the Owner" }, 403);
      // A paired child receives publish permission only for the explicit
      // conversation transport. The service keeps its microphone disabled until
      // an authenticated parent sends TALK_START.
      const canPublishAudio = isParent || (!isParent && body.mode === "conversation");
      const servers = await createLiveKitCandidates(
        liveKitProjects, callerUid, roomBase, canPublishAudio
      );
      const primary = servers[0];
      return jsonResponse({
        token: primary.token, serverUrl: primary.serverUrl, serverId: primary.id,
        preferredServerId: requestedServerId, servers, role: isParent ? "parent" : "child", expiresIn: 600
      });
    } catch (error) {
      return jsonResponse({ error: "Internal server error" }, 500);
    }
  }
};
