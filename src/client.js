import { initializeApp } from 'firebase/app';
import {
  GoogleAuthProvider,
  getAuth,
  onAuthStateChanged,
  signInWithPopup,
  signOut,
} from 'firebase/auth';
import {
  collection,
  deleteDoc,
  doc,
  getFirestore,
  limit,
  onSnapshot,
  query,
  setDoc,
  where,
} from 'firebase/firestore';
import firebaseConfig from '../firebase-applet-config.json';

// Normalize 127.0.0.1 to localhost per Firebase Auth redirect domain requirements
const standaloneUrl = new URL(window.location.href);
if (standaloneUrl.hostname === '127.0.0.1') {
  standaloneUrl.hostname = 'localhost';
  window.location.replace(standaloneUrl.toString());
}

// Firebase web config comes from the server at runtime (/api/public-config,
// backed by env vars) so the same bundle works against a new Firebase
// project on Render; the bundled config is the fallback (Cloud Run/local).
let app;
let auth;
let db;
const firebaseReady = (async () => {
  let config = firebaseConfig;
  try {
    const resp = await fetch('/api/public-config');
    if (resp.ok) {
      const remote = await resp.json();
      if (remote && remote.apiKey && remote.projectId) config = remote;
    }
  } catch (_) {
    // Keep bundled fallback config.
  }
  app = initializeApp(config);
  auth = getAuth(app);
  db = getFirestore(app, config.firestoreDatabaseId || '(default)');
  onAuthStateChanged(auth, handleAuthStateChanged);
})();

const OperationType = {
  CREATE: 'create',
  UPDATE: 'update',
  DELETE: 'delete',
  LIST: 'list',
  GET: 'get',
  WRITE: 'write',
};

function handleFirestoreError(error, operationType, path) {
  const u = auth?.currentUser;
  const errInfo = {
    error: error instanceof Error ? error.message : String(error),
    operationType,
    path,
    authInfo: {
      userId: u?.uid || null,
      email: u?.email || null,
      emailVerified: u?.emailVerified || null,
      isAnonymous: u?.isAnonymous || null,
      tenantId: u?.tenantId || null,
      providerInfo:
        u?.providerData?.map((p) => ({
          providerId: p.providerId,
          email: p.email,
        })) || [],
    },
  };
  console.error('Firestore Error: ', JSON.stringify(errInfo));
  showToast('خطأ في صلاحيات البيانات: ' + errInfo.error);
  throw new Error(JSON.stringify(errInfo));
}

// Application State
let currentUser = null;
let unsubscribers = [];
let pairedDevices = [];
let activeDeviceId = '';
let lastScreenMeta = { deviceWidth: 1080, deviceHeight: 2400 };
let liveStreamTimer = null;
let lastCaptureAt = 0;
let captureInFlight = false;
let currentDirPath = '/';
let currentLoadedFileBase64 = null;
let latestGeneratedApiKey = '';

// DOM Helpers
const $ = (id) => document.getElementById(id);

let toastTimer = null;
function showToast(msg) {
  const el = $('toast');
  if (!el) return;
  el.textContent = msg;
  el.classList.remove('hidden');
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => el.classList.add('hidden'), 4200);
}

function showStandaloneAuthFallback(customMsg) {
  const banner = $('standalone-auth-banner');
  const link = $('open-standalone-link');
  const msg = $('standalone-auth-msg');
  if (link) link.href = standaloneUrl.toString();
  if (customMsg && msg) msg.textContent = customMsg;
  banner?.classList.remove('hidden');
}

if (window.self !== window.top) {
  showStandaloneAuthFallback('أنت تتصفح من نافذة معاينة مدمجة — لتسجيل الدخول عبر Google افتح التطبيق في متصفح مستقل.');
}

async function ensureSignedIn() {
  await firebaseReady;
  if (auth.currentUser) {
    return auth.currentUser;
  }
  const checkUrl = new URL(window.location.href);
  if (checkUrl.hostname === '127.0.0.1') {
    checkUrl.hostname = 'localhost';
    window.location.replace(checkUrl.toString());
    return null;
  }
  try {
    const cred = await signInWithPopup(auth, new GoogleAuthProvider());
    $('standalone-auth-banner')?.classList.add('hidden');
    return cred.user;
  } catch (err) {
    const code = err?.code || '';
    if (
      code === 'auth/popup-blocked' ||
      code === 'auth/popup-closed-by-user' ||
      code === 'auth/cancelled-popup-request' ||
      code === 'auth/unauthorized-domain'
    ) {
      showStandaloneAuthFallback('تعذر فتح نافذة تسجيل الدخول المنبثقة — اضغط للفتح في تبويب متصفح مستقل.');
    }
    showToast('لم يكتمل تسجيل الدخول: ' + (err?.message || code));
    return null;
  }
}

async function authedFetch(url, options = {}) {
  const user = await ensureSignedIn();
  if (!user) throw new Error('يلزم تسجيل الدخول أولاً');
  const idToken = await user.getIdToken();
  const resp = await fetch(url, {
    ...options,
    headers: {
      'Content-Type': 'application/json',
      ...(options.headers || {}),
      Authorization: `Bearer ${idToken}`,
    },
  });
  const data = await resp.json().catch(() => ({}));
  if (!resp.ok || data.ok === false) {
    throw new Error(data.error || `HTTP ${resp.status}`);
  }
  return data;
}

async function runPhoneCommand(action, params = {}) {
  const data = await authedFetch('/api/v1/command', {
    method: 'POST',
    body: JSON.stringify({
      deviceId: activeDeviceId || 'default',
      action,
      params,
    }),
  });
  return data.result;
}

// Keep the sticky tabs parked exactly under the (variable-height) topbar.
const topbarEl = document.querySelector('.topbar');
if (topbarEl && 'ResizeObserver' in window) {
  const syncTopbarHeight = () =>
    document.documentElement.style.setProperty('--topbar-h', `${topbarEl.offsetHeight}px`);
  new ResizeObserver(syncTopbarHeight).observe(topbarEl);
  syncTopbarHeight();
}

// Tabs switching (overview quick actions reuse the tab buttons)
document.querySelectorAll('.quick-action[data-goto]').forEach((btn) => {
  btn.addEventListener('click', () => {
    document.querySelector(`.tab-btn[data-tab="${btn.dataset.goto}"]`)?.click();
  });
});
document.querySelectorAll('.tab-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    document.querySelectorAll('.tab-btn').forEach((b) => b.classList.remove('active'));
    document.querySelectorAll('.tab-panel').forEach((p) => p.classList.add('hidden'));
    btn.classList.add('active');
    const target = $(btn.dataset.tab);
    target?.classList.remove('hidden');
    btn.scrollIntoView({ block: 'nearest', inline: 'nearest' });
    // Opening the screen tab with a connected phone fetches a fresh shot
    // right away (throttled, and never pops a sign-in by itself).
    if (btn.dataset.tab === 'screen-tab' && currentUser && !liveStreamTimer) {
      const active = pairedDevices.find((d) => d.id === activeDeviceId);
      if (active?.isOnline && Date.now() - lastCaptureAt > 15000) {
        capturePhoneScreen(true);
      }
    }
  });
});

// Auth UI bindings
$('signin-btn')?.addEventListener('click', () => ensureSignedIn());
$('signout-btn')?.addEventListener('click', async () => {
  stopLiveStream();
  await firebaseReady;
  await signOut(auth);
  showToast('تم تسجيل الخروج');
});

function cleanupListeners() {
  unsubscribers.forEach((u) => {
    try {
      u();
    } catch (_) {}
  });
  unsubscribers = [];
}

function handleAuthStateChanged(user) {
  cleanupListeners();
  currentUser = user;

  if (!user) {
    $('signin-btn')?.classList.remove('hidden');
    $('signout-btn')?.classList.add('hidden');
    $('auth-user-label')?.classList.add('hidden');
    pairedDevices = [];
    activeDeviceId = '';
    renderDevicesDropdown();
    renderApiKeys([]);
    renderAutomations([]);
    renderCommandLogs([]);
    return;
  }

  $('signin-btn')?.classList.add('hidden');
  $('signout-btn')?.classList.remove('hidden');
  const userLabel = $('auth-user-label');
  if (userLabel) {
    userLabel.textContent = user.displayName || user.email || 'متصل';
    userLabel.classList.remove('hidden');
  }

  // 1. Paired Devices Listener
  const devQuery = query(collection(db, 'devices'), where('ownerId', '==', user.uid), limit(25));
  unsubscribers.push(
    onSnapshot(
      devQuery,
      (snap) => {
        const docs = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
        docs.sort((a, b) => (b.lastSeenAt || 0) - (a.lastSeenAt || 0));
        pairedDevices = docs;
        if (!activeDeviceId || !pairedDevices.some((d) => d.id === activeDeviceId)) {
          const onlineDev = pairedDevices.find((d) => d.isOnline);
          activeDeviceId = onlineDev ? onlineDev.id : pairedDevices[0]?.id || '';
        }
        renderDevicesDropdown();
      },
      (err) => handleFirestoreError(err, OperationType.LIST, 'devices')
    )
  );

  // 2. API Keys Listener
  const keysQuery = query(collection(db, 'apiKeys'), where('ownerId', '==', user.uid), limit(25));
  unsubscribers.push(
    onSnapshot(
      keysQuery,
      (snap) => {
        const keys = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
        keys.sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0));
        renderApiKeys(keys);
      },
      (err) => handleFirestoreError(err, OperationType.LIST, 'apiKeys')
    )
  );

  // 3. Saved Automations Listener
  const autoQuery = query(collection(db, 'automations'), where('ownerId', '==', user.uid), limit(40));
  unsubscribers.push(
    onSnapshot(
      autoQuery,
      (snap) => {
        const items = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
        items.sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0));
        renderAutomations(items);
      },
      (err) => handleFirestoreError(err, OperationType.LIST, 'automations')
    )
  );

  // 4. Command Audit Logs Listener
  const logsQuery = query(collection(db, 'commandLogs'), where('ownerId', '==', user.uid), limit(40));
  unsubscribers.push(
    onSnapshot(
      logsQuery,
      (snap) => {
        const logs = snap.docs.map((d) => ({ id: d.id, ...d.data() }));
        logs.sort((a, b) => (b.createdAt || 0) - (a.createdAt || 0));
        renderCommandLogs(logs.slice(0, 25));
      },
      (err) => handleFirestoreError(err, OperationType.LIST, 'commandLogs')
    )
  );
}

function renderOverviewStatus(active) {
  const name = $('overview-device-name');
  const conn = $('overview-connection');
  const bat = $('overview-battery');
  const app = $('overview-active-app');
  const pairing = $('overview-pairing-state');
  if (name) name.textContent = active ? active.deviceName || active.model || 'هاتف أندرويد' : '—';
  if (conn) conn.textContent = active ? (active.isOnline ? 'متصل مباشر' : 'غير متصل حالياً') : 'غير متصل';
  if (bat) {
    bat.textContent =
      active && typeof active.batteryLevel === 'number' && active.batteryLevel >= 0
        ? `${active.batteryLevel}%`
        : '—';
  }
  if (app && active?.activePackage) app.textContent = active.activePackage;
  if (pairing) {
    pairing.textContent = active
      ? 'الهاتف مربوط — ولّد رمزاً جديداً لربط جهاز آخر (صالح 10 دقائق).'
      : 'ولّد رمزاً من 6 أرقام وأدخله في تطبيق الهاتف (صالح 10 دقائق).';
  }
}

function renderDevicesDropdown() {
  const sel = $('device-select');
  const pill = $('active-device-pill');
  const statusText = $('active-device-status-text');
  const unpairBtn = $('unpair-device-btn');
  if (!sel) return;

  sel.innerHTML = '';
  if (!pairedDevices.length) {
    const opt = document.createElement('option');
    opt.value = '';
    opt.textContent = '— لا توجد أجهزة مربوطة —';
    sel.appendChild(opt);
    pill?.classList.remove('online');
    pill?.classList.add('offline');
    if (statusText) statusText.textContent = 'لا يوجد هاتف';
    unpairBtn?.classList.add('hidden');
    renderOverviewStatus(null);
    return;
  }

  pairedDevices.forEach((dev) => {
    const opt = document.createElement('option');
    opt.value = dev.id;
    const st = dev.isOnline ? 'متصل ●' : 'غير متصل';
    const bat = typeof dev.batteryLevel === 'number' && dev.batteryLevel >= 0 ? ` (${dev.batteryLevel}%)` : '';
    opt.textContent = `${dev.deviceName || dev.model}${bat} — ${st}`;
    if (dev.id === activeDeviceId) opt.selected = true;
    sel.appendChild(opt);
  });

  const active = pairedDevices.find((d) => d.id === activeDeviceId) || pairedDevices[0];
  unpairBtn?.classList.remove('hidden');
  renderOverviewStatus(active);

  if (active?.isOnline) {
    pill?.classList.add('online');
    pill?.classList.remove('offline');
    const bat = active.batteryLevel >= 0 ? ` • ${active.batteryLevel}%` : '';
    if (statusText) statusText.textContent = `متصل${bat}`;
  } else {
    pill?.classList.remove('online');
    pill?.classList.add('offline');
    if (statusText) statusText.textContent = 'غير متصل';
  }
}

$('device-select')?.addEventListener('change', (e) => {
  activeDeviceId = e.target.value;
  renderDevicesDropdown();
});

$('unpair-device-btn')?.addEventListener('click', async () => {
  if (!activeDeviceId) return;
  const active = pairedDevices.find((d) => d.id === activeDeviceId);
  const name = active?.deviceName || active?.model || 'هذا الهاتف';
  if (!window.confirm(`إلغاء ربط «${name}»؟ ستحتاج رمز ربط جديداً لإعادة وصله.`)) return;
  try {
    await authedFetch(`/api/devices/${encodeURIComponent(activeDeviceId)}`, { method: 'DELETE' });
    showToast('تم إلغاء ربط الجهاز');
  } catch (err) {
    showToast(err.message);
  }
});

// Pairing Code Generation
$('generate-pair-code-btn')?.addEventListener('click', async () => {
  const btn = $('generate-pair-code-btn');
  try {
    btn.disabled = true;
    const data = await authedFetch('/api/pair/create', { method: 'POST', body: '{}' });
    $('pairing-code-value').textContent = data.code;
    $('pairing-code-expiry').textContent = 'أدخل هذا الرمز في تطبيق الهاتف خلال 10 دقائق';
    $('copy-pair-code-btn').disabled = false;
    showToast('تم توليد رمز الربط: ' + data.code);
  } catch (err) {
    showToast(err.message);
  } finally {
    btn.disabled = false;
  }
});

$('copy-pair-code-btn')?.addEventListener('click', () => {
  const code = $('pairing-code-value')?.textContent?.trim();
  if (code && /^\d{6}$/.test(code)) {
    navigator.clipboard.writeText(code);
    showToast('تم نسخ رمز الربط');
  }
});

// ============================================================================
// TAB 1: Screen Capture, Interactive Touch/Swipe & UI Inspector
// ============================================================================
async function capturePhoneScreen(silent = false) {
  if (captureInFlight) return;
  captureInFlight = true;
  try {
    const shot = await runPhoneCommand('take_screenshot', { maxWidth: 720, quality: 74 });
    lastCaptureAt = Date.now();
    const img = $('phone-screen-img');
    const placeholder = $('phone-screen-placeholder');
    if (shot?.imageBase64 && img) {
      img.src = `data:${shot.mimeType || 'image/jpeg'};base64,${shot.imageBase64}`;
      img.classList.remove('hidden');
      placeholder?.classList.add('hidden');
      lastScreenMeta = {
        deviceWidth: shot.deviceWidth || 1080,
        deviceHeight: shot.deviceHeight || 2400,
      };
      const overviewApp = $('overview-active-app');
      if (overviewApp && shot.activePackage) overviewApp.textContent = shot.activePackage;
      const metaBadge = $('screen-meta-badge');
      if (metaBadge) {
        metaBadge.textContent = `${lastScreenMeta.deviceWidth}×${lastScreenMeta.deviceHeight}${shot.activePackage ? ' • ' + shot.activePackage : ''}`;
      }
    }
  } catch (err) {
    if (!silent) showToast(err.message);
    else stopLiveStream();
  } finally {
    captureInFlight = false;
  }
}

function stopLiveStream() {
  if (liveStreamTimer) {
    clearInterval(liveStreamTimer);
    liveStreamTimer = null;
  }
  const btn = $('toggle-live-stream-btn');
  if (btn) btn.textContent = 'البث التلقائي';
}

$('capture-screen-btn')?.addEventListener('click', () => capturePhoneScreen(false));
$('placeholder-capture-btn')?.addEventListener('click', (e) => {
  e.stopPropagation(); // don't also send a tap to the phone viewport
  capturePhoneScreen(false);
});

$('toggle-live-stream-btn')?.addEventListener('click', async () => {
  if (liveStreamTimer) {
    stopLiveStream();
    return;
  }
  const user = await ensureSignedIn();
  if (!user) return;
  $('toggle-live-stream-btn').textContent = 'إيقاف البث ■';
  await capturePhoneScreen(false);
  liveStreamTimer = setInterval(() => capturePhoneScreen(true), 1700);
});

$('refresh-info-btn')?.addEventListener('click', async () => {
  try {
    const info = await runPhoneCommand('get_device_info', {});
    const overviewName = $('overview-device-name');
    if (overviewName && info.deviceName) overviewName.textContent = info.deviceName;
    const overviewBat = $('overview-battery');
    if (overviewBat && typeof info.batteryLevel === 'number') {
      overviewBat.textContent = `${info.batteryLevel}%`;
    }
    const overviewApp = $('overview-active-app');
    if (overviewApp && info.activePackage) overviewApp.textContent = info.activePackage;
    showToast(
      `${info.deviceName} • أندرويد ${info.androidVersion} • بطارية ${info.batteryLevel}%`
    );
  } catch (err) {
    showToast(err.message);
  }
});

// Pointer tap & drag-swipe directly on phone viewport
let pointerStart = null;
const viewport = $('phone-viewport');

function viewportToDeviceCoords(clientX, clientY) {
  const img = $('phone-screen-img');
  const targetEl = img && !img.classList.contains('hidden') ? img : viewport;
  const rect = targetEl.getBoundingClientRect();
  const relX = Math.max(0, Math.min(1, (clientX - rect.left) / Math.max(1, rect.width)));
  const relY = Math.max(0, Math.min(1, (clientY - rect.top) / Math.max(1, rect.height)));
  return {
    x: Math.round(relX * lastScreenMeta.deviceWidth),
    y: Math.round(relY * lastScreenMeta.deviceHeight),
    localX: clientX - viewport.getBoundingClientRect().left,
    localY: clientY - viewport.getBoundingClientRect().top,
  };
}

function spawnTapRipple(x, y) {
  const r = document.createElement('div');
  r.className = 'tap-ripple';
  r.style.left = `${x}px`;
  r.style.top = `${y}px`;
  viewport?.appendChild(r);
  setTimeout(() => r.remove(), 500);
}

viewport?.addEventListener('pointerdown', (e) => {
  const img = $('phone-screen-img');
  if (!img || img.classList.contains('hidden')) return;
  pointerStart = {
    time: Date.now(),
    ...viewportToDeviceCoords(e.clientX, e.clientY),
  };
});

viewport?.addEventListener('pointerup', async (e) => {
  if (!pointerStart) return;
  const start = pointerStart;
  pointerStart = null;

  const end = viewportToDeviceCoords(e.clientX, e.clientY);
  const dx = end.x - start.x;
  const dy = end.y - start.y;
  const dist = Math.hypot(dx, dy);
  const elapsed = Date.now() - start.time;

  spawnTapRipple(end.localX, end.localY);

  try {
    if (dist > 45) {
      await runPhoneCommand('swipe', {
        x1: start.x,
        y1: start.y,
        x2: end.x,
        y2: end.y,
        durationMs: Math.min(900, Math.max(220, elapsed)),
      });
    } else if (elapsed > 600) {
      await runPhoneCommand('long_press', { x: start.x, y: start.y, durationMs: elapsed });
    } else {
      await runPhoneCommand('tap', { x: start.x, y: start.y });
    }
    setTimeout(() => capturePhoneScreen(true), 650);
  } catch (err) {
    showToast(err.message);
  }
});

// System Nav Buttons
async function triggerGlobalNav(key) {
  try {
    await runPhoneCommand('global_action', { key });
    setTimeout(() => capturePhoneScreen(true), 700);
  } catch (err) {
    showToast(err.message);
  }
}

$('nav-back-btn')?.addEventListener('click', () => triggerGlobalNav('back'));
$('nav-home-btn')?.addEventListener('click', () => triggerGlobalNav('home'));
$('nav-recents-btn')?.addEventListener('click', () => triggerGlobalNav('recents'));

$('send-text-btn')?.addEventListener('click', async () => {
  const input = $('remote-text-input');
  const text = input?.value || '';
  if (!text) return;
  try {
    await runPhoneCommand('input_text', { text, append: false });
    input.value = '';
    showToast('تم إرسال النص إلى الحقل النشط');
    setTimeout(() => capturePhoneScreen(true), 550);
  } catch (err) {
    showToast(err.message);
  }
});

$('load-apps-btn')?.addEventListener('click', async () => {
  try {
    const res = await runPhoneCommand('list_apps', {});
    const sel = $('installed-apps-select');
    sel.innerHTML = '';
    const apps = (res.apps || []).sort((a, b) => a.name.localeCompare(b.name));
    apps.forEach((appItem) => {
      const opt = document.createElement('option');
      opt.value = appItem.packageName;
      opt.textContent = `${appItem.name} (${appItem.packageName})`;
      sel.appendChild(opt);
    });
    showToast(`تم جلب ${apps.length} تطبيق`);
  } catch (err) {
    showToast(err.message);
  }
});

$('launch-app-btn')?.addEventListener('click', async () => {
  const pkg = $('installed-apps-select')?.value;
  if (!pkg) return showToast('اختر تطبيقاً أولاً');
  try {
    await runPhoneCommand('open_app', { packageName: pkg });
    showToast('تم فتح التطبيق على الهاتف');
    setTimeout(() => capturePhoneScreen(true), 1100);
  } catch (err) {
    showToast(err.message);
  }
});

$('inspect-ui-btn')?.addEventListener('click', async () => {
  try {
    const tree = await runPhoneCommand('get_ui_tree', {});
    const container = $('ui-nodes-container');
    container.innerHTML = '';
    const nodes = tree.nodes || [];
    if (!nodes.length) {
      container.innerHTML = '<div class="empty-state">لا توجد عناصر مقروءة في النافذة الحالية.</div>';
      return;
    }
    nodes.forEach((n) => {
      const row = document.createElement('div');
      row.className = 'ui-node-item';
      const label = n.text || n.desc || n.id || n.type || 'عنصر';
      const infoDiv = document.createElement('div');
      const strong = document.createElement('strong');
      strong.textContent = label;
      const meta = document.createElement('div');
      meta.style.fontSize = '0.75rem';
      meta.style.color = 'var(--text-muted)';
      meta.textContent = `${n.type || ''} • (${n.centerX}, ${n.centerY})${n.clickable ? ' • قابل للنقر' : ''}${n.editable ? ' • حقل إدخال' : ''}`;
      infoDiv.appendChild(strong);
      infoDiv.appendChild(meta);

      const tapBtn = document.createElement('button');
      tapBtn.className = 'btn btn-sm';
      tapBtn.textContent = 'نقر';
      tapBtn.addEventListener('click', async () => {
        try {
          await runPhoneCommand('tap', { x: n.centerX, y: n.centerY });
          setTimeout(() => capturePhoneScreen(true), 650);
        } catch (err) {
          showToast(err.message);
        }
      });

      row.appendChild(infoDiv);
      row.appendChild(tapBtn);
      container.appendChild(row);
    });
  } catch (err) {
    showToast(err.message);
  }
});

// ============================================================================
// TAB 2: Direct Phone File Explorer & Editor
// ============================================================================
function formatBytes(bytes) {
  if (!bytes || bytes <= 0) return '0 B';
  const units = ['B', 'KB', 'MB', 'GB'];
  let idx = 0;
  let val = bytes;
  while (val >= 1024 && idx < units.length - 1) {
    val /= 1024;
    idx++;
  }
  return `${val.toFixed(idx === 0 ? 0 : 1)} ${units[idx]}`;
}

async function loadPhoneDirectory(dirPath) {
  try {
    const res = await runPhoneCommand('list_files', { path: dirPath || '/' });
    currentDirPath = res.path || '/';
    $('current-dir-input').value = currentDirPath;

    const container = $('file-list-container');
    container.innerHTML = '';
    const items = res.items || [];
    if (!items.length) {
      container.innerHTML = '<div class="empty-state">المجلد فارغ.</div>';
      return;
    }

    items.forEach((item) => {
      const row = document.createElement('div');
      row.className = 'file-row';

      const meta = document.createElement('div');
      meta.className = 'file-meta';

      const nameEl = document.createElement('div');
      nameEl.className = 'file-name';
      nameEl.textContent = `${item.isDir ? '📁 ' : '📄 '}${item.name}`;

      const subEl = document.createElement('div');
      subEl.className = 'file-sub';
      const dateStr = item.lastModified ? new Date(item.lastModified).toLocaleString('ar-SA') : '';
      subEl.textContent = item.isDir ? `مجلد • ${dateStr}` : `${formatBytes(item.size)} • ${dateStr}`;

      meta.appendChild(nameEl);
      meta.appendChild(subEl);
      row.appendChild(meta);

      row.addEventListener('click', () => {
        if (item.isDir) {
          loadPhoneDirectory(item.path);
        } else {
          openPhoneFile(item.path, item.name);
        }
      });

      container.appendChild(row);
    });
  } catch (err) {
    showToast(err.message);
  }
}

function isImageFilename(name) {
  return /\.(png|jpe?g|webp|gif|bmp)$/i.test(name || '');
}

async function openPhoneFile(filePath, fileName) {
  try {
    const isImg = isImageFilename(fileName || filePath);
    const res = await runPhoneCommand('read_file', {
      path: filePath,
      encoding: isImg ? 'base64' : 'utf8',
    });

    $('editor-filepath-input').value = res.path;
    $('editor-file-status').textContent = `${res.name} (${formatBytes(res.size)})`;
    $('download-phone-file-btn').disabled = false;
    $('delete-phone-file-btn').disabled = false;

    const imgPreview = $('file-image-preview');
    const editor = $('file-editor-textarea');

    if (isImg) {
      currentLoadedFileBase64 = res.content;
      imgPreview.src = `data:image/*;base64,${res.content}`;
      imgPreview.classList.remove('hidden');
      editor.classList.add('hidden');
    } else {
      currentLoadedFileBase64 = null;
      imgPreview.classList.add('hidden');
      editor.classList.remove('hidden');
      editor.value = res.content || '';
    }
  } catch (err) {
    showToast(err.message);
  }
}

$('refresh-files-btn')?.addEventListener('click', () => loadPhoneDirectory($('current-dir-input').value));
$('go-dir-btn')?.addEventListener('click', () => loadPhoneDirectory($('current-dir-input').value));
$('up-dir-btn')?.addEventListener('click', () => {
  const parts = currentDirPath.split('/').filter(Boolean);
  parts.pop();
  loadPhoneDirectory('/' + parts.join('/'));
});

document.querySelectorAll('.quick-dir-btn').forEach((btn) => {
  btn.addEventListener('click', () => loadPhoneDirectory(btn.dataset.dir));
});

$('new-file-btn')?.addEventListener('click', () => {
  const base = currentDirPath.endsWith('/') ? currentDirPath : currentDirPath + '/';
  $('editor-filepath-input').value = `${base}new-note.txt`;
  $('file-image-preview').classList.add('hidden');
  $('file-editor-textarea').classList.remove('hidden');
  $('file-editor-textarea').value = '';
  $('file-editor-textarea').focus();
  $('editor-file-status').textContent = 'ملف جديد — اكتب المحتوى واضغط «حفظ على الهاتف»';
});

$('new-folder-btn')?.addEventListener('click', async () => {
  const folderName = window.prompt('اسم المجلد الجديد:');
  if (!folderName) return;
  const base = currentDirPath.endsWith('/') ? currentDirPath : currentDirPath + '/';
  try {
    await runPhoneCommand('mkdir', { path: `${base}${folderName.trim()}` });
    showToast('تم إنشاء المجلد على الهاتف');
    loadPhoneDirectory(currentDirPath);
  } catch (err) {
    showToast(err.message);
  }
});

$('save-phone-file-btn')?.addEventListener('click', async () => {
  const targetPath = $('editor-filepath-input')?.value?.trim();
  if (!targetPath) return showToast('حدد مسار الملف أولاً');
  try {
    await runPhoneCommand('write_file', {
      path: targetPath,
      content: $('file-editor-textarea').value,
      encoding: 'utf8',
      append: false,
    });
    showToast('تم حفظ الملف على الهاتف مباشرة');
    loadPhoneDirectory(currentDirPath);
  } catch (err) {
    showToast(err.message);
  }
});

$('delete-phone-file-btn')?.addEventListener('click', async () => {
  const targetPath = $('editor-filepath-input')?.value?.trim();
  if (!targetPath) return;
  if (!window.confirm(`هل تريد حذف ${targetPath} من الهاتف؟`)) return;
  try {
    await runPhoneCommand('delete_file', { path: targetPath });
    $('editor-filepath-input').value = '';
    $('file-editor-textarea').value = '';
    $('download-phone-file-btn').disabled = true;
    $('delete-phone-file-btn').disabled = true;
    showToast('تم حذف الملف من الهاتف');
    loadPhoneDirectory(currentDirPath);
  } catch (err) {
    showToast(err.message);
  }
});

$('download-phone-file-btn')?.addEventListener('click', () => {
  const targetPath = $('editor-filepath-input')?.value?.trim() || 'file.txt';
  const name = targetPath.split('/').pop() || 'file.txt';
  let blob;
  if (currentLoadedFileBase64) {
    const bin = atob(currentLoadedFileBase64);
    const bytes = new Uint8Array(bin.length);
    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
    blob = new Blob([bytes]);
  } else {
    blob = new Blob([$('file-editor-textarea').value], { type: 'text/plain;charset=utf-8' });
  }
  const a = document.createElement('a');
  a.href = URL.createObjectURL(blob);
  a.download = name;
  a.click();
  URL.revokeObjectURL(a.href);
});

$('upload-file-input')?.addEventListener('change', async (e) => {
  const file = e.target.files?.[0];
  if (!file) return;
  if (file.size > 5 * 1024 * 1024) {
    showToast('الحد الأقصى للرفع المباشر 5 ميجابايت');
    e.target.value = '';
    return;
  }
  const reader = new FileReader();
  reader.onload = async () => {
    try {
      const dataUrl = String(reader.result || '');
      const b64 = dataUrl.includes(',') ? dataUrl.split(',')[1] : dataUrl;
      const base = currentDirPath.endsWith('/') ? currentDirPath : currentDirPath + '/';
      await runPhoneCommand('write_file', {
        path: `${base}${file.name}`,
        content: b64,
        encoding: 'base64',
        append: false,
      });
      showToast(`تم رفع ${file.name} إلى الهاتف`);
      loadPhoneDirectory(currentDirPath);
    } catch (err) {
      showToast(err.message);
    } finally {
      e.target.value = '';
    }
  };
  reader.readAsDataURL(file);
});

// ============================================================================
// TAB 3: Wireless ADB Shell Terminal (UID 2000)
// ============================================================================
let adbCommandHistory = [];
let adbHistoryIndex = -1;
let adbOutputStarted = false;

function renderAdbStatus(status) {
  const pill = $('adb-status-pill');
  const text = $('adb-status-text');
  if (!pill || !text) return;
  pill.classList.toggle('online', Boolean(status?.adbConnected));
  pill.classList.toggle('offline', !status?.adbConnected);
  if (status?.adbConnected) {
    const port = status.adbConnectPort ? ` :${status.adbConnectPort}` : '';
    text.textContent = `ADB متصل${port}`;
  } else if (status?.adbPaired) {
    text.textContent = 'ADB مقترن — غير متصل حالياً';
  } else {
    text.textContent = 'ADB غير مقترن بعد';
  }
  pill.title = status?.adbLastError ? `آخر خطأ: ${status.adbLastError}` : '';
}

async function refreshAdbStatus(silent = false) {
  try {
    const status = await runPhoneCommand('adb_status', {});
    renderAdbStatus(status);
    return status;
  } catch (err) {
    const text = $('adb-status-text');
    if (text) text.textContent = 'تعذر فحص حالة ADB';
    if (!silent) showToast(err.message);
    return null;
  }
}

function appendAdbOutput(text) {
  const out = $('adb-output');
  if (!out) return;
  if (!adbOutputStarted) {
    out.textContent = '';
    adbOutputStarted = true;
  }
  out.textContent += text;
  out.scrollTop = out.scrollHeight;
}

function withTrailingNewline(text) {
  return text.endsWith('\n') ? text : text + '\n';
}

async function runAdbCommand(rawCommand) {
  const command = String(rawCommand || '').trim();
  if (!command) return showToast('اكتب أمراً أولاً');
  const runBtn = $('adb-run-btn');
  const meta = $('adb-result-meta');
  adbCommandHistory.push(command);
  adbHistoryIndex = adbCommandHistory.length;
  appendAdbOutput(`$ ${command}\n`);
  if (meta) meta.textContent = 'جارٍ تنفيذ الأمر على الهاتف…';
  if (runBtn) runBtn.disabled = true;
  try {
    const res = await runPhoneCommand('adb_shell', { command });
    const stdout = typeof res?.stdout === 'string' ? res.stdout : '';
    const stderr = typeof res?.stderr === 'string' ? res.stderr : '';
    if (stdout) appendAdbOutput(withTrailingNewline(stdout));
    if (stderr) appendAdbOutput(`[stderr]\n${withTrailingNewline(stderr)}`);
    if (!stdout && !stderr) {
      appendAdbOutput(res?.output ? withTrailingNewline(String(res.output)) : '(لا توجد مخرجات)\n');
    }
    const exitCode = typeof res?.exitCode === 'number' ? res.exitCode : null;
    appendAdbOutput(`[exit code: ${exitCode === null ? '—' : exitCode}]\n\n`);
    if (meta) {
      const parts = [`رمز الخروج: ${exitCode === null ? 'غير معروف' : exitCode}`];
      if (typeof res?.durationMs === 'number') parts.push(`المدة: ${res.durationMs} مللي ثانية`);
      if (res?.truncated) parts.push('تنبيه: تم اقتطاع المخرجات الطويلة');
      meta.textContent = parts.join(' • ');
    }
    if (res?.adbConnected) {
      renderAdbStatus({ adbConnected: true, adbPaired: true });
    }
  } catch (err) {
    appendAdbOutput(`[error] ${err.message}\n\n`);
    if (meta) meta.textContent = 'فشل تنفيذ الأمر';
    showToast(err.message);
  } finally {
    if (runBtn) runBtn.disabled = false;
    $('adb-command-input')?.focus();
  }
}

$('tab-btn-adb')?.addEventListener('click', () => {
  // Only auto-check when signed in, so browsing tabs never pops a sign-in.
  if (currentUser) refreshAdbStatus(true);
});

$('adb-status-btn')?.addEventListener('click', () => refreshAdbStatus(false));

$('adb-run-btn')?.addEventListener('click', () => runAdbCommand($('adb-command-input')?.value));

$('adb-clear-btn')?.addEventListener('click', () => {
  const out = $('adb-output');
  if (out) out.textContent = 'جاهز — ستظهر مخرجات الأوامر هنا.';
  adbOutputStarted = false;
  const meta = $('adb-result-meta');
  if (meta) meta.textContent = 'تم مسح المخرجات.';
});

document.querySelectorAll('.adb-preset-btn').forEach((btn) => {
  btn.addEventListener('click', () => {
    const input = $('adb-command-input');
    if (input) input.value = btn.dataset.command || '';
    runAdbCommand(btn.dataset.command);
  });
});

$('adb-command-input')?.addEventListener('keydown', (e) => {
  if (e.key === 'Enter') {
    e.preventDefault();
    runAdbCommand(e.target.value);
  } else if (e.key === 'ArrowUp' && adbCommandHistory.length) {
    e.preventDefault();
    adbHistoryIndex = Math.max(0, adbHistoryIndex - 1);
    e.target.value = adbCommandHistory[adbHistoryIndex] || '';
  } else if (e.key === 'ArrowDown' && adbCommandHistory.length) {
    e.preventDefault();
    adbHistoryIndex = Math.min(adbCommandHistory.length, adbHistoryIndex + 1);
    e.target.value = adbCommandHistory[adbHistoryIndex] || '';
  }
});

// ============================================================================
// TAB 4: AI Apps & MCP Configuration
// ============================================================================
function updateIntegrationSnippets() {
  const origin = window.location.origin;
  const sampleKey = latestGeneratedApiKey || 'pb_YOUR_GENERATED_KEY';

  const mcpJson = {
    mcpServers: {
      'phone-bridge': {
        url: `${origin}/mcp`,
        headers: {
          Authorization: `Bearer ${sampleKey}`,
        },
      },
    },
  };
  const mcpEl = $('mcp-config-snippet');
  if (mcpEl) mcpEl.textContent = JSON.stringify(mcpJson, null, 2);

  const curlEl = $('rest-curl-snippet');
  if (curlEl) {
    curlEl.textContent = `curl -X POST "${origin}/api/v1/command" \\
  -H "Authorization: Bearer ${sampleKey}" \\
  -H "Content-Type: application/json" \\
  -d '{"action":"list_files","params":{"path":"/Download"}}'`;
  }
}
updateIntegrationSnippets();

$('create-api-key-btn')?.addEventListener('click', async () => {
  const label = $('new-key-label-input')?.value?.trim() || 'تطبيق ذكاء اصطناعي / MCP';
  try {
    const res = await authedFetch('/api/keys', {
      method: 'POST',
      body: JSON.stringify({ label }),
    });
    latestGeneratedApiKey = res.apiKey;
    $('newly-created-key-val').textContent = res.apiKey;
    $('newly-created-key-box').classList.remove('hidden');
    $('new-key-label-input').value = '';
    updateIntegrationSnippets();
    showToast('تم توليد مفتاح الربط بنجاح');
  } catch (err) {
    showToast(err.message);
  }
});

$('copy-new-key-btn')?.addEventListener('click', () => {
  if (latestGeneratedApiKey) {
    navigator.clipboard.writeText(latestGeneratedApiKey);
    showToast('تم نسخ المفتاح');
  }
});

$('copy-mcp-config-btn')?.addEventListener('click', () => {
  const txt = $('mcp-config-snippet')?.textContent || '';
  navigator.clipboard.writeText(txt);
  showToast('تم نسخ إعداد MCP');
});

function renderApiKeys(keys) {
  const box = $('api-keys-list');
  if (!box) return;
  box.innerHTML = '';
  if (!keys.length) {
    box.innerHTML = '<div class="empty-state">لا توجد مفاتيح نشطة حالياً — أنشئ مفتاحاً لربط تطبيقات الذكاء الاصطناعي.</div>';
    return;
  }
  keys.forEach((k) => {
    const row = document.createElement('div');
    row.className = 'stack-item';
    const info = document.createElement('div');
    const strong = document.createElement('strong');
    strong.textContent = k.label;
    const sub = document.createElement('div');
    sub.style.fontSize = '0.78rem';
    sub.style.color = 'var(--text-muted)';
    sub.textContent = `${k.keyPrefix} • آخر استخدام: ${new Date(k.lastUsedAt || k.createdAt).toLocaleString('ar-SA')}`;
    info.appendChild(strong);
    info.appendChild(sub);

    const delBtn = document.createElement('button');
    delBtn.className = 'btn btn-danger btn-sm';
    delBtn.textContent = 'إلغاء';
    delBtn.addEventListener('click', async () => {
      try {
        await authedFetch(`/api/keys/${encodeURIComponent(k.id)}`, { method: 'DELETE' });
        showToast('تم إلغاء المفتاح');
      } catch (err) {
        showToast(err.message);
      }
    });

    row.appendChild(info);
    row.appendChild(delBtn);
    box.appendChild(row);
  });
}

// ============================================================================
// TAB 5: Saved Automations (Direct Browser Firestore Writes) & Command Logs
// ============================================================================
$('automation-form')?.addEventListener('submit', async (e) => {
  e.preventDefault();
  const user = await ensureSignedIn();
  if (!user) return;

  const title = $('auto-title-input').value.trim().slice(0, 80);
  const actionType = $('auto-type-select').value;
  const targetValue = $('auto-target-input').value.trim().slice(0, 240);
  const payloadText = $('auto-payload-input').value.slice(0, 2000);

  if (!title || !targetValue) return;

  const autoRef = doc(collection(db, 'automations'));
  try {
    await setDoc(autoRef, {
      ownerId: user.uid,
      title,
      actionType,
      targetValue,
      payloadText,
      createdAt: Date.now(),
    });
    $('auto-title-input').value = '';
    $('auto-payload-input').value = '';
    showToast('تم حفظ الاختصار');
  } catch (err) {
    handleFirestoreError(err, OperationType.CREATE, `automations/${autoRef.id}`);
  }
});

function renderAutomations(items) {
  const box = $('automations-list');
  if (!box) return;
  box.innerHTML = '';
  if (!items.length) {
    box.innerHTML = '<div class="empty-state">لا توجد اختصارات محفوظة بعد.</div>';
    return;
  }

  items.forEach((item) => {
    const row = document.createElement('div');
    row.className = 'stack-item';

    const info = document.createElement('div');
    const strong = document.createElement('strong');
    strong.textContent = item.title;
    const sub = document.createElement('div');
    sub.style.fontSize = '0.78rem';
    sub.style.color = 'var(--text-muted)';
    sub.textContent = `${item.actionType} → ${item.targetValue}`;
    info.appendChild(strong);
    info.appendChild(sub);

    const actions = document.createElement('div');
    actions.className = 'toolbar-row';

    const runBtn = document.createElement('button');
    runBtn.className = 'btn btn-sm';
    runBtn.textContent = 'تشغيل';
    runBtn.addEventListener('click', async () => {
      try {
        if (item.actionType === 'write_note') {
          await runPhoneCommand('write_file', {
            path: item.targetValue,
            content: (item.payloadText || '') + '\n',
            encoding: 'utf8',
            append: true,
          });
        } else if (item.actionType === 'open_app') {
          await runPhoneCommand('open_app', { packageName: item.targetValue });
        } else if (item.actionType === 'global_action') {
          await runPhoneCommand('global_action', { key: item.targetValue });
        } else if (item.actionType === 'list_dir') {
          document.getElementById('tab-btn-files')?.click();
          await loadPhoneDirectory(item.targetValue);
        }
        showToast(`تم تنفيذ: ${item.title}`);
      } catch (err) {
        showToast(err.message);
      }
    });

    const delBtn = document.createElement('button');
    delBtn.className = 'btn btn-danger btn-sm';
    delBtn.textContent = 'حذف';
    delBtn.addEventListener('click', async () => {
      try {
        await deleteDoc(doc(db, 'automations', item.id));
      } catch (err) {
        handleFirestoreError(err, OperationType.DELETE, `automations/${item.id}`);
      }
    });

    actions.appendChild(runBtn);
    actions.appendChild(delBtn);
    row.appendChild(info);
    row.appendChild(actions);
    box.appendChild(row);
  });
}

function renderCommandLogs(logs) {
  const box = $('command-logs-list');
  if (!box) return;
  box.innerHTML = '';
  if (!logs.length) {
    box.innerHTML = '<div class="empty-state">لم تُسجّل أي أوامر بعد.</div>';
    return;
  }

  logs.forEach((log) => {
    const row = document.createElement('div');
    row.className = 'stack-item';
    const info = document.createElement('div');
    const strong = document.createElement('strong');
    strong.textContent = log.summary || log.action;
    const sub = document.createElement('div');
    sub.style.fontSize = '0.76rem';
    sub.style.color = 'var(--text-muted)';
    const srcMap = { web: 'لوحة الويب', mcp: 'بروتوكول MCP (ذكاء اصطناعي)', api: 'واجهة API' };
    sub.textContent = `${srcMap[log.source] || log.source} • ${new Date(log.createdAt).toLocaleTimeString('ar-SA')}`;
    info.appendChild(strong);
    info.appendChild(sub);

    const badge = document.createElement('span');
    badge.className = `status-pill ${log.status === 'ok' ? 'online' : 'offline'}`;
    badge.textContent = log.status === 'ok' ? 'نجح' : 'تنبيه';

    row.appendChild(info);
    row.appendChild(badge);
    box.appendChild(row);
  });
}
