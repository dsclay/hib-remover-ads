// Hedgehog: SponsorBlock (skip sponsor segments) and remembered playback speed for YouTube.
// window.__hhCfg = { sb: bool, speed: bool } is set by the app before this runs.
(function () {
  if (window !== window.top || window.__hhExtras) return;
  window.__hhExtras = true;
  var cfg = window.__hhCfg || {};
  var CATS = ['sponsor', 'selfpromo', 'interaction'];
  var SPEEDS = [1, 1.25, 1.5, 1.75, 2, 0.75];
  var qTries = 0;
  var videoId = '', segs = [], skipped = {}, hooked = null, setting = false, pill = null, toastEl = null;

  function store(k, v) { try { if (v === undefined) return localStorage.getItem(k); localStorage.setItem(k, v); } catch (e) {} return null; }
  function currentId() {
    var m = location.pathname.match(/^\/(?:shorts|live|embed)\/([\w-]{11})/);
    if (m) return m[1];
    return location.pathname === '/watch' ? (new URLSearchParams(location.search).get('v') || '') : '';
  }
  function sha256Prefix(s) {
    var enc = new TextEncoder().encode(s);
    return crypto.subtle.digest('SHA-256', enc).then(function (b) {
      return Array.prototype.map.call(new Uint8Array(b), function (x) { return ('0' + x.toString(16)).slice(-2); }).join('').slice(0, 4);
    });
  }
  function loadSegments(id) {
    segs = []; skipped = {};
    if (!cfg.sb || !id) return;
    sha256Prefix(id).then(function (p) {
      return fetch('https://sponsor.ajay.app/api/skipSegments/' + p + '?categories=' + encodeURIComponent(JSON.stringify(CATS)));
    }).then(function (r) { return r.ok ? r.json() : []; }).then(function (all) {
      if (id !== videoId) return;
      for (var i = 0; i < all.length; i++) if (all[i].videoID === id) { segs = all[i].segments || []; break; }
    }).catch(function () {});
  }
  function toast(text) {
    if (!toastEl) {
      toastEl = document.createElement('div');
      toastEl.style.cssText = 'position:fixed;left:50%;bottom:90px;transform:translateX(-50%);z-index:2147483647;padding:8px 14px;border-radius:999px;background:rgba(20,20,20,.85);color:#fff;font:600 13px sans-serif;pointer-events:none;transition:opacity .3s;opacity:0';
      document.documentElement.appendChild(toastEl);
    }
    toastEl.textContent = text;
    toastEl.style.opacity = '1';
    clearTimeout(toastEl.__t);
    toastEl.__t = setTimeout(function () { toastEl.style.opacity = '0'; }, 1800);
  }
  function applySpeed(v) {
    var s = parseFloat(store('hh_speed')) || 1;
    if (Math.abs(v.playbackRate - s) > 0.01) { setting = true; v.playbackRate = s; setting = false; }
    if (pill) pill.textContent = s + 'x';
  }
  function hook(v) {
    if (hooked === v) return;
    hooked = v;
    v.addEventListener('ratechange', function () {
      if (setting || !cfg.speed) return;
      store('hh_speed', String(v.playbackRate)); // the user changed it in YouTube's own menu
      if (pill) pill.textContent = v.playbackRate + 'x';
    });
    v.addEventListener('loadedmetadata', function () { if (cfg.speed) applySpeed(v); });
  }
  function ensurePill() {
    if (!cfg.speed) return;
    var show = !!currentId();
    if (!pill) {
      pill = document.createElement('div');
      pill.style.cssText = 'position:fixed;right:10px;top:84px;z-index:2147483646;padding:6px 12px;border-radius:999px;background:rgba(20,20,20,.7);color:#fff;font:700 13px sans-serif;border:1px solid rgba(255,255,255,.25)';
      pill.addEventListener('click', function () {
        var cur = parseFloat(store('hh_speed')) || 1;
        var i = SPEEDS.indexOf(cur);
        var next = SPEEDS[(i + 1) % SPEEDS.length];
        store('hh_speed', String(next));
        var v = document.querySelector('video');
        if (v) applySpeed(v); else pill.textContent = next + 'x';
      });
      pill.textContent = (parseFloat(store('hh_speed')) || 1) + 'x';
      document.documentElement.appendChild(pill);
    }
    pill.style.display = show ? '' : 'none';
  }
  // Hide the floating "Summarise the video" chip that sits over the description.
  function hideSummarise() {
    try {
      var nodes = document.querySelectorAll('button,[role=button],yt-chip-cloud-chip-renderer,ytm-chip-cloud-chip-renderer');
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        if (el.__hhSum) continue;
        var t = (el.textContent || '').trim().toLowerCase();
        if (t.length > 3 && t.length < 30 && t.indexOf('summar') === 0) {
          el.__hhSum = true;
          var box = el;
          for (var n = 0; n < 4 && box.parentElement; n++) {
            var p = box.parentElement, pos = getComputedStyle(p).position;
            box = p;
            if (pos === 'fixed' || pos === 'sticky' || pos === 'absolute') break;
          }
          (getComputedStyle(box).position === 'static' ? el : box).style.setProperty('display', 'none', 'important');
        }
      }
    } catch (e) {}
  }

  // Keeps the video in place while the playlist ("Up next") panel is scrolled.
  var pin = null, pinBroken = false;
  function fullscreenNow() { return !!(document.fullscreenElement || document.webkitFullscreenElement); }
  // keep=true: the list only has to still be laid out (YouTube drops far-away rows from view, so don't require them on screen).
  function playlistOpen(keep) {
    var els = document.querySelectorAll('ytm-playlist-panel-video-renderer');
    for (var i = 0; i < els.length; i++) {
      if (keep) { if (els[i].getClientRects().length) return true; continue; }
      var r = els[i].getBoundingClientRect();
      if (r.height > 40 && r.bottom > 0 && r.top < window.innerHeight) return true;
    }
    return false;
  }
  function playerBox() {
    var mp = document.getElementById('movie_player');
    if (!mp) return null;
    var h = mp.getBoundingClientRect().height, box = mp;
    for (var i = 0; i < 4; i++) {
      var par = box.parentElement;
      if (!par || par === document.body || /^ytm-watch/i.test(par.tagName)) break;
      var pr = par.getBoundingClientRect();
      if (pr.height > h + 6 || pr.width > window.innerWidth + 2) break;
      box = par;
    }
    return box;
  }
  // Sticky behaviour: stay where the player normally is, but never scroll above the top of the screen.
  function pinTop() {
    return pin && pin.hold ? Math.max(0, Math.round(pin.hold.getBoundingClientRect().top)) : 0;
  }
  // Full-width 16:9 player (like the YouTube app). Only once the video is really playing, so YouTube's start-up is never touched.
  function growPlayer() {
    if (!pin || pin.big) return;
    var v = pin.box.querySelector('video');
    if (!v || v.readyState < 3 || v.currentTime < 0.5) return;
    var r = pin.box.getBoundingClientRect(), tgt = Math.round(r.width * 9 / 16);
    if (tgt <= r.height + 8) return;
    pin.big = true; pin.w = Math.round(r.width); pin.ph = tgt;
    pin.hold.style.height = tgt + 'px';
    pin.box.style.setProperty('height', tgt + 'px', 'important');
    if (pin.mp) { pin.mp.style.setProperty('height', tgt + 'px', 'important'); pin.mp.style.setProperty('width', pin.w + 'px', 'important'); }
    setTimeout(function () { window.dispatchEvent(new Event('resize')); }, 50);
  }
  // YouTube sizes the <video> itself, so while the player is enlarged the video layers must be forced to fill it.
  function fillVideo() {
    if (!pin || !pin.big) return;
    var els = pin.box.querySelectorAll('video, .html5-video-container');
    for (var i = 0; i < els.length; i++) {
      var el = els[i], known = false;
      for (var k = 0; k < pin.extras.length; k++) if (pin.extras[k].el === el) known = true;
      if (!known) pin.extras.push({ el: el, saved: el.getAttribute('style') });
      el.style.setProperty('width', pin.w + 'px', 'important');
      el.style.setProperty('height', pin.ph + 'px', 'important');
      el.style.setProperty('left', '0', 'important');
      el.style.setProperty('top', '0', 'important');
      if (el.tagName === 'VIDEO') el.style.setProperty('object-fit', 'contain', 'important');
    }
  }
  function unpinPlayer() {
    if (!pin) return;
    try {
      if (pin.hold && pin.hold.parentNode) pin.hold.parentNode.removeChild(pin.hold);
      if (pin.saved === null) pin.box.removeAttribute('style'); else pin.box.setAttribute('style', pin.saved);
      if (pin.mp && pin.mp !== pin.box) { if (pin.mpSaved === null) pin.mp.removeAttribute('style'); else pin.mp.setAttribute('style', pin.mpSaved); }
      for (var i = 0; i < pin.extras.length; i++) { var x = pin.extras[i]; if (x.saved === null) x.el.removeAttribute('style'); else x.el.setAttribute('style', x.saved); }
      if (pin.big) setTimeout(function () { window.dispatchEvent(new Event('resize')); }, 50);
    } catch (e) {}
    pin = null;
  }
  function pinPlayer() {
    if (pinBroken) return;
    var want = location.pathname === '/watch' && !fullscreenNow() && playlistOpen(!!pin);
    if (pin && (!document.contains(pin.box) || !want)) unpinPlayer();
    if (!want) return;
    if (!pin) {
      var box = playerBox();
      if (!box || !box.parentNode) return;
      var r = box.getBoundingClientRect();
      if (r.height < 100 || r.width < 200) return;
      var hold = document.createElement('div');
      var mp = document.getElementById('movie_player');
      hold.style.cssText = 'width:100%;height:' + Math.round(r.height) + 'px;flex:none';
      pin = { box: box, hold: hold, saved: box.getAttribute('style'), mp: mp, mpSaved: mp ? mp.getAttribute('style') : null, big: false, extras: [], w: Math.round(r.width), ph: Math.round(r.height) };
      box.parentNode.insertBefore(hold, box);
      box.style.setProperty('position', 'fixed', 'important');
      box.style.setProperty('left', '0', 'important');
      box.style.setProperty('width', Math.round(r.width) + 'px', 'important');
      box.style.setProperty('z-index', '2147483000', 'important');
      box.style.setProperty('background', '#000', 'important');
    }
    pin.box.style.setProperty('top', pinTop() + 'px', 'important');
    growPlayer();
    fillVideo();
    // Safety: if the player collapsed or left the screen, undo everything and stop trying on this page.
    var b = pin.box.getBoundingClientRect();
    if (b.height < 100 || b.bottom < 0 || b.top > window.innerHeight) { unpinPlayer(); pinBroken = true; }
  }
  var pinQueued = false;
  window.addEventListener('scroll', function () {
    if (!pin || pinQueued) return;
    pinQueued = true;
    requestAnimationFrame(function () { pinQueued = false; if (pin) pin.box.style.setProperty('top', pinTop() + 'px', 'important'); });
  }, { passive: true, capture: true });
  document.addEventListener('fullscreenchange', unpinPlayer);
  document.addEventListener('webkitfullscreenchange', unpinPlayer);
  window.addEventListener('yt-navigate-start', function () { unpinPlayer(); pinBroken = false; });

  function tick() {
    var id = currentId();
    if (id !== videoId) { videoId = id; qTries = 0; loadSegments(id); }
    if (cfg.q && id && qTries++ < 24) {
      var pl = document.getElementById('movie_player');
      if (pl && pl.setPlaybackQualityRange) { try { pl.setPlaybackQualityRange(cfg.q, cfg.q); pl.setPlaybackQuality(cfg.q); } catch (e) {} }
    }
    var v = document.querySelector('video');
    ensurePill();
    hideSummarise();
    try { pinPlayer(); } catch (e) {}
    if (!v) return;
    hook(v);
    if (cfg.speed) applySpeed(v);
    if (!segs.length || v.paused && v.currentTime < 0.1) return;
    var t = v.currentTime;
    for (var i = 0; i < segs.length; i++) {
      var a = segs[i].segment;
      if (t >= a[0] && t < a[1] - 0.3 && !skipped[i + ':' + Math.floor(a[0])]) {
        skipped[i + ':' + Math.floor(a[0])] = 1;
        v.currentTime = a[1];
        toast('Skipped ' + (segs[i].category === 'sponsor' ? 'sponsor' : segs[i].category === 'selfpromo' ? 'self-promo' : 'reminder'));
        break;
      }
    }
  }
  setInterval(tick, 500);
})();
