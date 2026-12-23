/*
 * TV page. Written in ECMAScript 3 with 2009-era DOM APIs only, so it runs on any browser that has a
 * <video> element. Newer features (server-sent events, promises, JSON) are used only when present.
 *
 * Once a second the page POSTs what it is doing and the answer says what it should be doing. That alone
 * is enough to work; server-sent events just deliver the same answer sooner.
 */
(function () {
  var SYNC_MS = 1000, REQUEST_TIMEOUT_MS = 6000, BAR_MS = 4000;

  function el(id) { return document.getElementById(id); }
  function show(id, on) { el(id).style.display = on ? 'block' : 'none'; }
  function setText(id, text) {
    var e = el(id);
    while (e.firstChild) { e.removeChild(e.firstChild); }
    e.appendChild(document.createTextNode(text));
  }
  function now() { return new Date().getTime(); }
  function parse(text) {
    if (window.JSON && JSON.parse) { return JSON.parse(text); }
    return (new Function('return (' + text + ')'))(); // only ever our own server's reply
  }
  function finite(n) { return typeof n === 'number' && isFinite(n) ? n : 0; }

  var video = el('video');
  if (!video || !video.canPlayType) {
    setText('idleText', 'Sorry, this browser cannot play HTML5 video.');
    return;
  }

  function canPlay(type) {
    var answer = '';
    try { answer = video.canPlayType(type); } catch (e) {}
    return answer !== '' && answer !== 'no';
  }
  var supportsHls = canPlay('application/vnd.apple.mpegurl') || canPlay('application/x-mpegURL');
  setText('support', 'MP4: ' + (canPlay('video/mp4') ? 'yes' : 'not reported') + '  |  HLS: ' + (supportsHls ? 'yes' : 'no'));

  var clientId = String(Math.floor(Math.random() * 1e9)) + now();
  var state = null;        // latest state from the phone
  var mediaId = 0;         // what is loaded in the <video>
  var appliedSeek = -1;
  var pendingSeek = null;  // seconds, waiting until the video accepts seeking
  var blocked = false;     // the browser wants a key press before it plays
  var errorCode = 0;
  var retries = 0;
  var lastGood = 0;        // last position that actually played
  var barUntil = 0;
  var playAskedAt = 0;
  var failures = 0;

  /* ---- applying the desired state ---- */

  function apply(s) {
    if (state && s.rev < state.rev && s.media && state.media && s.media.id === state.media.id) { return; } // late reply
    var changed = !state || s.rev !== state.rev;
    state = s;
    if (!s.media || !s.media.url) { // no url yet: the phone is still preparing the stream
      if (mediaId) { unload(); }
    } else if (s.media.id !== mediaId) {
      load(s);
    } else if (s.seekSeq !== appliedSeek) {
      appliedSeek = s.seekSeq;
      pendingSeek = s.seekTo;
      trySeek();
    }
    try {
      if (Math.abs(video.volume - s.volume / 100) > 0.005) { video.volume = s.volume / 100; }
      if (video.muted !== s.muted) { video.muted = s.muted; }
    } catch (e) {}
    if (changed) { barUntil = now() + BAR_MS; }
    enforce();
    enforceFullscreen();
    render();
  }

  function load(s) {
    mediaId = s.media.id;
    appliedSeek = s.seekSeq;
    pendingSeek = s.pos > 1 && !s.media.live ? s.pos : null;
    lastGood = s.pos;
    errorCode = 0;
    retries = 0;
    blocked = false;
    playAskedAt = 0;
    video.src = s.media.url;
    video.load();
  }

  function unload() {
    mediaId = 0;
    errorCode = 0;
    pendingSeek = null;
    blocked = false;
    try { video.pause(); } catch (e) {}
    video.removeAttribute('src');
    try { video.load(); } catch (e2) {} // makes the browser drop the connection
  }

  function trySeek() {
    if (pendingSeek === null || video.readyState < 1) { return; }
    try {
      video.currentTime = pendingSeek;
      lastGood = pendingSeek;
      pendingSeek = null;
    } catch (e) {} // not seekable yet: the next tick tries again
  }

  function enforce() {
    if (!mediaId || !state || errorCode) { return; }
    trySeek();
    if (state.playing) {
      if (video.paused && !blocked && !(video.ended && pendingSeek === null)) { startPlaying(); }
      // Browsers without promises give no reason when they ignore play().
      if (video.paused && playAskedAt && video.readyState >= 3 && now() - playAskedAt > 4000) { blocked = true; }
      if (!video.paused) { blocked = false; }
    } else {
      blocked = false;
      playAskedAt = 0;
      if (!video.paused) { video.pause(); }
    }
  }

  function startPlaying() {
    var forMedia = mediaId, promise;
    if (!playAskedAt) { playAskedAt = now(); }
    try { promise = video.play(); } catch (e) { return; }
    if (promise && promise.then) {
      promise.then(function () {}, function (err) {
        if (forMedia === mediaId && err && err.name === 'NotAllowedError') { blocked = true; render(); }
      });
    }
  }

  /* ---- full screen ----
   * Browsers only allow it during a key press or click on this device. So when the phone asks, try at once
   * (some old browsers don't mind), and otherwise wait for the next key. Leaving is always allowed. */

  var root = document.documentElement;
  var enterFn = root.requestFullscreen || root.webkitRequestFullscreen || root.webkitRequestFullScreen ||
    root.mozRequestFullScreen || root.msRequestFullscreen;
  var leaveFn = document.exitFullscreen || document.webkitExitFullscreen || document.webkitCancelFullScreen ||
    document.mozCancelFullScreen || document.msExitFullscreen;
  var fsAllowed = !(document.fullscreenEnabled === false || document.webkitFullscreenEnabled === false ||
    document.mozFullScreenEnabled === false || document.msFullscreenEnabled === false);
  var fsUsable = !!(enterFn && fsAllowed) || !!video.webkitEnterFullscreen;
  var fsTriedAt = 0;        // 0: not asked yet
  var fsWaiting = false;    // refused; the next key press tries again
  var fsKeyTries = 0;       // refusals in spite of a key press
  var fsWasOn = false;
  var fsLeft = false;       // left with the TV's own Back key; don't go straight back in

  function isFullscreen() {
    return !!(document.fullscreenElement || document.webkitFullscreenElement || document.webkitCurrentFullScreenElement ||
      document.mozFullScreenElement || document.msFullscreenElement || document.webkitIsFullScreen ||
      document.mozFullScreen || video.webkitDisplayingFullscreen);
  }

  function enterFullscreen() {
    var promise;
    fsTriedAt = now();
    try {
      // The whole page if possible, as that keeps our title bar and messages visible.
      if (enterFn && fsAllowed) { promise = enterFn.call(root); } else { video.webkitEnterFullscreen(); }
    } catch (e) {}
    if (promise && promise.then) { promise.then(function () {}, function () {}); } // outcome is seen by polling
  }

  function leaveFullscreen() {
    try {
      if (video.webkitDisplayingFullscreen && video.webkitExitFullscreen) { video.webkitExitFullscreen(); return; }
      var promise = leaveFn && leaveFn.call(document);
      if (promise && promise.then) { promise.then(function () {}, function () {}); }
    } catch (e) {}
  }

  function enforceFullscreen() {
    if (!state || !fsUsable) { return; }
    var on = isFullscreen();
    if (on) {
      fsWaiting = false;
      fsKeyTries = 0;
    } else if (fsWasOn && state.fullscreen) {
      fsLeft = true;
      command('leaveFullscreen');
    }
    fsWasOn = on;
    if (!state.fullscreen) {
      fsWaiting = false;
      fsLeft = false;
      fsTriedAt = 0;
      if (on) { leaveFullscreen(); }
    } else if (!on && !fsLeft && !fsWaiting) {
      if (!fsTriedAt) {
        enterFullscreen();
      } else if (now() - fsTriedAt > 1500) {
        fsWaiting = true;
        if (fsKeyTries >= 2) { fsUsable = false; fsWaiting = false; command('leaveFullscreen'); } // it only pretends
      }
    }
  }

  /* Returns true if the key press was used up. */
  function fullscreenKey() {
    if (!fsWaiting) { return false; }
    fsWaiting = false;
    fsKeyTries++;
    enterFullscreen();
    return true;
  }

  /* ---- video events ---- */

  function on(name, fn) { video.addEventListener(name, fn, false); }
  on('loadedmetadata', enforce);
  on('canplay', enforce);
  on('playing', function () { blocked = false; playAskedAt = 0; render(); });
  on('timeupdate', function () {
    if (mediaId && pendingSeek === null && !video.seeking && video.currentTime > 0) {
      if (video.currentTime > lastGood + 5) { retries = 0; }
      lastGood = video.currentTime;
    }
  });
  on('ended', function () { sync(); });
  on('error', function () {
    if (!mediaId) { return; }
    var code = video.error && video.error.code || 4, forMedia = mediaId;
    if (code === 1) { return; }
    // Network and decoding hiccups are common on weak TVs: reload where we were before giving up.
    if (code !== 4 && retries < 3) {
      retries++;
      setTimeout(function () {
        if (forMedia !== mediaId) { return; }
        if (pendingSeek === null && lastGood > 1) { pendingSeek = lastGood; }
        video.src = state.media.url;
        video.load();
        enforce();
      }, 1500);
      return;
    }
    errorCode = code;
    sync();
  });

  /* ---- talking to the phone ---- */

  function post(path, params, done) {
    var body = [], key, finished = false, timer;
    for (key in params) {
      if (params.hasOwnProperty(key)) { body.push(key + '=' + encodeURIComponent(params[key])); }
    }
    var xhr = new XMLHttpRequest();
    function finish(result) {
      if (finished) { return; }
      finished = true;
      clearTimeout(timer);
      done(result);
    }
    xhr.onreadystatechange = function () {
      if (xhr.readyState !== 4) { return; }
      var result = null;
      try { if (xhr.status === 200) { result = parse(xhr.responseText); } } catch (e) {}
      finish(result);
    };
    timer = setTimeout(function () { finish(null); try { xhr.abort(); } catch (e) {} }, REQUEST_TIMEOUT_MS);
    try {
      xhr.open('POST', path, true);
      xhr.setRequestHeader('Content-Type', 'application/x-www-form-urlencoded');
      xhr.send(body.join('&'));
    } catch (e) { finish(null); }
  }

  var syncing = false, syncAgain = false;
  function sync() {
    if (syncing) { syncAgain = true; return; }
    syncing = true;
    post('/api/sync', {
      client: clientId,
      hls: supportsHls ? 1 : 0,
      media: mediaId,
      seek: pendingSeek === null ? appliedSeek : -1, // -1: my position is not meaningful yet
      pos: finite(video.currentTime),
      dur: finite(video.duration),
      buf: mediaId && !video.ended && !errorCode && video.readyState < 3 ? 1 : 0,
      blocked: blocked ? 1 : 0,
      ended: video.ended ? 1 : 0,
      err: errorCode,
      fs: !fsUsable ? 'no' : isFullscreen() ? 'on' : fsWaiting ? 'wait' : 'off'
    }, function (result) {
      syncing = false;
      if (result) {
        failures = 0;
        apply(result);
      } else {
        failures++;
        // Old browsers allow few connections per server; the event stream may be starving us.
        if (failures === 2) { closeEvents(); }
        render();
      }
      if (syncAgain) { syncAgain = false; sync(); }
    });
  }

  function command(action, value) {
    post('/api/command', { action: action, value: value || 0 }, function (result) { if (result) { apply(result); } });
  }

  var events = null;
  function openEvents() {
    if (!window.EventSource) { return; }
    try {
      events = new EventSource('/api/events');
      events.onmessage = function (e) { try { apply(parse(e.data)); } catch (err) {} };
      events.onerror = function () { if (events && events.readyState === 2) { closeEvents(); } };
    } catch (e) { events = null; }
  }
  function closeEvents() {
    if (events) { try { events.close(); } catch (e) {} events = null; }
  }

  /* ---- TV remote ---- */

  function pressed(action, value) {
    barUntil = now() + BAR_MS;
    // OK means "full screen" while we ask for it, unless it is also needed to start the video.
    if (fullscreenKey() && action === 'toggle' && !blocked) { render(); return; }
    if (action === 'next' || action === 'previous') { command(action); return; }
    if (!mediaId) { return; }
    if (blocked && (action === 'toggle' || action === 'play')) {
      // Must happen inside the key handler, or the browser refuses again.
      blocked = false;
      playAskedAt = 0;
      startPlaying();
      render();
      return;
    }
    command(action, value);
  }

  document.onkeydown = function (e) {
    e = e || window.event;
    var used = true;
    switch (e.keyCode) {
      case 13: case 32: case 463: case 179: case 10252: case 29443: pressed('toggle'); break;
      case 415: case 71: pressed('play'); break;
      case 19: case 74: pressed('pause'); break;
      case 413: case 70: case 178: pressed('stop'); break;
      case 37: case 412: case 69: pressed('seekBy', -10); break;
      case 39: case 417: case 72: pressed('seekBy', 10); break;
      case 176: case 425: case 427: pressed('next'); break;      // next track, channel up
      case 177: case 424: case 428: pressed('previous'); break;  // previous track, channel down
      default: used = false;
    }
    if (used && e.preventDefault) { e.preventDefault(); }
    return !used;
  };
  document.onclick = function () { pressed('toggle'); };

  /* ---- drawing ---- */

  function clock(sec) {
    sec = Math.floor(finite(sec));
    var h = Math.floor(sec / 3600), m = Math.floor(sec / 60) % 60, s = sec % 60;
    return (h ? h + ':' + (m < 10 ? '0' : '') : '') + m + ':' + (s < 10 ? '0' : '') + s;
  }

  function render() {
    var offline = failures >= 3;
    var media = state && state.media;
    var message = '';
    var pending = state && state.pending;
    if ((media || pending) && state.error) { message = state.error; }
    else if (media && blocked) { message = 'Press OK on your remote to start playing'; }
    show('idle', !media);
    if (!media) {
      setText('idleText', offline ? 'Lost contact with the phone. Is the app still running?'
        : pending ? 'Loading: ' + pending
        : 'Ready. Pick a video on your phone and press Play.');
    }
    show('message', !!message);
    if (message) { setText('messageText', message); }
    show('hint', fsWaiting && !message);
    show('spinner', !!media && !message && (!mediaId || (!video.ended && video.readyState < 3)));

    var bar = !!media && !!mediaId && !message && (now() < barUntil || video.paused);
    show('bar', bar);
    if (bar) {
      var pos = pendingSeek === null ? finite(video.currentTime) : pendingSeek, dur = finite(video.duration);
      setText('title', media.title);
      setText('time', media.live ? 'LIVE' : clock(pos) + ' / ' + clock(dur));
      el('fill').style.width = (dur ? Math.min(100, pos / dur * 100) : 0) + '%';
    }
  }

  setInterval(function () { enforce(); enforceFullscreen(); render(); sync(); }, SYNC_MS);
  sync();
  setTimeout(openEvents, 500); // after the page has loaded, or some browsers show a loading cursor forever
})();
