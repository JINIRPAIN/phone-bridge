import crypto from 'node:crypto';
import fs from 'node:fs';
import http from 'node:http';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import express from 'express';
import { WebSocketServer } from 'ws';
import { initializeApp, getApps, cert } from 'firebase-admin/app';
import { getAuth } from 'firebase-admin/auth';
import { getFirestore } from 'firebase-admin/firestore';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

const firebaseConfigPath = path.join(__dirname, 'firebase-applet-config.json');
const fileFirebaseConfig = fs.existsSync(firebaseConfigPath)
  ? JSON.parse(fs.readFileSync(firebaseConfigPath, 'utf8'))
  : {};

// All Firebase settings can come from the environment (Render etc.), so a
// new Firebase project needs no code change. Env wins over the bundled
// firebase-applet-config.json; with no env set, behaviour is unchanged
// (Cloud Run + ADC).
function envOr(name, fallback) {
  const value = process.env[name];
  return value && value.trim() ? value.trim() : fallback;
}

const firebaseProjectId = envOr('FIREBASE_PROJECT_ID', fileFirebaseConfig.projectId);
const firestoreDatabaseId = envOr(
  'FIRESTORE_DATABASE_ID',
  // A fresh Firebase project has the '(default)' database unless a named
  // one was created; the bundled config names the old project's database.
  process.env.FIREBASE_PROJECT_ID ? '(default)' : fileFirebaseConfig.firestoreDatabaseId,
);

// Public web config for the dashboard (public by design; security comes
// from Firebase Auth + Firestore rules, not from hiding these values).
const publicFirebaseConfig = {
  apiKey: envOr('FIREBASE_API_KEY', fileFirebaseConfig.apiKey),
  authDomain: envOr('FIREBASE_AUTH_DOMAIN', fileFirebaseConfig.authDomain),
  projectId: firebaseProjectId,
  appId: envOr('FIREBASE_APP_ID', fileFirebaseConfig.appId),
  messagingSenderId: envOr('FIREBASE_MESSAGING_SENDER_ID', fileFirebaseConfig.messagingSenderId),
  storageBucket: envOr('FIREBASE_STORAGE_BUCKET', fileFirebaseConfig.storageBucket),
  firestoreDatabaseId,
};

function loadServiceAccount() {
  const raw = process.env.FIREBASE_SERVICE_ACCOUNT_JSON;
  const b64 = process.env.FIREBASE_SERVICE_ACCOUNT_JSON_B64;
  const text = raw && raw.trim()
    ? raw
    : b64 && b64.trim()
      ? Buffer.from(b64.trim(), 'base64').toString('utf8')
      : '';
  if (!text) return null;
  try {
    return JSON.parse(text);
  } catch (err) {
    throw new Error('FIREBASE_SERVICE_ACCOUNT_JSON is not valid JSON: ' + err.message);
  }
}

const serviceAccount = loadServiceAccount();
const adminApp = getApps().length
  ? getApps()[0]
  : initializeApp(serviceAccount
      ? { credential: cert(serviceAccount), projectId: firebaseProjectId || serviceAccount.project_id }
      : { projectId: firebaseProjectId });

const adminAuth = getAuth(adminApp);
const adminDb = getFirestore(adminApp, firestoreDatabaseId);

const app = express();
app.disable('x-powered-by');
app.set('trust proxy', 1); // Cloud Run terminates TLS in front of us

// Security headers. Deliberately no Cross-Origin-Opener-Policy: Firebase
// Google sign-in uses a popup that must keep talking to this window.
app.use((req, res, next) => {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Referrer-Policy', 'no-referrer');
  res.setHeader('X-Frame-Options', 'DENY');
  res.setHeader('Content-Security-Policy', "frame-ancestors 'none'");
  res.setHeader('Permissions-Policy', 'camera=(), microphone=(), geolocation=()');
  if (req.secure || req.headers['x-forwarded-proto'] === 'https') {
    res.setHeader('Strict-Transport-Security', 'max-age=31536000; includeSubDomains');
  }
  // API/MCP responses carry device data and screenshots: never cache them.
  if (req.path.startsWith('/api/') || req.path === '/mcp') {
    res.setHeader('Cache-Control', 'no-store');
  }
  next();
});
app.use(express.json({ limit: '16mb' }));

// Active WebSocket connections indexed by deviceId
// Map<string, { ws: import('ws').WebSocket, ownerId: string, pending: Map<string, { resolve: Function, reject: Function, timer: NodeJS.Timeout }> }>
const connectedDevices = new Map();

function sha256Hex(value) {
  return crypto.createHash('sha256').update(String(value), 'utf8').digest('hex');
}

function timingSafeEqualHex(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) {
    return false;
  }
  return crypto.timingSafeEqual(Buffer.from(a, 'utf8'), Buffer.from(b, 'utf8'));
}

async function resolveCallerFromToken(rawToken) {
  if (!rawToken) return null;
  const token = String(rawToken).trim();
  if (!token) return null;

  if (token.startsWith('pb_')) {
    const keyHash = sha256Hex(token);
    const snap = await adminDb.collection('apiKeyHashes').doc(keyHash).get();
    if (!snap.exists) {
      return null;
    }
    const data = snap.data();
    if (data?.keyId) {
      adminDb.collection('apiKeys').doc(data.keyId).update({
        lastUsedAt: Date.now(),
      }).catch(() => {});
    }
    return {
      uid: data.ownerId,
      authMode: 'api_key',
      keyId: data.keyId,
    };
  }

  const decoded = await adminAuth.verifyIdToken(token);
  return {
    uid: decoded.uid,
    email: decoded.email || null,
    authMode: 'firebase',
  };
}

function extractToken(req) {
  // Authorization: Bearer only. Keys in the URL query string (?apiKey=...)
  // leak into browser history, proxy logs and Referer headers, so they are
  // deliberately not accepted anywhere.
  const authHeader = req.headers.authorization || '';
  if (authHeader.toLowerCase().startsWith('bearer ')) {
    return authHeader.slice(7).trim();
  }
  return '';
}

async function requireAuth(req, res, next) {
  try {
    const token = extractToken(req);
    const caller = await resolveCallerFromToken(token);
    if (!caller) {
      return res.status(401).json({ ok: false, error: 'غير مصرح — يرجى تسجيل الدخول أو تمرير مفتاح ربط صالح' });
    }
    req.caller = caller;
    next();
  } catch (err) {
    return res.status(401).json({ ok: false, error: 'جلسة غير صالحة أو منتهية الصلاحية' });
  }
}

async function requireFirebaseUser(req, res, next) {
  try {
    const token = extractToken(req);
    if (!token || token.startsWith('pb_')) {
      return res.status(401).json({ ok: false, error: 'يتطلب هذا الإجراء تسجيل الدخول بحسابك من لوحة الويب' });
    }
    const decoded = await adminAuth.verifyIdToken(token);
    req.caller = { uid: decoded.uid, email: decoded.email || null, authMode: 'firebase' };
    next();
  } catch (err) {
    return res.status(401).json({ ok: false, error: 'تعذر التحقق من جلسة تسجيل الدخول' });
  }
}

async function recordCommandLog({ ownerId, deviceId, action, source, status, summary }) {
  try {
    const cleanSummary = String(summary || action).slice(0, 235);
    await adminDb.collection('commandLogs').add({
      ownerId,
      deviceId: String(deviceId || '').slice(0, 64),
      action: String(action || '').slice(0, 64),
      source: String(source || 'web').slice(0, 16),
      status: status === 'ok' ? 'ok' : 'error',
      summary: cleanSummary,
      createdAt: Date.now(),
    });
  } catch (_) {
    // Non-fatal audit write
  }
}

function summarizeAction(action, params = {}) {
  switch (action) {
    case 'take_screenshot':
      return 'التقاط صورة مباشرة لشاشة الهاتف';
    case 'get_ui_tree':
      return 'فحص شجرة عناصر الشاشة والأزرار';
    case 'tap':
      return `نقر على الشاشة عند (${Math.round(params.x || 0)}, ${Math.round(params.y || 0)})`;
    case 'long_press':
      return `ضغطة مطولة عند (${Math.round(params.x || 0)}, ${Math.round(params.y || 0)})`;
    case 'swipe':
      return `سحب على الشاشة من (${Math.round(params.x1 || 0)},${Math.round(params.y1 || 0)}) إلى (${Math.round(params.x2 || 0)},${Math.round(params.y2 || 0)})`;
    case 'global_action':
      return `زر النظام: ${params.key || 'home'}`;
    case 'input_text':
      return `إدخال نص (${String(params.text || '').length} حرف)`;
    case 'open_app':
      return `فتح التطبيق: ${params.packageName || ''}`;
    case 'list_apps':
      return 'جلب قائمة التطبيقات المثبتة';
    case 'list_files':
      return `تصفح المجلد: ${params.path || '/'}`;
    case 'read_file':
      return `قراءة الملف: ${params.path || ''}`;
    case 'write_file':
      return `كتابة/حفظ الملف: ${params.path || ''}`;
    case 'mkdir':
      return `إنشاء مجلد: ${params.path || ''}`;
    case 'delete_file':
      return `حذف: ${params.path || ''}`;
    case 'rename_file':
      return `إعادة تسمية ${params.from || ''} إلى ${params.to || ''}`;
    case 'get_device_info':
      return 'تحديث معلومات وحالة الهاتف';
    case 'adb_shell':
      // Length only, like input_text: shell commands may embed secrets/paths.
      return `تنفيذ أمر ADB shell (${String(params.command || '').length} حرف)`;
    case 'adb_status':
      return 'فحص حالة إقران واتصال ADB اللاسلكي';
    default:
      return `أمر: ${action}`;
  }
}

async function resolveOwnedDeviceId(ownerId, requestedDeviceId) {
  if (requestedDeviceId && requestedDeviceId !== 'default') {
    const docSnap = await adminDb.collection('devices').doc(requestedDeviceId).get();
    if (!docSnap.exists || docSnap.data()?.ownerId !== ownerId) {
      throw new Error('الجهاز المطلوب غير موجود أو لا يتبع لحسابك');
    }
    return requestedDeviceId;
  }

  // Pick first live-connected device owned by this user, or fallback to latest paired device
  for (const [devId, entry] of connectedDevices.entries()) {
    if (entry.ownerId === ownerId && entry.ws.readyState === 1) {
      return devId;
    }
  }

  const snap = await adminDb
    .collection('devices')
    .where('ownerId', '==', ownerId)
    .limit(10)
    .get();

  if (snap.empty) {
    throw new Error('لا يوجد أي هاتف مربوط بحسابك حتى الآن. ثبّت تطبيق الأندرويد وأدخل رمز الربط أولاً.');
  }
  return snap.docs[0].id;
}

// ADB shell commands can legitimately run longer than other phone commands.
// Clamp the on-device timeout and give the server a few extra seconds to
// receive the result before giving up on the WebSocket round-trip.
function normalizeAdbShellTimeoutMs(value) {
  const n = Number(value);
  if (!Number.isFinite(n) || n <= 0) return null;
  return Math.min(Math.max(Math.round(n), 1000), 120000);
}

async function sendDeviceCommand(ownerId, requestedDeviceId, action, params = {}, source = 'web', timeoutMs = null) {
  let effectiveParams = params || {};
  let waitTimeoutMs = timeoutMs;
  if (action === 'adb_shell') {
    const shellTimeoutMs = normalizeAdbShellTimeoutMs(effectiveParams.timeoutMs);
    if (shellTimeoutMs !== null) {
      effectiveParams = { ...effectiveParams, timeoutMs: shellTimeoutMs };
    }
    if (waitTimeoutMs == null) {
      waitTimeoutMs = (shellTimeoutMs ?? 30000) + 5000;
    }
  }
  if (waitTimeoutMs == null) {
    waitTimeoutMs = 18000;
  }
  const deviceId = await resolveOwnedDeviceId(ownerId, requestedDeviceId);
  const conn = connectedDevices.get(deviceId);
  if (!conn || conn.ws.readyState !== 1) {
    await recordCommandLog({
      ownerId,
      deviceId,
      action,
      source,
      status: 'error',
      summary: `الجهاز غير متصل حالياً (${action})`,
    });
    throw new Error('الهاتف غير متصل حالياً بالجسر السحابي — تأكد من فتح تطبيق «جسر الهاتف الذكي» على هاتفك.');
  }

  const reqId = `cmd_${crypto.randomBytes(8).toString('hex')}`;
  const summary = summarizeAction(action, effectiveParams);

  try {
    const result = await new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        conn.pending.delete(reqId);
        reject(new Error('انتهت مهلة انتظار استجابة الهاتف'));
      }, waitTimeoutMs);

      conn.pending.set(reqId, { resolve, reject, timer });
      conn.ws.send(
        JSON.stringify({
          id: reqId,
          action,
          params: effectiveParams,
        }),
        (err) => {
          if (err) {
            clearTimeout(timer);
            conn.pending.delete(reqId);
            reject(new Error('تعذر إرسال الأمر عبر قناة الاتصال'));
          }
        }
      );
    });

    await recordCommandLog({
      ownerId,
      deviceId,
      action,
      source,
      status: 'ok',
      summary,
    });
    return { deviceId, result };
  } catch (err) {
    await recordCommandLog({
      ownerId,
      deviceId,
      action,
      source,
      status: 'error',
      summary: `${summary} — فشل: ${err.message}`,
    });
    throw err;
  }
}

// Health & Download routes
// Unauthenticated, so keep it minimal: no tunnel counts or device hints
// that would let a stranger with only the URL watch activity.
app.get('/api/health', (_req, res) => {
  res.json({ ok: true });
});

// Dashboard Firebase web config, injected from env at runtime so the same
// bundle works against any Firebase project. Values are public by design.
app.get('/api/public-config', (_req, res) => {
  res.json(publicFirebaseConfig);
});

app.get('/downloads/phone-bridge.apk', (_req, res) => {
  const apkPath = path.join(__dirname, 'public', 'downloads', 'phone-bridge.apk');
  if (!fs.existsSync(apkPath)) {
    return res.status(404).send('ملف التطبيق قيد التجهيز');
  }
  res.setHeader('Content-Type', 'application/vnd.android.package-archive');
  res.setHeader('Content-Disposition', 'attachment; filename="PhoneBridge.apk"');
  res.setHeader('Cache-Control', 'no-cache');
  fs.createReadStream(apkPath).pipe(res);
});

// Pairing Flow
app.post('/api/pair/create', requireFirebaseUser, async (req, res) => {
  try {
    const now = Date.now();
    const expiresAt = now + 10 * 60 * 1000; // 10 minutes
    // create() (not set()) so a random collision can never overwrite
    // another user's still-valid pairing code.
    for (let i = 0; i < 10; i++) {
      const code = String(crypto.randomInt(100000, 1000000));
      try {
        await adminDb.collection('pairingCodes').doc(code).create({
          ownerId: req.caller.uid,
          createdAt: now,
          expiresAt,
        });
        return res.json({ ok: true, code, expiresAt });
      } catch (err) {
        if (err?.code !== 6 /* ALREADY_EXISTS */) throw err;
      }
    }
    throw new Error('تعذر توليد رمز فريد، حاول مجدداً');
  } catch (err) {
    return res.status(500).json({ ok: false, error: 'تعذر إنشاء رمز الربط: ' + err.message });
  }
});

// Pairing codes are only 6 digits, so throttle claim attempts per IP:
// a legitimate phone claims once, a guesser gets cut off quickly.
const pairClaimAttempts = new Map(); // ip -> { count, windowStart }
function pairClaimRateLimited(req) {
  const ip = req.ip || req.socket?.remoteAddress || 'unknown';
  const now = Date.now();
  const windowMs = 10 * 60 * 1000;
  let entry = pairClaimAttempts.get(ip);
  if (!entry || now - entry.windowStart > windowMs) {
    entry = { count: 0, windowStart: now };
    pairClaimAttempts.set(ip, entry);
  }
  entry.count += 1;
  if (pairClaimAttempts.size > 5000) pairClaimAttempts.clear();
  return entry.count > 20;
}

app.post('/api/pair/claim', async (req, res) => {
  if (pairClaimRateLimited(req)) {
    return res.status(429).json({ ok: false, error: 'محاولات كثيرة — انتظر قليلاً ثم حاول مجدداً' });
  }
  try {
    const code = String(req.body?.code || '').trim();
    if (!/^\d{6}$/.test(code)) {
      return res.status(400).json({ ok: false, error: 'رمز الربط يجب أن يتكون من 6 أرقام' });
    }
    const codeRef = adminDb.collection('pairingCodes').doc(code);
    const codeSnap = await codeRef.get();
    if (!codeSnap.exists) {
      return res.status(404).json({ ok: false, error: 'رمز الربط غير صحيح أو تم استخدامه مسبقاً' });
    }
    const codeData = codeSnap.data();
    await codeRef.delete();

    if (Date.now() > Number(codeData.expiresAt || 0)) {
      return res.status(410).json({ ok: false, error: 'انتهت صلاحية رمز الربط — أنشئ رمزاً جديداً من لوحة الويب' });
    }

    const deviceId = `dev_${crypto.randomBytes(6).toString('hex')}`;
    const deviceSecret = `sec_${crypto.randomBytes(24).toString('hex')}`;
    const now = Date.now();

    const deviceName = String(req.body?.deviceName || 'Android Phone').slice(0, 120);
    const manufacturer = String(req.body?.manufacturer || 'Android').slice(0, 80);
    const model = String(req.body?.model || 'Phone').slice(0, 80);
    const androidVersion = String(req.body?.androidVersion || '').slice(0, 32);
    const sdkInt = Number(req.body?.sdkInt || 30);

    await adminDb.collection('deviceSecrets').doc(deviceId).set({
      ownerId: codeData.ownerId,
      secretHash: sha256Hex(deviceSecret),
      createdAt: now,
    });

    await adminDb.collection('devices').doc(deviceId).set({
      ownerId: codeData.ownerId,
      deviceName,
      manufacturer,
      model,
      androidVersion,
      sdkInt,
      isOnline: false,
      batteryLevel: -1,
      screenWidth: 1080,
      screenHeight: 2400,
      activePackage: '',
      accessibilityEnabled: Boolean(req.body?.accessibilityEnabled),
      storageEnabled: Boolean(req.body?.storageEnabled),
      createdAt: now,
      lastSeenAt: now,
    });

    return res.json({
      ok: true,
      deviceId,
      deviceSecret,
    });
  } catch (err) {
    return res.status(500).json({ ok: false, error: 'حدث خطأ أثناء إتمام الربط: ' + err.message });
  }
});

// Device Deletion
app.delete('/api/devices/:deviceId', requireFirebaseUser, async (req, res) => {
  try {
    const { deviceId } = req.params;
    const devRef = adminDb.collection('devices').doc(deviceId);
    const snap = await devRef.get();
    if (!snap.exists || snap.data()?.ownerId !== req.caller.uid) {
      return res.status(404).json({ ok: false, error: 'الجهاز غير موجود' });
    }
    const active = connectedDevices.get(deviceId);
    if (active) {
      try {
        active.ws.close(4003, 'Device unpaired by owner');
      } catch (_) {}
      connectedDevices.delete(deviceId);
    }
    await devRef.delete();
    await adminDb.collection('deviceSecrets').doc(deviceId).delete().catch(() => {});
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ ok: false, error: err.message });
  }
});

// Personal Bridge API & MCP Keys
app.post('/api/keys', requireFirebaseUser, async (req, res) => {
  try {
    const label = String(req.body?.label || 'تطبيق ذكاء اصطناعي / MCP').trim().slice(0, 80) || 'مفتاح ربط';
    const rawKey = `pb_${crypto.randomBytes(20).toString('hex')}`;
    const keyHash = sha256Hex(rawKey);
    const keyId = `key_${crypto.randomBytes(6).toString('hex')}`;
    const now = Date.now();
    const keyPrefix = `${rawKey.slice(0, 10)}...`;

    await adminDb.collection('apiKeys').doc(keyId).set({
      ownerId: req.caller.uid,
      label,
      keyPrefix,
      createdAt: now,
      lastUsedAt: now,
    });

    await adminDb.collection('apiKeyHashes').doc(keyHash).set({
      ownerId: req.caller.uid,
      keyId,
      createdAt: now,
    });

    return res.json({
      ok: true,
      keyId,
      label,
      keyPrefix,
      apiKey: rawKey,
    });
  } catch (err) {
    return res.status(500).json({ ok: false, error: err.message });
  }
});

app.delete('/api/keys/:keyId', requireFirebaseUser, async (req, res) => {
  try {
    const { keyId } = req.params;
    const keyRef = adminDb.collection('apiKeys').doc(keyId);
    const snap = await keyRef.get();
    if (!snap.exists || snap.data()?.ownerId !== req.caller.uid) {
      return res.status(404).json({ ok: false, error: 'المفتاح غير موجود' });
    }
    const hashes = await adminDb.collection('apiKeyHashes').where('keyId', '==', keyId).limit(5).get();
    const batch = adminDb.batch();
    batch.delete(keyRef);
    hashes.docs.forEach((d) => batch.delete(d.ref));
    await batch.commit();
    return res.json({ ok: true });
  } catch (err) {
    return res.status(500).json({ ok: false, error: err.message });
  }
});

// Unified Devices & Command API (for Web UI, AI Scripts, and Antigravity CLI)
app.get('/api/v1/devices', requireAuth, async (req, res) => {
  try {
    const snap = await adminDb
      .collection('devices')
      .where('ownerId', '==', req.caller.uid)
      .limit(25)
      .get();

    const devices = snap.docs.map((d) => {
      const data = d.data();
      const live = connectedDevices.get(d.id);
      return {
        id: d.id,
        ...data,
        isOnline: Boolean(live && live.ws.readyState === 1),
      };
    });
    return res.json({ ok: true, devices });
  } catch (err) {
    return res.status(500).json({ ok: false, error: err.message });
  }
});

app.post('/api/v1/command', requireAuth, async (req, res) => {
  try {
    const { deviceId, action, params } = req.body || {};
    if (!action || typeof action !== 'string') {
      return res.status(400).json({ ok: false, error: 'يرجى تحديد اسم الأمر (action)' });
    }
    const source = req.caller.authMode === 'api_key' ? 'api' : 'web';
    const out = await sendDeviceCommand(req.caller.uid, deviceId, action, params || {}, source);
    return res.json({ ok: true, deviceId: out.deviceId, result: out.result });
  } catch (err) {
    return res.status(400).json({ ok: false, error: err.message });
  }
});

// ============================================================================
// Model Context Protocol (MCP) Streamable HTTP Server (/mcp)
// Connects external AI apps, Claude, Cursor, custom agents, and Antigravity
// ============================================================================
const MCP_TOOLS = [
  {
    name: 'phone_list_devices',
    description: 'List paired Android phones on this account and check whether they are online.',
    inputSchema: { type: 'object', properties: {} },
  },
  {
    name: 'phone_get_status',
    description: 'Get live battery, screen resolution, foreground app package, storage space, and permission flags from the phone.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string', description: 'Optional deviceId (defaults to active online phone)' },
      },
    },
  },
  {
    name: 'phone_screenshot',
    description: 'Capture a live JPEG screenshot of the phone screen so you can see what is currently displayed.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string', description: 'Optional deviceId' },
        maxWidth: { type: 'number', description: 'Max image width in pixels (default 720)' },
      },
    },
  },
  {
    name: 'phone_get_ui_tree',
    description: 'Read all visible UI elements, text, buttons, input fields, and their exact screen coordinates (centerX, centerY) for accurate clicking.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string', description: 'Optional deviceId' },
      },
    },
  },
  {
    name: 'phone_gesture',
    description: 'Tap, long-press, or swipe on the phone screen using device pixel coordinates.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string' },
        gesture: { type: 'string', enum: ['tap', 'long_press', 'swipe'] },
        x: { type: 'number', description: 'X coordinate for tap or long_press' },
        y: { type: 'number', description: 'Y coordinate for tap or long_press' },
        x1: { type: 'number', description: 'Start X for swipe' },
        y1: { type: 'number', description: 'Start Y for swipe' },
        x2: { type: 'number', description: 'End X for swipe' },
        y2: { type: 'number', description: 'End Y for swipe' },
        durationMs: { type: 'number', description: 'Optional gesture duration in ms' },
      },
      required: ['gesture'],
    },
  },
  {
    name: 'phone_system_action',
    description: 'Press Android system navigation buttons (home, back, recents, notifications, quick_settings), type text into the focused input field, or list/open installed apps.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string' },
        operation: { type: 'string', enum: ['press_key', 'input_text', 'list_apps', 'open_app'] },
        key: { type: 'string', enum: ['home', 'back', 'recents', 'notifications', 'quick_settings'] },
        text: { type: 'string', description: 'Text to enter when operation is input_text' },
        append: { type: 'boolean', description: 'Append to existing input text instead of replacing' },
        packageName: { type: 'string', description: 'Android package name when operation is open_app' },
      },
      required: ['operation'],
    },
  },
  {
    name: 'phone_list_files',
    description: 'List files and directories inside shared storage on the phone (e.g. "/", "/Download", "/Documents", "/DCIM").',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string' },
        path: { type: 'string', description: 'Directory path relative to shared storage root, e.g. "/Download"' },
      },
    },
  },
  {
    name: 'phone_read_file',
    description: 'Read a text or binary (base64) file directly from the phone storage.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string' },
        path: { type: 'string', description: 'File path on phone, e.g. "/Documents/notes.txt"' },
        encoding: { type: 'string', enum: ['utf8', 'base64'], description: 'Default utf8' },
      },
      required: ['path'],
    },
  },
  {
    name: 'phone_write_file',
    description: 'Create, overwrite, append, mkdir, rename, or delete files and folders directly on the phone.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string' },
        operation: { type: 'string', enum: ['write', 'mkdir', 'delete', 'rename'], description: 'Default write' },
        path: { type: 'string', description: 'Target file or folder path, e.g. "/Documents/todo.md"' },
        content: { type: 'string', description: 'UTF-8 text or Base64 payload when operation is write' },
        encoding: { type: 'string', enum: ['utf8', 'base64'] },
        append: { type: 'boolean' },
        toPath: { type: 'string', description: 'Destination path when operation is rename' },
      },
      required: ['path'],
    },
  },
  {
    name: 'phone_adb_shell',
    description: 'Run a shell command on the phone through its embedded wireless ADB connection, as the Android shell user (UID 2000) — more privileged than the app itself (e.g. pm, dumpsys, settings, appops, reading /sdcard/Android/data), but not root. Requires wireless debugging to be paired/connected in the PhoneBridge app; check phone_adb_status first if it fails. Returns stdout, stderr, and the exit code.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string', description: 'Optional deviceId (defaults to active online phone)' },
        command: { type: 'string', description: 'Shell command to run on the phone, e.g. "pm list packages -3" or "dumpsys battery"' },
        timeoutMs: { type: 'number', description: 'Optional on-device timeout in ms (clamped to 1000–120000; default 30000)' },
      },
      required: ['command'],
    },
  },
  {
    name: 'phone_adb_status',
    description: 'Check the embedded wireless ADB state on the phone: whether it is paired, currently connected, the pairing/connect ports and host, and the last ADB error if any.',
    inputSchema: {
      type: 'object',
      properties: {
        deviceId: { type: 'string', description: 'Optional deviceId (defaults to active online phone)' },
      },
    },
  },
];

app.get('/mcp', (_req, res) => {
  res.json({
    name: 'phone-bridge-mcp',
    version: '1.0.0',
    transport: 'streamable-http',
    description: 'Send JSON-RPC 2.0 POST requests to /mcp with Authorization: Bearer pb_...',
  });
});

app.post('/mcp', requireAuth, async (req, res) => {
  const rpc = req.body;
  if (!rpc || typeof rpc !== 'object') {
    return res.status(400).json({ jsonrpc: '2.0', id: null, error: { code: -32600, message: 'Invalid JSON-RPC payload' } });
  }

  const { id, method, params } = rpc;
  const uid = req.caller.uid;

  try {
    if (method === 'notifications/initialized' || method?.startsWith('notifications/')) {
      if (id === undefined || id === null) {
        return res.status(202).end();
      }
      return res.json({ jsonrpc: '2.0', id, result: {} });
    }

    if (method === 'initialize') {
      return res.json({
        jsonrpc: '2.0',
        id,
        result: {
          protocolVersion: '2024-11-05',
          capabilities: { tools: {} },
          serverInfo: { name: 'phone-bridge-mcp', version: '1.0.0' },
        },
      });
    }

    if (method === 'ping') {
      return res.json({ jsonrpc: '2.0', id, result: {} });
    }

    if (method === 'tools/list') {
      return res.json({ jsonrpc: '2.0', id, result: { tools: MCP_TOOLS } });
    }

    if (method === 'tools/call') {
      const toolName = params?.name;
      const args = params?.arguments || {};
      let content = [];

      if (toolName === 'phone_list_devices') {
        const snap = await adminDb.collection('devices').where('ownerId', '==', uid).limit(20).get();
        const list = snap.docs.map((d) => ({
          deviceId: d.id,
          ...d.data(),
          isOnline: Boolean(connectedDevices.get(d.id)?.ws.readyState === 1),
        }));
        content = [{ type: 'text', text: JSON.stringify(list, null, 2) }];
      } else if (toolName === 'phone_get_status') {
        const out = await sendDeviceCommand(uid, args.deviceId, 'get_device_info', {}, 'mcp');
        content = [{ type: 'text', text: JSON.stringify(out, null, 2) }];
      } else if (toolName === 'phone_screenshot') {
        const out = await sendDeviceCommand(uid, args.deviceId, 'take_screenshot', { maxWidth: args.maxWidth || 720 }, 'mcp');
        const shot = out.result;
        content = [
          {
            type: 'image',
            data: shot.imageBase64,
            mimeType: shot.mimeType || 'image/jpeg',
          },
          {
            type: 'text',
            text: JSON.stringify({
              deviceId: out.deviceId,
              deviceWidth: shot.deviceWidth,
              deviceHeight: shot.deviceHeight,
              activePackage: shot.activePackage,
            }),
          },
        ];
      } else if (toolName === 'phone_get_ui_tree') {
        const out = await sendDeviceCommand(uid, args.deviceId, 'get_ui_tree', {}, 'mcp');
        content = [{ type: 'text', text: JSON.stringify(out.result, null, 2) }];
      } else if (toolName === 'phone_gesture') {
        const g = args.gesture || 'tap';
        const out = await sendDeviceCommand(uid, args.deviceId, g, args, 'mcp');
        content = [{ type: 'text', text: JSON.stringify(out.result) }];
      } else if (toolName === 'phone_system_action') {
        let out;
        if (args.operation === 'press_key') {
          out = await sendDeviceCommand(uid, args.deviceId, 'global_action', { key: args.key || 'home' }, 'mcp');
        } else if (args.operation === 'input_text') {
          out = await sendDeviceCommand(uid, args.deviceId, 'input_text', { text: args.text || '', append: Boolean(args.append) }, 'mcp');
        } else if (args.operation === 'list_apps') {
          out = await sendDeviceCommand(uid, args.deviceId, 'list_apps', {}, 'mcp');
        } else if (args.operation === 'open_app') {
          out = await sendDeviceCommand(uid, args.deviceId, 'open_app', { packageName: args.packageName }, 'mcp');
        } else {
          throw new Error('Unsupported operation: ' + args.operation);
        }
        content = [{ type: 'text', text: JSON.stringify(out.result, null, 2) }];
      } else if (toolName === 'phone_list_files') {
        const out = await sendDeviceCommand(uid, args.deviceId, 'list_files', { path: args.path || '/' }, 'mcp');
        content = [{ type: 'text', text: JSON.stringify(out.result, null, 2) }];
      } else if (toolName === 'phone_read_file') {
        const out = await sendDeviceCommand(uid, args.deviceId, 'read_file', {
          path: args.path,
          encoding: args.encoding || 'utf8',
        }, 'mcp');
        content = [{ type: 'text', text: JSON.stringify(out.result, null, 2) }];
      } else if (toolName === 'phone_write_file') {
        const op = args.operation || 'write';
        let out;
        if (op === 'mkdir') {
          out = await sendDeviceCommand(uid, args.deviceId, 'mkdir', { path: args.path }, 'mcp');
        } else if (op === 'delete') {
          out = await sendDeviceCommand(uid, args.deviceId, 'delete_file', { path: args.path }, 'mcp');
        } else if (op === 'rename') {
          out = await sendDeviceCommand(uid, args.deviceId, 'rename_file', { from: args.path, to: args.toPath }, 'mcp');
        } else {
          out = await sendDeviceCommand(uid, args.deviceId, 'write_file', {
            path: args.path,
            content: args.content || '',
            encoding: args.encoding || 'utf8',
            append: Boolean(args.append),
          }, 'mcp');
        }
        content = [{ type: 'text', text: JSON.stringify(out.result, null, 2) }];
      } else if (toolName === 'phone_adb_shell') {
        const command = typeof args.command === 'string' ? args.command.trim() : '';
        if (!command) {
          throw new Error('phone_adb_shell requires a non-empty "command" string');
        }
        const shellParams = { command };
        if (args.timeoutMs !== undefined) {
          shellParams.timeoutMs = args.timeoutMs;
        }
        const out = await sendDeviceCommand(uid, args.deviceId, 'adb_shell', shellParams, 'mcp');
        const r = out.result || {};
        const stdout = typeof r.stdout === 'string' ? r.stdout : '';
        const stderr = typeof r.stderr === 'string' ? r.stderr : '';
        const combined = typeof r.output === 'string' ? r.output : '';
        const header = [
          `exitCode: ${typeof r.exitCode === 'number' ? r.exitCode : 'null'}`,
          ...(typeof r.durationMs === 'number' ? [`durationMs: ${r.durationMs}`] : []),
          ...(typeof r.adbConnected === 'boolean' ? [`adbConnected: ${r.adbConnected}`] : []),
          ...(r.truncated ? ['truncated: true (output was cut off)'] : []),
        ].join('\n');
        const sections = stdout || stderr
          ? `--- stdout ---\n${stdout || '(empty)'}\n--- stderr ---\n${stderr || '(empty)'}`
          : `--- output ---\n${combined || '(empty)'}`;
        content = [{ type: 'text', text: `${header}\n\n${sections}` }];
      } else if (toolName === 'phone_adb_status') {
        const out = await sendDeviceCommand(uid, args.deviceId, 'adb_status', {}, 'mcp');
        content = [{ type: 'text', text: JSON.stringify(out.result, null, 2) }];
      } else {
        throw new Error(`Unknown MCP tool: ${toolName}`);
      }

      return res.json({
        jsonrpc: '2.0',
        id,
        result: { content, isError: false },
      });
    }

    return res.status(404).json({
      jsonrpc: '2.0',
      id,
      error: { code: -32601, message: `Method not found: ${method}` },
    });
  } catch (err) {
    return res.json({
      jsonrpc: '2.0',
      id,
      result: {
        isError: true,
        content: [{ type: 'text', text: `Error: ${err.message}` }],
      },
    });
  }
});

// Static Frontend
app.use(express.static(path.join(__dirname, 'public')));
app.get('*', (req, res) => {
  if (req.path.startsWith('/api/') || req.path === '/mcp') {
    return res.status(404).json({ ok: false, error: 'غير موجود' });
  }
  return res.sendFile(path.join(__dirname, 'public', 'index.html'));
});

const server = http.createServer(app);
const wss = new WebSocketServer({ noServer: true, maxPayload: 20 * 1024 * 1024 });

server.on('upgrade', async (request, socket, head) => {
  try {
    const parsed = new URL(request.url, 'http://localhost');
    if (parsed.pathname !== '/ws/device') {
      socket.destroy();
      return;
    }

    const deviceId = parsed.searchParams.get('deviceId') || '';
    const secret = parsed.searchParams.get('secret') || '';
    if (!deviceId || !secret) {
      socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
      socket.destroy();
      return;
    }

    const secSnap = await adminDb.collection('deviceSecrets').doc(deviceId).get();
    if (!secSnap.exists) {
      socket.write('HTTP/1.1 401 Unauthorized\r\n\r\n');
      socket.destroy();
      return;
    }

    const secData = secSnap.data();
    const incomingHash = sha256Hex(secret);
    if (!timingSafeEqualHex(incomingHash, secData.secretHash || '')) {
      socket.write('HTTP/1.1 403 Forbidden\r\n\r\n');
      socket.destroy();
      return;
    }

    wss.handleUpgrade(request, socket, head, (ws) => {
      wss.emit('connection', ws, { deviceId, ownerId: secData.ownerId });
    });
  } catch (err) {
    socket.destroy();
  }
});

wss.on('connection', async (ws, meta) => {
  const { deviceId, ownerId } = meta;

  // Replace stale socket if phone reconnected across Wi-Fi / 4G
  const prev = connectedDevices.get(deviceId);
  if (prev && prev.ws !== ws) {
    for (const [, p] of prev.pending) {
      clearTimeout(p.timer);
      p.reject(new Error('أعاد الهاتف تأسيس الاتصال'));
    }
    try {
      prev.ws.terminate();
    } catch (_) {}
  }

  const connEntry = {
    ws,
    ownerId,
    isAlive: true,
    pending: new Map(),
  };
  connectedDevices.set(deviceId, connEntry);

  await adminDb.collection('devices').doc(deviceId).set(
    {
      isOnline: true,
      lastSeenAt: Date.now(),
    },
    { merge: true }
  ).catch(() => {});

  ws.on('pong', () => {
    connEntry.isAlive = true;
  });

  ws.on('message', async (rawBuf) => {
    connEntry.isAlive = true;
    try {
      const msg = JSON.parse(rawBuf.toString('utf8'));
      if (msg.type === 'device_status' && msg.info) {
        const info = msg.info;
        await adminDb.collection('devices').doc(deviceId).set(
          {
            isOnline: true,
            lastSeenAt: Date.now(),
            batteryLevel: typeof info.batteryLevel === 'number' ? info.batteryLevel : -1,
            screenWidth: Number(info.screenWidth || 1080),
            screenHeight: Number(info.screenHeight || 2400),
            activePackage: String(info.activePackage || '').slice(0, 160),
            accessibilityEnabled: Boolean(info.accessibilityEnabled),
            storageEnabled: Boolean(info.storageEnabled),
            // Only overwrite when the phone reports them, so older app
            // versions don't clear a previously persisted ADB state.
            ...(typeof info.adbPaired === 'boolean' ? { adbPaired: info.adbPaired } : {}),
            ...(typeof info.adbConnected === 'boolean' ? { adbConnected: info.adbConnected } : {}),
          },
          { merge: true }
        ).catch(() => {});
        return;
      }

      if (msg.type === 'command_result' && msg.id) {
        const pendingReq = connEntry.pending.get(msg.id);
        if (pendingReq) {
          clearTimeout(pendingReq.timer);
          connEntry.pending.delete(msg.id);
          if (msg.ok) {
            pendingReq.resolve(msg.result || {});
          } else {
            pendingReq.reject(new Error(msg.error || 'فشل تنفيذ الأمر على الهاتف'));
          }
        }
      }
    } catch (_) {
      // Ignore malformed frame
    }
  });

  ws.on('close', () => {
    const current = connectedDevices.get(deviceId);
    if (current && current.ws === ws) {
      for (const [, p] of current.pending) {
        clearTimeout(p.timer);
        p.reject(new Error('انقطع اتصال الهاتف أثناء تنفيذ الأمر'));
      }
      connectedDevices.delete(deviceId);
      adminDb.collection('devices').doc(deviceId).set(
        {
          isOnline: false,
          lastSeenAt: Date.now(),
        },
        { merge: true }
      ).catch(() => {});
    }
  });
});

// Server-side WebSocket heartbeat check
setInterval(() => {
  for (const [deviceId, entry] of connectedDevices.entries()) {
    if (!entry.isAlive) {
      connectedDevices.delete(deviceId);
      try {
        entry.ws.terminate();
      } catch (_) {}
      adminDb.collection('devices').doc(deviceId).set(
        { isOnline: false, lastSeenAt: Date.now() },
        { merge: true }
      ).catch(() => {});
      continue;
    }
    entry.isAlive = false;
    try {
      entry.ws.ping();
    } catch (_) {}
  }
}, 28000).unref();

const port = Number(process.env.PORT) || 8080;
// Cloud Run (K_SERVICE) and Render (PORT/RENDER) both require binding all
// interfaces; plain local runs stay on loopback.
const host = process.env.K_SERVICE || process.env.PORT || process.env.RENDER
  ? '0.0.0.0'
  : '127.0.0.1';

server.listen(port, host, () => {
  console.log(`Server running at http://localhost:${port}`);
});
