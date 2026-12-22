'use strict';

let nativePort = null;
let activeContentPort = null;
let reconnectTimer = null;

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
    const np = ensureNativePort();
    if (np) {
      try {
        np.postMessage(msg);
      } catch (_) {}
    }
  });

  port.onDisconnect.addListener(() => {
    if (activeContentPort === port) {
      activeContentPort = null;
    }
  });
});

ensureNativePort();
