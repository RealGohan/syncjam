'use strict';

let nativePort = null;
let activeContentPort = null;
let reconnectTimer = null;

function postNative(payload) {
  const np = ensureNativePort();
  if (!np) return false;
  try {
    np.postMessage(payload);
    return true;
  } catch (_) {
    return false;
  }
}

async function readYoutubeCookies(fallbackCookies) {
  const merged = {};
  const queries = [
    { url: 'https://music.youtube.com/' },
    { url: 'https://www.youtube.com/' },
    { domain: 'youtube.com' },
    { domain: 'youtube.com', partitionKey: {} },
  ];
  if (typeof browser !== 'undefined' && browser.cookies && browser.cookies.getAll) {
    for (const q of queries) {
      try {
        const list = await browser.cookies.getAll(q);
        if (Array.isArray(list)) {
          for (const c of list) {
            if (c && c.name && c.value && !(c.name in merged)) {
              merged[c.name] = c.value;
            }
          }
        }
      } catch (_) {}
    }
  }
  if (fallbackCookies && typeof fallbackCookies === 'object') {
    for (const [k, v] of Object.entries(fallbackCookies)) {
      if (k && v && !(k in merged)) {
        merged[k] = v;
      }
    }
  }
  return merged;
}

async function forwardAuthBundle(msg) {
  const cookies = await readYoutubeCookies(msg.cookies);
  const sapisid = cookies['SAPISID'] || '';
  const sapisid1p = cookies['__Secure-1PAPISID'] || '';
  const sapisid3p = cookies['__Secure-3PAPISID'] || '';
  if (!msg.loggedIn || (!sapisid && !sapisid1p && !sapisid3p)) {
    return;
  }
  const cookieHeader = Object.entries(cookies)
    .filter(([k, v]) => k && v)
    .map(([k, v]) => `${k}=${v}`)
    .join('; ');
  if (!cookieHeader) return;

  postNative({
    type: 'auth_bundle',
    cookieHeader,
    sapisid,
    sapisid1p,
    sapisid3p,
    apiKey: msg.apiKey || '',
    clientVersion: msg.clientVersion || '1.20241201.01.00',
    sessionIndex: Number(msg.sessionIndex) || 0,
    delegatedSessionId: msg.delegatedSessionId || '',
    visitorData: msg.visitorData || '',
    gl: msg.gl || 'US',
    userAgent: msg.userAgent || navigator.userAgent || '',
    accountLabel: msg.accountLabel || '',
  });
}

function ensureNativePort() {
  if (nativePort) return nativePort;
  try {
    nativePort = browser.runtime.connectNative('syncjam');
    nativePort.onMessage.addListener((msg) => {
      if (activeContentPort) {
        try {
          activeContentPort.postMessage(msg);
        } catch (_) {}
      }
    });
    nativePort.onDisconnect.addListener(() => {
      nativePort = null;
      if (!reconnectTimer) {
        reconnectTimer = setTimeout(() => {
          reconnectTimer = null;
          ensureNativePort();
        }, 1000);
      }
    });
    nativePort.postMessage({ type: 'bridge_ready' });
  } catch (_) {
    nativePort = null;
  }
  return nativePort;
}

browser.runtime.onConnect.addListener((port) => {
  if (port.name !== 'syncjam_page') return;
  if (port.sender && typeof port.sender.frameId === 'number' && port.sender.frameId !== 0) {
    return;
  }
  activeContentPort = port;
  ensureNativePort();

  port.onMessage.addListener((msg) => {
    if (!msg) return;
    if (msg.type === 'yt_auth_context') {
      forwardAuthBundle(msg);
      return;
    }
    postNative(msg);
  });

  port.onDisconnect.addListener(() => {
    if (activeContentPort === port) {
      activeContentPort = null;
    }
  });
});

ensureNativePort();
