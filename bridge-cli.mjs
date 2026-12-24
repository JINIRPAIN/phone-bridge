#!/usr/bin/env node
/**
 * Local Antigravity Phone Bridge CLI Connector
 * Uses PHONE_BRIDGE_API_KEY environment variable (proxy-swapped via credential-card)
 * or optional .bridge-session.json fallback to connect to the live Cloud Run bridge.
 *
 * Usage:
 *   node bridge-cli.mjs devices
 *   node bridge-cli.mjs status
 *   node bridge-cli.mjs screenshot [output.jpg]
 *   node bridge-cli.mjs ui
 *   node bridge-cli.mjs tap <x> <y>
 *   node bridge-cli.mjs swipe <x1> <y1> <x2> <y2>
 *   node bridge-cli.mjs key <home|back|recents|notifications>
 *   node bridge-cli.mjs type <text>
 *   node bridge-cli.mjs apps
 *   node bridge-cli.mjs open <packageName>
 *   node bridge-cli.mjs ls [path]
 *   node bridge-cli.mjs cat <path>
 *   node bridge-cli.mjs write <path> <textContent>
 *   node bridge-cli.mjs shell <command...>   (ADB shell, UID 2000; exits with the remote exit code)
 *   node bridge-cli.mjs adb-status
 */
import fs from 'node:fs';
import path from 'node:path';

const DEFAULT_SERVER_URL = 'https://phone-bridge-1049224351255.europe-west3.run.app';
const SESSION_FILE = path.join(process.cwd(), '.bridge-session.json');

function loadSession() {
  const envKey = process.env.PHONE_BRIDGE_API_KEY || '';
  const envUrl = process.env.PHONE_BRIDGE_URL || DEFAULT_SERVER_URL;
  if (envKey) {
    return { serverUrl: envUrl, apiKey: envKey };
  }
  if (fs.existsSync(SESSION_FILE)) {
    return JSON.parse(fs.readFileSync(SESSION_FILE, 'utf8'));
  }
  throw new Error('PHONE_BRIDGE_API_KEY غير مضبوط بعد. احفظ المفتاح في بطاقة الاعتماد الآمنة أولاً.');
}

async function callApi(endpoint, method = 'GET', body = null) {
  const { serverUrl, apiKey } = loadSession();
  const res = await fetch(`${serverUrl.replace(/\/$/, '')}${endpoint}`, {
    method,
    headers: {
      Authorization: `Bearer ${apiKey}`,
      'Content-Type': 'application/json',
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const data = await res.json();
  if (!res.ok || data.ok === false) {
    throw new Error(data.error || `HTTP ${res.status}`);
  }
  return data;
}

const [, , cmd, ...args] = process.argv;

async function main() {
  if (cmd === 'config') {
    const [serverUrl, apiKey] = args;
    if (!serverUrl || !apiKey) {
      throw new Error('Usage: node bridge-cli.mjs config <SERVER_URL> <pb_...>');
    }
    fs.writeFileSync(SESSION_FILE, JSON.stringify({ serverUrl, apiKey }, null, 2), { mode: 0o600 });
    console.log('Saved PhoneBridge CLI session configuration.');
    return;
  }

  if (cmd === 'devices') {
    const out = await callApi('/api/v1/devices');
    console.log(JSON.stringify(out.devices, null, 2));
    return;
  }

  if (cmd === 'status') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'get_device_info', params: {} });
    console.log(JSON.stringify(out, null, 2));
    return;
  }

  if (cmd === 'screenshot') {
    const outFile = args[0] || '/tmp/phone-screen.jpg';
    const out = await callApi('/api/v1/command', 'POST', { action: 'take_screenshot', params: { maxWidth: 720 } });
    fs.writeFileSync(outFile, Buffer.from(out.result.imageBase64, 'base64'));
    console.log(JSON.stringify({
      savedTo: outFile,
      deviceWidth: out.result.deviceWidth,
      deviceHeight: out.result.deviceHeight,
      activePackage: out.result.activePackage,
    }, null, 2));
    return;
  }

  if (cmd === 'ui') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'get_ui_tree', params: {} });
    console.log(JSON.stringify(out.result, null, 2));
    return;
  }

  if (cmd === 'tap') {
    const [x, y] = args.map(Number);
    const out = await callApi('/api/v1/command', 'POST', { action: 'tap', params: { x, y } });
    console.log(JSON.stringify(out.result));
    return;
  }

  if (cmd === 'swipe') {
    const [x1, y1, x2, y2] = args.map(Number);
    const out = await callApi('/api/v1/command', 'POST', { action: 'swipe', params: { x1, y1, x2, y2 } });
    console.log(JSON.stringify(out.result));
    return;
  }

  if (cmd === 'key') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'global_action', params: { key: args[0] || 'home' } });
    console.log(JSON.stringify(out.result));
    return;
  }

  if (cmd === 'type') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'input_text', params: { text: args.join(' ') } });
    console.log(JSON.stringify(out.result));
    return;
  }

  if (cmd === 'apps') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'list_apps', params: {} });
    console.log(JSON.stringify(out.result, null, 2));
    return;
  }

  if (cmd === 'open') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'open_app', params: { packageName: args[0] } });
    console.log(JSON.stringify(out.result));
    return;
  }

  if (cmd === 'ls') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'list_files', params: { path: args[0] || '/' } });
    console.log(JSON.stringify(out.result, null, 2));
    return;
  }

  if (cmd === 'cat') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'read_file', params: { path: args[0], encoding: 'utf8' } });
    console.log(out.result.content);
    return;
  }

  if (cmd === 'write') {
    const [targetPath, ...rest] = args;
    const out = await callApi('/api/v1/command', 'POST', {
      action: 'write_file',
      params: { path: targetPath, content: rest.join(' '), encoding: 'utf8' },
    });
    console.log(JSON.stringify(out.result));
    return;
  }

  if (cmd === 'shell') {
    const command = args.join(' ').trim();
    if (!command) {
      throw new Error('Usage: node bridge-cli.mjs shell <command...>');
    }
    const out = await callApi('/api/v1/command', 'POST', { action: 'adb_shell', params: { command } });
    const result = out.result || {};
    const stdout = typeof result.stdout === 'string' ? result.stdout : '';
    const stderr = typeof result.stderr === 'string' ? result.stderr : '';
    if (stdout || stderr) {
      if (stdout) process.stdout.write(stdout);
      if (stderr) process.stderr.write(stderr);
    } else if (typeof result.output === 'string' && result.output) {
      process.stdout.write(result.output);
    }
    if (result.truncated) {
      process.stderr.write('[phone-bridge] output truncated\n');
    }
    // Mirror the remote exit code; a null code (timeout/killed) is a failure.
    process.exitCode = typeof result.exitCode === 'number' && result.exitCode >= 0
      ? result.exitCode
      : 1;
    return;
  }

  if (cmd === 'adb-status') {
    const out = await callApi('/api/v1/command', 'POST', { action: 'adb_status', params: {} });
    console.log(JSON.stringify(out.result ?? out, null, 2));
    return;
  }

  console.log('Commands: devices, status, screenshot, ui, tap, swipe, key, type, apps, open, ls, cat, write, shell, adb-status');
}

main().catch((err) => {
  console.error('Error:', err.message);
  process.exit(1);
});
