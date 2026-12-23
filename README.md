# PhoneBridge

Automated Android phone ↔ cloud web dashboard bridge using official Android APIs (`AccessibilityService` + `MANAGE_EXTERNAL_STORAGE`), a Node.js/Express/WebSocket/Firestore backend, a browser dashboard, a CLI connector (`bridge-cli.mjs`), and a Streamable HTTP MCP endpoint (`/mcp`).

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
│           └── BootReceiver.java                       # Auto-start on device boot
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
- Android SDK with `build-tools/35.0.0` and `platforms/android-35/android.jar` (update `BUILD_TOOLS` / `ANDROID_JAR` in `android-app/build-apk.sh` if installed elsewhere)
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
```
