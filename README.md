# PhoneBridge

Automated Android phone ↔ cloud web dashboard bridge using official Android APIs (`AccessibilityService` + `MANAGE_EXTERNAL_STORAGE`), a Node.js/Express/WebSocket/Firestore backend, a browser dashboard, a CLI connector (`bridge-cli.mjs`), and a Streamable HTTP MCP endpoint (`/mcp`).

It also embeds a **full ADB Wireless engine inside the APK** (no Shizuku, no Termux, no PC): notification inline-reply pairing, mDNS/NSD discovery of `_adb-tls-pairing._tcp` / `_adb-tls-connect._tcp`, TLS 1.3 + SPAKE2 pairing, and ADB shell (UID 2000) exposed in the web dashboard terminal, the MCP server (`phone_adb_shell`), and the CLI (`bridge-cli.mjs shell ...`).

Since v1.2.0 both the Android app and the web dashboard share a **blurry-glass (glassmorphism) interface**: deep-navy aurora gradient background with soft teal/violet glows, frosted translucent cards (`backdrop-filter` on web; translucent gradients + RenderEffect blur on Android 12+), teal→cyan gradient primary buttons, and glass inputs/badges — styling only, no functional changes.

The web dashboard layout was later simplified (information architecture only, all features preserved): a single top bar (brand, device picker, connection pill, sign-in/out), six short tabs — Overview (device/battery/active-app status, quick actions, and the pairing code + APK download, with first-time setup steps collapsed), Screen, Files, ADB terminal, Automations, and Keys & Log (API keys/MCP config plus the command log) — with long help text collapsed behind toggles, one primary action per section, 44px touch targets, and a horizontally scrolling tab bar that fits phone widths without page overflow.

## Project Structure

```text
.
├── android-app/
│   ├── build-apk.sh                                    # Builds & signs PhoneBridge.apk (aapt2 + javac + d8 + zipalign + apksigner)
│   └── app/src/main/
│       ├── AndroidManifest.xml
│       ├── res/
│       │   ├── drawable/ic_launcher.xml
│       │   ├── values/strings.xml                      # Contains default_server_url
│       │   └── xml/accessibility_service_config.xml
│       └── java/com/phonebridge/agent/
│           ├── MainActivity.java                       # Arabic RTL UI, permission toggles, 6-digit pairing
│           ├── BridgeForegroundService.java            # Auto-reconnect WSS tunnel & RPC router
│           ├── BridgeAccessibilityService.java         # Screenshots, UI tree, tap/swipe/nav/input_text
│           ├── FileBridge.java                         # Shared-storage list/read/write/mkdir/delete/rename
│           ├── WsClient.java                           # RFC 6455 TLS WebSocket client with keepalive ping
│           ├── BootReceiver.java                       # Auto-start on device boot
│           ├── AdbManager.java                         # NSD discovery, pairing orchestration, shell/status API
│           ├── AdbPairingReceiver.java                 # Notification RemoteInput pairing-code receiver
│           ├── AdbPairingCodeParser.java               # Auto-fill: pairing code/IP:port extraction from Settings screen
│           ├── AdbPairingClient.java                   # TLS+SPAKE2 pairing, PeerInfo exchange
│           ├── AdbClient.java                          # CNXN/STLS/TLS connect + shell,v2,raw execution
│           ├── AdbIdentity.java                        # RSA keypair + self-signed cert, TLS exporter
│           ├── AdbCrypto.java                          # HKDF/AES-GCM, Android pubkey, cert DER builder
│           ├── Spake25519.java                         # BoringSSL-compatible SPAKE2 over Edwards25519
│           ├── McpConfigHelper.java                    # Step 4 card: bridge links + mcp_config.json generator
│           └── AdbPacket.java                          # ADB 24-byte packet codec
│   └── tests/AdbOfflineTest.java                       # Offline JVM tests for the ADB crypto/protocol
├── src/
│   └── client.js                                       # Web dashboard client source (bundled by esbuild)
├── public/
│   ├── index.html                                      # Web dashboard HTML
│   ├── styles.css                                      # Web dashboard CSS
│   ├── app.bundle.js                                   # Bundled client JS
│   └── downloads/
│       └── phone-bridge.apk                            # Prebuilt signed companion APK (if present)
├── server.js                                           # Express + ws + firebase-admin + MCP server
├── bridge-cli.mjs                                      # CLI connector for REST API
├── package.json
├── firebase-blueprint.json
├── firebase-applet-config.json                         # Firebase Web App config (replace for your own project)
├── .firebaserc                                         # Firebase project alias (replace for your own project)
├── firestore.rules                                     # Prototype Firestore security rules
├── eslint.config.js
├── .gitignore
├── .gcloudignore
└── README.md
```

> **Security Note:** `.bridge-session.json` (API keys), `android-app/keystore.jks` (signing keystore), `.env*`, `node_modules/`, and `android-app/build/` are intentionally excluded from the archive. If you publish or share this repo, regenerate your own keystore, API keys, and Firebase project config.

## 1. Build the Android APK

Prerequisites:
- JDK 11+ (`javac`, `keytool`)
- Android SDK with `build-tools/35.0.0` and `platforms/android-35/android.jar`. The build script looks at `$ANDROID_SDK_ROOT` / `$ANDROID_HOME`, then `~/workspace/android-sdk`, then `/opt/android-sdk`; override with `BUILD_TOOLS_VERSION`, `ANDROID_PLATFORM`, `OUT_APK`, `KEYSTORE_PATH` env vars. No external Java dependencies are needed — the ADB engine is pure Java on platform TLS.
- Python 3

Build command:

```bash
bash android-app/build-apk.sh "https://YOUR_SERVER_URL"
```

- The script updates `default_server_url` in `app/src/main/res/values/strings.xml`, compiles resources and Java sources (`minSdk 30`, `targetSdk 34`), creates a local `android-app/keystore.jks` if missing, and outputs the signed APK to `public/downloads/phone-bridge.apk`.
- On **Xiaomi HyperOS** or aggressive battery-saving ROMs, set Battery Saver to **No restrictions** and enable **Autostart** so the foreground service stays alive.

## 2. Run the Cloud Server & Web Dashboard Locally

Prerequisites:
- Node.js 22+ (or Bun)

```bash
npm install
npm run build
npm start
```

The server starts on `PORT` (default `8080`) and serves:
- Web Dashboard: `/`
- Health check: `/api/health`
- Pairing API: `/api/pair/create`, `/api/pair/claim`
- Device & Command REST API: `/api/v1/devices`, `/api/v1/command`
- API Key Management: `/api/keys`
- MCP Endpoint (Streamable HTTP): `/mcp`
- Device WebSocket Tunnel: `/ws/device`
- APK Download: `/downloads/phone-bridge.apk`

## 3. Deploy to Cloud Run & Firestore

Update `.firebaserc` and `firebase-applet-config.json` with your own Google Cloud / Firebase project if deploying to a new project.

1. Deploy `firestore.rules` to your Firestore database (`phone-bridge-db`).
2. Build the client bundle (`npm run build`) and deploy the directory to Google Cloud Run with `gcloud run deploy`.
3. Add the deployed Cloud Run URL to **Firebase Authentication → Authorized domains** if using Google Sign-In.

### النشر على Render (استضافة مجانية بديلة)

الخادم يُضبط بالكامل من متغيرات البيئة، فلا حاجة لتعديل الكود مع مشروع Firebase جديد:

1. أنشئ مشروع Firebase جديداً، وفعّل **Firestore** (قاعدة `(default)`) وانشر `firestore.rules` عليها، وفعّل تسجيل الدخول بـGoogle في **Authentication**.
2. أنشئ تطبيق ويب في المشروع وانسخ إعداداته العامة (`apiKey`/`authDomain`/`appId`/…).
3. من **Project settings → Service accounts** ولّد مفتاحاً خاصاً (JSON) — هذا سرّ، لا يُرفع إلى GitHub أبداً.
4. في Render: **New → Blueprint** واربط مستودع GitHub هذا (يقرأ `render.yaml`)، أو **New → Web Service** يدوياً: Build ‏`npm install && npm run build`، Start ‏`node server.js`، Health Check ‏`/api/health`.
5. عيّن متغيرات البيئة في Render: `FIREBASE_SERVICE_ACCOUNT_JSON` (محتوى ملف المفتاح كاملاً)، `FIREBASE_PROJECT_ID`، `FIRESTORE_DATABASE_ID=(default)`، و`FIREBASE_API_KEY`/`FIREBASE_AUTH_DOMAIN`/`FIREBASE_APP_ID`/`FIREBASE_MESSAGING_SENDER_ID`/`FIREBASE_STORAGE_BUCKET` من إعدادات تطبيق الويب.
6. أضف نطاق Render ‏(`<name>.onrender.com`) إلى **Firebase Authentication → Authorized domains**.
7. بعد النشر: حدّث رابط الخادم في تطبيق الهاتف (الخطوة 2) إلى رابط Render، وأعد ربط الهاتف برمز جديد، وولّد مفتاح `pb_` جديداً من اللوحة وحدّث إعداد MCP (`<render-url>/mcp`).

ملاحظة: خطة Render المجانية تنام بعد ~15 دقيقة خمول، فأول طلب بعدها يأخذ 30–60 ثانية حتى يستيقظ الخادم ويعيد الهاتف الاتصال.

## 4. Use `bridge-cli.mjs`

Set environment variables and run commands:

```bash
export PHONE_BRIDGE_URL="https://YOUR_SERVER_URL"
export PHONE_BRIDGE_API_KEY="pb_YOUR_GENERATED_KEY"

node bridge-cli.mjs devices
node bridge-cli.mjs status
node bridge-cli.mjs screenshot out.jpg
node bridge-cli.mjs ui
node bridge-cli.mjs tap 500 800
node bridge-cli.mjs apps
node bridge-cli.mjs open com.example.app
node bridge-cli.mjs ls /sdcard/Download
node bridge-cli.mjs adb-status
node bridge-cli.mjs shell id
node bridge-cli.mjs shell pm list packages -3
node bridge-cli.mjs shell ls /sdcard/Android/data
```

## 5. Embedded ADB Wireless (Shell UID 2000)

PhoneBridge pairs with the phone's own `adbd` over Android 11+ Wireless
debugging and then runs shell commands as the `shell` user (UID 2000) —
`pm`, `dumpsys`, `screencap`, `input`, reading/writing
`/sdcard/Android/data`, etc. No Shizuku, Termux, or computer is involved.

### Pairing flow (auto-fill + notification inline reply)

1. **التعبئة التلقائية للرمز** (auto-fill, on by default, Step 3 card):
   toggle ON = watcher active — يعمل تلقائياً عند فتح شاشة رمز الإقران.
   No arming tap is required: whenever the pairing screen is detected in
   Settings (and the accessibility service is enabled), the app reads the
   code and pairs automatically, including re-pairing while already paired.
   Tapping **بدء اقتران ADB عبر الإشعار** is now just a shortcut/fallback:
   it posts a high-priority notification with an inline reply field, starts
   NSD discovery for `_adb-tls-pairing._tcp`, and opens developer settings.
2. Enable **Wireless debugging**, tap **Pair device with pairing code**. A
   6-digit code and an `IP:port` are shown. **Do not leave this screen** —
   leaving cancels the code.
3. The watcher scans all Settings windows (the pairing UI is a dialog
   window on HyperOS and other ROMs, including nodes not marked visible),
   extracts the code (and `IP:port` hint), and pairs within seconds — no
   typing. The code is never logged, stored, or sent to the cloud server;
   it goes only to the phone's own `adbd` pairing connection. If pairing
   fails, the watcher stays active for a fresh code (only the exact failed
   code is deduped for ~60 s). Otherwise, pull down the notification shade,
   type the 6-digit code into the PhoneBridge notification reply, and send.
   The Step 3 card shows live auto-fill diagnostics — بانتظار فتح شاشة رمز
   الإقران / تم رصد شاشة الإقران… / تم التقاط الرمز، جارٍ الاقتران… /
   success / فشل: \<reason\> / خدمة تسهيل الاستخدام غير مفعّلة — persisted
   as state + timestamp only, never the code. The app discovers the pairing
   port automatically (mDNS), connects over TLS 1.3 with its own RSA
   certificate, runs the SPAKE2 exchange bound to the TLS exporter, and
   exchanges encrypted `PeerInfo` so `adbd` stores the app's public key.
4. After pairing, the app discovers `_adb-tls-connect._tcp`, tracks port
   changes, and reconnects automatically whenever wireless debugging
   reappears. A manual code/port fallback is available in the app if
   notifications are unavailable.

Notes:
- Wireless debugging turns itself off on reboot and usually when Wi-Fi
  disconnects; re-enable it in developer options and the app reconnects on
  its own (the pairing itself persists).
- Pairing needs the TLS keying-material exporter: public API on
  **Android 12+ (API 31+)**; on Android 11 (API 30) the app falls back to
  Conscrypt internals via reflection, which some ROMs block.
- The ADB private key is stored in app-private storage, wrapped with an
  Android Keystore AES-GCM key when available.

### Using the shell

- **Web dashboard:** «طرفية ADB (Shell)» tab — status pill, preset commands,
  terminal with stdout/stderr/exit code.
- **MCP:** `phone_adb_shell` (required `command`, optional `deviceId`,
  `timeoutMs`) and `phone_adb_status`.
- **CLI:** `node bridge-cli.mjs shell <command...>` (exit code propagates),
  `node bridge-cli.mjs adb-status`.
- **REST:** `POST /api/v1/command` with `action: "adb_shell"`,
  `params: {command, timeoutMs?, stdin?, binary?}` or `action: "adb_status"`.
  Output is capped at 256 KB per stream (`truncated` flag), default timeout
  30 s (max 120 s).

### In-app links & permanent MCP connection (Step 4 card)

The app's «الخطوة 4 — روابط الجسر والربط الدائم MCP» card has direct
tappable links to the cloud dashboard and the `/mcp` endpoint (derived from
the saved/default server URL), copy buttons for both, and a helper for the
"agent says it isn't connected to my phone in this conversation" problem:
that happens when `phone-bridge` was only added to one session/workspace.
The permanent fix is to register it **once** in the agent's **global** MCP
config — `~/.gemini/config/mcp_config.json` (Antigravity: ⋮ → MCP Servers →
View raw config; Remote/workspace sessions may use
`.agents/mcp_config.json`) — then restart/refresh MCP so it appears in
every new conversation:

```json
{
  "mcpServers": {
    "phone-bridge": {
      "serverUrl": "https://YOUR_SERVER_URL/mcp",
      "headers": { "Authorization": "Bearer pb_YOUR_KEY" }
    }
  }
}
```

The card generates this JSON ready to copy/share: generate a `pb_` key in
the dashboard's API keys section, optionally paste it into the card's
password field (memory-only, never persisted, cleared when the app leaves
the foreground), and copy the config. Never paste the key into a chat or
commit it to GitHub.

### Security implications

> **A `pb_` API key (or a signed-in dashboard session) now means full ADB
> shell access to the phone** — not root, but UID 2000 can read/write most
> of shared storage including `/sdcard/Android/data`, install/uninstall
> packages via `pm`, change settings, inject input, and capture the screen.
> Treat API keys like passwords, revoke unused keys, and only pair on
> phones you own. Shell commands are logged by length only, not content.

Web/API hardening notes:

- API keys and Firebase ID tokens are accepted **only** via the
  `Authorization: Bearer …` header. Keys in the URL query string
  (`?apiKey=…`) are rejected, since URLs leak into history and logs.
- Responses carry `X-Content-Type-Options: nosniff`,
  `Referrer-Policy: no-referrer`, `X-Frame-Options: DENY` /
  `frame-ancestors 'none'`, HSTS on HTTPS, and `Cache-Control: no-store`
  on `/api/*` and `/mcp`.
- `/api/health` is unauthenticated and returns only `{ ok: true }` — no
  tunnel counts or device hints for strangers who have just the URL.
- Pairing codes are single-use, expire after 10 minutes, are created
  without overwriting an existing code, and claim attempts are
  rate-limited per IP (20 per 10 minutes).
- Knowing the dashboard URL alone grants nothing: devices, keys, logs and
  commands are all scoped to the signed-in owner's UID (server checks +
  owner-only Firestore rules), so another Google account sees only its
  own (empty) workspace. The public exceptions are the dashboard page
  itself, `/api/health`, the MCP tool list description on `GET /mcp`, and
  the APK download.

