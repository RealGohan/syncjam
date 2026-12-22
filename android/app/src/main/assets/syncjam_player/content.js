'use strict';

// Spoof page visibility and window focus before YouTube Music initializes (Firefox Video Background Play Fix pattern)
(function patchVisibility() {
  try {
    const pageWin = window.wrappedJSObject || window;
    const docProto = pageWin.Document ? pageWin.Document.prototype : null;
    if (docProto) {
      Object.defineProperty(docProto, 'hidden', {
        configurable: true,
        get: exportFunction(() => false, pageWin),
      });
      Object.defineProperty(docProto, 'visibilityState', {
        configurable: true,
        get: exportFunction(() => 'visible', pageWin),
      });
      Object.defineProperty(docProto, 'webkitHidden', {
        configurable: true,
        get: exportFunction(() => false, pageWin),
      });
      Object.defineProperty(docProto, 'webkitVisibilityState', {
        configurable: true,
        get: exportFunction(() => 'visible', pageWin),
      });
      docProto.hasFocus = exportFunction(() => true, pageWin);
    }
  } catch (_) {}

  const stopVis = (e) => {
    e.stopImmediatePropagation();
  };
  for (const evt of ['visibilitychange', 'webkitvisibilitychange', 'pagehide', 'freeze']) {
    window.addEventListener(evt, stopVis, true);
    document.addEventListener(evt, stopVis, true);
  }
  window.addEventListener(
    'blur',
    (e) => {
      if (e.target === window || e.target === document) {
        e.stopImmediatePropagation();
      }
    },
    true
  );
})();

(function initSyncJamBridge() {
  let port = null;
  let userPaused = false;
  let endedSent = false;
  let mainTrackStarted = false;
  let lastAdAt = 0;
  let lastUrl = location.href;
  let lastInteractionAt = 0;
  let lastStateKey = '';
  let lastPosTickAt = 0;

  const markInteraction = () => {
    lastInteractionAt = Date.now();
  };
  document.addEventListener('pointerdown', markInteraction, true);
  document.addEventListener('touchstart', markInteraction, true);
  document.addEventListener('keydown', markInteraction, true);

  function postToHost(payload) {
    try {
      if (!port) {
        port = browser.runtime.connect({ name: 'syncjam_page' });
        port.onMessage.addListener(handleHostCommand);
        port.onDisconnect.addListener(() => {
          port = null;
        });
      }
      port.postMessage(payload);
    } catch (_) {
      port = null;
    }
  }

  function resetTrackState() {
    userPaused = false;
    endedSent = false;
    mainTrackStarted = false;
    lastAdAt = 0;
    lastStateKey = '';
    lastPosTickAt = 0;
  }

  function emitPlaybackSnapshot(v, force) {
    if (!v) return;
    const adNow = isAdPlaying();
    const titleEl = document.querySelector('.title.ytmusic-player-bar');
    const artistEl = document.querySelector('.byline.ytmusic-player-bar');
    let title = titleEl ? titleEl.textContent.trim() : '';
    if (!title && document.title) {
      title = document.title.replace(/\s*-\s*YouTube Music\s*/i, '').trim();
    }
    if (title === 'YouTube Music') title = '';
    const artist = artistEl ? artistEl.textContent.replace(/\s+/g, ' ').trim() : '';
    const playing = !v.paused && !v.ended;
    const durSec = !adNow && Number.isFinite(v.duration) && v.duration > 0 ? v.duration : 0;
    const curSec = Number.isFinite(v.currentTime) && v.currentTime >= 0 ? v.currentTime : 0;
    const clampedSec = durSec > 0 ? Math.min(durSec, curSec) : curSec;
    const durationMs = Math.round(durSec * 1000);
    const positionMs = Math.round(clampedSec * 1000);
    const durBucket = Math.round(durationMs / 1000);
    const key = `${title}|${artist}|${playing}|${durBucket}`;
    const now = Date.now();
    if (force || key !== lastStateKey || (playing && now - lastPosTickAt >= 1800)) {
      lastStateKey = key;
      lastPosTickAt = now;
      postToHost({
        type: 'playback_update',
        title,
        artist,
        playing,
        positionMs,
        durationMs,
      });
    }
  }

  function seekVideoToSeconds(v, targetSec) {
    if (!Number.isFinite(targetSec)) return;
    const clamped = Number.isFinite(v.duration) && v.duration > 0
      ? Math.max(0, Math.min(v.duration, targetSec))
      : Math.max(0, targetSec);
    v.currentTime = clamped;
    emitPlaybackSnapshot(v, true);
  }

  function handleHostCommand(msg) {
    if (!msg || msg.type !== 'command') return;
    const cmd = msg.cmd;
    if (cmd === 'reset') {
      resetTrackState();
      return;
    }
    const v = document.querySelector('video');
    if (!v) return;
    if (cmd === 'pause') {
      userPaused = true;
      v.pause();
    } else if (cmd === 'play') {
      userPaused = false;
      v.muted = false;
      v.volume = 1;
      v.play().catch(() => {});
    } else if (cmd === 'toggle') {
      if (v.paused) {
        userPaused = false;
        v.muted = false;
        v.volume = 1;
        v.play().catch(() => {});
      } else {
        userPaused = true;
        v.pause();
      }
    } else if (cmd === 'seek_to') {
      seekVideoToSeconds(v, Number(msg.positionMs) / 1000);
    } else if (cmd === 'seek_by') {
      const cur = Number.isFinite(v.currentTime) ? v.currentTime : 0;
      seekVideoToSeconds(v, cur + Number(msg.deltaMs) / 1000);
    }
  }

  function isAdPlaying() {
    return !!document.querySelector('.ad-showing, .ad-interrupting');
  }

  function trySkipOrDismissPrompts() {
    const skipBtn = document.querySelector(
      '.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern'
    );
    if (skipBtn && typeof skipBtn.click === 'function') {
      skipBtn.click();
    }
    if (!userPaused) {
      const stillWatching = document.querySelector(
        'ytmusic-you-there-renderer #button, yt-confirm-dialog-renderer #confirm-button'
      );
      if (stillWatching && typeof stillWatching.click === 'function') {
        stillWatching.click();
      }
    }
  }

  function emitTrackEndedIfReady() {
    const adNow = isAdPlaying();
    const recentAd = lastAdAt && Date.now() - lastAdAt < 2500;
    if (!adNow && !recentAd && mainTrackStarted && !endedSent) {
      endedSent = true;
      postToHost({ type: 'track_ended' });
    }
  }

  postToHost({ type: 'page_attached', url: location.href });

  setInterval(() => {
    if (location.href !== lastUrl) {
      lastUrl = location.href;
      resetTrackState();
    }

    trySkipOrDismissPrompts();

    const v = document.querySelector('video');
    if (!v) return;

    const adNow = isAdPlaying();
    if (adNow) {
      lastAdAt = Date.now();
      mainTrackStarted = false;
    }

    if (!v.__sjBound) {
      v.__sjBound = true;
      v.addEventListener('pause', () => {
        if (!v.ended && Date.now() - lastInteractionAt < 700) {
          userPaused = true;
        }
      });
      v.addEventListener('play', () => {
        if (Date.now() - lastInteractionAt < 700) {
          userPaused = false;
        }
      });
      v.addEventListener('seeked', () => emitPlaybackSnapshot(v, true));
      v.addEventListener('loadedmetadata', () => emitPlaybackSnapshot(v, true));
      v.addEventListener('ended', emitTrackEndedIfReady);
    }

    if (!adNow && !v.paused && v.currentTime > 1.0) {
      mainTrackStarted = true;
    }

    if (!userPaused && !v.ended && v.paused) {
      v.muted = false;
      v.volume = 1;
      v.play().catch(() => {});
    }

    if (v.ended) {
      emitTrackEndedIfReady();
    }

    emitPlaybackSnapshot(v, false);
  }, 750);
})();
