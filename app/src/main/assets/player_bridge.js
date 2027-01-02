/* SC Viewer — player bridge (PLAYER V2, modal direct-embed).
 * Iniettato a document start in OGNI frame SOLO in direct mode
 * (PlayerActivity con extra embedUrl): l'embed vixcloud È il main frame e
 * questo script fa da ponte tra l'istanza JW live e i controlli nativi.
 *
 * Cosa fa (piano §3, tutto verificato con curl 2026-11-20):
 *  - gira solo su hostname vixcloud (guard): negli altri frame è no-op;
 *  - polla l'esistenza dell'istanza JW (jwplayer() senza argomenti = istanza
 *    live del bundle nogui) e al primo hit:
 *      · setMute(false) — il bundle nogui parte muted;
 *      · si aggancia agli eventi time/play/pause/mute/complete/error e li
 *        inoltra a AndroidJs.onPlayerEvent(JSON) ('state' e 'mute' portano
 *        il mute corrente per la sincronizzazione del bottone nativo);
 *      · invia l'evento 'ready' con uno snapshot completo (stato, pos/dur,
 *        mute, livelli qualità, tracce audio, sottotitoli);
 *  - FIX audio alla prima riproduzione: ri-applica setMute(false) al primo
 *    evento 'play' (il mute:true della config può venire ri-applicato dal
 *    player dopo il ready, o la pipeline audio non era ancora attiva);
 *  - espone window.__sctvPlayer { play, pause, seek, pos, dur, setAudio,
 *    setCaptions, setQuality, setMute, mute, snapshot } per i comandi
 *    nativi diretti — bypassa la coda di JsInterface (video_agent non gira
 *    in questo mode);
 *  - forza object-fit:contain sul video (nogui usa stretching:fill).
 */
(function () {
  if (window.__sctvPlayerBridge) return;
  if (location.hostname.indexOf('vixcloud') === -1) return;
  window.__sctvPlayerBridge = true;

  var ready = false;

  // FIX audio "a volte muto alla prima riproduzione": setMute(false) al
  // ready può arrivare PRIMA che la pipeline audio sia attiva, oppure il
  // mute:true della config nogui può venire ri-applicato dal player
  // all'evento di partenza. Al primo 'play' lo stato mute viene quindi
  // ri-verificato (una sola volta: dopo, il mute è voluto dall'utente).
  var unmuteOnFirstPlay = true;
  // Ultimo mute esplicito richiesto dal nativo (bottone MUTO): null = mai
  // richiesto. L'auto-unmute non deve mai combattere con l'intento utente.
  var nativeMuteWanted = null;

  // Snapshot completo dell'istanza JW live (usato per l'evento 'ready' e
  // per il dialog LINGUA del nativo). Il mute è letto LIVE (getMute), mai
  // memoizzato: è lo stesso valore che il getter mute() espone al nativo.
  function snap() {
    var p = jwplayer();
    return {
      state: p.getState(), pos: p.getPosition(), dur: p.getDuration(), mute: p.getMute(),
      levels: p.getQualityLevels(), quality: p.getCurrentQuality(),
      audio: p.getAudioTracks(), audioIx: p.getCurrentAudioTrack(),
      cc: p.getCaptionsList(), ccIx: p.getCurrentCaptions()
    };
  }

  // Unico canale JS→nativo (AndroidJs è disponibile in TUTTI i frame).
  function send(ev) {
    try { AndroidJs.onPlayerEvent(JSON.stringify(ev)); } catch (e) { /* no-op */ }
  }

  // Poll fino a che l'istanza JW esiste (il bundle nogui crea il player
  // dopo il suo bootstrap); 200ms è abbastanza reattivo senza costare CPU.
  var iv = setInterval(function () {
    if (typeof jwplayer !== 'function') return;
    var p;
    try { p = jwplayer(); } catch (e) { return; }
    if (!p || !p.getContainer) return;
    clearInterval(iv);
    try { p.setMute(false); } catch (e) {}            // nogui parte muted
    try {
      p.on('time', function (e) {
        send({ t: 'time', pos: e.position, dur: p.getDuration() });
      });
    } catch (e2) {}
    try {
      p.on('play', function () {
        // FIX audio (vedi unmuteOnFirstPlay): ri-applica UNA volta al primo
        // 'play' — qui la pipeline audio è attiva e qualunque re-applica-
        // zione del mute:true della config è già avvenuta.
        if (unmuteOnFirstPlay) {
          unmuteOnFirstPlay = false;
          if (nativeMuteWanted !== true) {
            try { if (p.getMute()) p.setMute(false); } catch (eU) {}
            applyScMute(false);
          }
        }
        // mute incluso: il bottone MUTO nativo resta sincronizzato anche se
        // il player ha ri-mutato alla partenza.
        send({ t: 'state', state: 'playing', mute: !!p.getMute() });
      });
    } catch (e3) {}
    try {
      p.on('pause', function () { send({ t: 'state', state: 'paused', mute: !!p.getMute() }); });
    } catch (e4) {}
    try {
      // Evento nativo JW di toggle mute: la verità per il bottone del
      // nativo (arriva anche per mute impostati fuori dai nostri comandi).
      p.on('mute', function (e) { send({ t: 'mute', mute: !!(e && e.mute) }); });
    } catch (e7) {}
    try { p.on('complete', function () { send({ t: 'complete' }); }); } catch (e5) {}
    try { p.on('error', function (e) { send({ t: 'error', msg: e && e.message }); }); } catch (e6) {}
    if (!ready) {
      ready = true;
      send({ t: 'ready', snapshot: snap() });
    }
  }, 200);

  // API nativo→JS: i controlli D-pad del player chiamano qui direttamente.
  window.__sctvPlayer = {
    play: function () { jwplayer().play(); },
    pause: function () { jwplayer().pause(); },
    seek: function (s) { jwplayer().seek(s); },
    pos: function () { return jwplayer().getPosition(); },
    dur: function () { return jwplayer().getDuration(); },
    setAudio: function (i) { jwplayer().setCurrentAudioTrack(i); },
    setCaptions: function (i) { jwplayer().setCurrentCaptions(i); },
    setQuality: function (i) { jwplayer().setCurrentQuality(i); },
    // VELOCITÀ (solo telefono): la seek UI nativa cicla 1x/1.25x/1.5x/0.75x.
    setRate: function (r) { try { jwplayer().setPlaybackRate(r); } catch (e) {} },
    // FIX audio: mute esplicito del nativo (bottone MUTO direct mode) —
    // registra l'intento utente così l'auto-unmute al primo 'play' non lo
    // sovrascrive mai.
    setMute: function (b) {
      nativeMuteWanted = !!b;
      try { jwplayer().setMute(!!b); } catch (e) {}
      applyScMute(!!b);
    },
    // Getter live del mute: usato dal snapshot del bottone nativo (sempre
    // lo stato REALE dell'istanza JW, mai uno stato memoizzato).
    mute: function () {
      try { return !!jwplayer().getMute(); } catch (e) { return true; }
    },
    snapshot: function () { return JSON.stringify(snap()); }
  };

  // --- Audio ITA separato (video Movy 1080p/4K) ---------------------------
  // HlsRewriter riscrive la master con la sola variante video Movy (fMP4
  // muxato con audio inglese) e segna in HlsRewriter.scAudioUrl la playlist
  // audio ITA di StreamingCommunity. hls.js non gestisce audio alternato su
  // un fMP4: qui il video resta muto e l'audio ITA va in un secondo <audio>
  // con hls.js, sincronizzato su play/pause/seek/rate.
  //
  // I due file (Movy vs SC) hanno spesso intro di durata diversa (es. Fight
  // Club ~2s, Inception ~1.1s): i timestamp coincidono ma il CONTENUTO è
  // sfalsato. L'intro (loghi/musica) è identica in entrambi: registriamo
  // l'inviluppo RMS dei primi secondi da entrambi i MediaElement via Web
  // Audio (AnalyserNode) e calcoliamo la cross-correlazione per ricavare
  // l'offset; poi lo applichiamo e lo salviamo per titolo/episodio.
  var scAudio = {
    el: null, hls: null, video: null, starting: false, hlsTried: false,
    tick: null, seeking: false, lastSeek: 0, lastLog: 0,
    offset: 0, offsetKnown: false, savedKey: null, rawKey: '', cap: null, capTries: 0,
    ctx: null, anV: null, anA: null, gV: null, gA: null,
    netRetries: 0, mediaRetries: 0, failed: false, audioStalled: false
  };

  // Route audio only after the Italian track has a verified timeline offset.
  // Until then keep the audio muxed in the Movy video audible; this avoids
  // both silence and an audible English/Italian desync during correlation.
  function applyAudioRoute() {
    var muted = nativeMuteWanted === true;
    var useSc = !scAudio.failed && !!scAudio.el;
    var vf = scAudio.video || findJwVideo();
    if (scAudio.ctx && scAudio.gV && scAudio.gA) {
      try { scAudio.gV.gain.value = (!useSc && !muted) ? 1 : 0; } catch (e) {}
      try { scAudio.gA.gain.value = (useSc && !muted) ? 1 : 0; } catch (e2) {}
      try { if (vf) { vf.muted = false; vf.volume = 1; } } catch (e3) {}
      try { if (scAudio.el) scAudio.el.muted = false; } catch (e4) {}
    } else {
      try {
        if (vf) {
          vf.muted = muted || useSc;
          vf.volume = (!muted && !useSc) ? 1 : 0;
        }
      } catch (e5) {}
      try { if (scAudio.el) scAudio.el.muted = !useSc || muted; } catch (e6) {}
    }
  }

  function applyScMute(b) {
    nativeMuteWanted = !!b;
    applyAudioRoute();
  }

  function findJwVideo() {
    try {
      var c = jwplayer().getContainer();
      var v = c && c.querySelector ? c.querySelector('video') : null;
      if (!v) v = document.querySelector('video.jw-video, .jw-media video, video');
      return v;
    } catch (e) { return null; }
  }

  // Corregge la posizione dell'audio con cooldown: una seek in corso non
  // viene interrotta da un'altra seek (altrimenti hls.js ricomincia da capo
  // e l'audio non raggiunge mai il video).
  function seekScAudio(target) {
    var a = scAudio.el;
    if (!a || scAudio.seeking) return;
    var now = Date.now();
    if (now - scAudio.lastSeek < 700) return;
    scAudio.seeking = true;
    scAudio.lastSeek = now;
    try { a.currentTime = target; } catch (e) { scAudio.seeking = false; return; }
    setTimeout(function () { scAudio.seeking = false; }, 1200);
  }

  function alignExternalAudio(v, a) {
    if (!v || !a || scAudio.failed) return;
    var desired = v.currentTime + scAudio.offset;
    if (desired <= 0.05) {
      scAudio.audioStalled = true;
      applyAudioRoute();
      return;
    }
    if (a.readyState < 1) {
      scAudio.audioStalled = true;
      applyAudioRoute();
      return;
    }
    var diff = Math.abs(a.currentTime - desired);
    if (diff > 0.18) {
      // Keep the muxed audio audible until the external track has actually
      // landed on the corresponding timestamp.
      scAudio.audioStalled = true;
      applyAudioRoute();
      seekScAudio(desired);
      setTimeout(function () {
        if (scAudio.failed || !scAudio.el) return;
        var vNow = scAudio.video || findJwVideo();
        var target = vNow ? vNow.currentTime + scAudio.offset : desired;
        if (a.readyState >= 2 && Math.abs(a.currentTime - target) <= 0.35) {
          scAudio.audioStalled = false;
          applyAudioRoute();
        }
      }, 1500);
    } else {
      scAudio.audioStalled = false;
      applyAudioRoute();
    }
    if (!v.paused && a.paused && !scAudio.audioStalled && a.readyState >= 2) {
      a.play().catch(function () {});
    }
  }

  function bindScVideo(v) {
    if (!v || scAudio.video === v) return;
    scAudio.video = v;
    applyAudioRoute();
    try {
      v.addEventListener('volumechange', function () {
        // JW may rewrite volume after a quality/track switch. Re-apply the
        // selected source without changing the user's mute preference.
        applyAudioRoute();
      });
      v.addEventListener('play', function () {
        if (scAudio.ctx && scAudio.ctx.state === 'suspended') scAudio.ctx.resume().catch(function () {});
        if (scAudio.el && !scAudio.failed) {
          alignExternalAudio(v, scAudio.el);
        } else {
          applyAudioRoute();
        }
      });
      v.addEventListener('pause', function () { if (scAudio.el) scAudio.el.pause(); });
      v.addEventListener('seeking', function () {
        if (scAudio.el) {
          scAudio.seeking = false; scAudio.lastSeek = 0;
          var d = v.currentTime + scAudio.offset;
          if (d > 0.05) seekScAudio(d);
        }
      });
      v.addEventListener('seeked', function () {
        if (scAudio.el) {
          scAudio.seeking = false; scAudio.lastSeek = 0;
          var d = v.currentTime + scAudio.offset;
          if (d > 0.05) seekScAudio(d);
        }
      });
      v.addEventListener('ratechange', function () { if (scAudio.el) scAudio.el.playbackRate = v.playbackRate; });
      v.addEventListener('ended', function () { if (scAudio.el) scAudio.el.pause(); });
    } catch (e) {}
  }

  function setupWebAudio(v, a) {
    if (scAudio.ctx) return true;
    var ctx = null, srcV = null, srcA = null;
    try {
      var AC = window.AudioContext || window.webkitAudioContext;
      if (!AC) return false;
      ctx = new AC();
      // Create both media sources before connecting either one. If setup
      // fails part-way, the catch path explicitly reconnects any source.
      srcA = ctx.createMediaElementSource(a);
      srcV = ctx.createMediaElementSource(v);
      var anV = ctx.createAnalyser();
      anV.fftSize = 1024;
      anV.smoothingTimeConstant = 0;
      var anA = ctx.createAnalyser();
      anA.fftSize = 1024;
      anA.smoothingTimeConstant = 0;
      var gV = ctx.createGain();
      var gA = ctx.createGain();
      var useSc = true;
      gV.gain.value = 0;
      gA.gain.value = (nativeMuteWanted !== true) ? 1 : 0;
      srcV.connect(anV); anV.connect(gV); gV.connect(ctx.destination);
      srcA.connect(anA); anA.connect(gA); gA.connect(ctx.destination);
      scAudio.ctx = ctx;
      scAudio.anV = anV; scAudio.anA = anA; scAudio.gV = gV; scAudio.gA = gA;
      try { v.muted = false; v.volume = 1; } catch (e1) {}
      try { a.muted = false; } catch (e2) {}
      if (ctx.state === 'suspended') ctx.resume().catch(function () {});
      console.log('scv wa ready state=' + ctx.state + ' offsetKnown=' + scAudio.offsetKnown);
      return true;
    } catch (e) {
      // createMediaElementSource disconnects the element's default output.
      // Reconnect any source that was already created so failure cannot make
      // the video (or the fallback audio) permanently silent.
      try { if (srcV && ctx) srcV.connect(ctx.destination); } catch (e3) {}
      try { if (srcA && ctx) srcA.connect(ctx.destination); } catch (e4) {}
      try { if (v) { v.muted = false; v.volume = 1; } } catch (e5) {}
      try { if (a) a.muted = true; } catch (e6) {}
      console.log('scv wa setup failed ' + e);
      return false;
    }
  }

  function notifyActiveSyncOffset(key, value, source) {
    try {
      if (typeof AndroidJs !== 'undefined' && AndroidJs.setActiveSyncOffset) {
        AndroidJs.setActiveSyncOffset(key, value, source || 'unknown');
      }
    } catch (e) {}
  }

  function loadSavedOffset() {
    scAudio.savedKey = null;
    scAudio.rawKey = '';
    var key = '';
    try { key = (typeof AndroidJs !== 'undefined' && AndroidJs.getSyncKey) ? AndroidJs.getSyncKey() : ''; } catch (e) {}
    if (!key) return false;
    scAudio.rawKey = key;
    var lk = 'scv_off_v1_' + key;
    scAudio.savedKey = lk;
    try {
      var nRaw = (typeof AndroidJs !== 'undefined' && AndroidJs.getSyncOffset) ? AndroidJs.getSyncOffset(key) : '';
      if (nRaw !== null && nRaw !== '') {
        var nVal = parseFloat(nRaw);
        if (isFinite(nVal) && Math.abs(nVal) <= 15) {
          scAudio.offset = nVal;
          scAudio.offsetKnown = true;
          var source = 'native_cache';
          try {
            if (typeof AndroidJs !== 'undefined' && AndroidJs.getSyncOffsetSource) {
              source = AndroidJs.getSyncOffsetSource(key) || source;
            }
          } catch (e0) {}
          notifyActiveSyncOffset(key, nVal, source);
          console.log('scv offset loaded native ' + nVal.toFixed(3) + ' source=' + source);
          return true;
        }
      }
    } catch (e) {}
    try {
      var raw = window.localStorage.getItem(lk);
      if (raw !== null && raw !== '') {
        var val = parseFloat(raw);
        if (isFinite(val) && Math.abs(val) <= 15) {
          scAudio.offset = val;
          scAudio.offsetKnown = true;
          try { if (typeof AndroidJs !== 'undefined' && AndroidJs.saveSyncOffset) AndroidJs.saveSyncOffset(key, val); } catch (e2) {}
          notifyActiveSyncOffset(key, val, 'web_local_cache');
          console.log('scv offset loaded ' + val.toFixed(3));
          return true;
        }
      }
    } catch (e) {}
    return false;
  }

  function rmsOf(an, buf) {
    if (!an) return -1;
    try {
      an.getFloatTimeDomainData(buf);
      var s = 0;
      for (var i = 0; i < buf.length; i++) s += buf[i] * buf[i];
      return Math.sqrt(s / buf.length);
    } catch (e) { return -1; }
  }

  function captureFailed(msg) {
    console.log(msg);
    scAudio.cap = null;
    applyAudioRoute();
    if ((scAudio.capTries || 0) < 4) {
      setTimeout(function () {
        var v = scAudio.video || findJwVideo();
        if (v && scAudio.el) startCapture(v, scAudio.el);
      }, 4000);
    }
  }

  function startCapture(v, a) {
    // Always measure, even when a remote catalogue/device offset is available:
    // the current stream may have changed and the player should verify it.
    if (scAudio.cap) return;
    scAudio.capTries = (scAudio.capTries || 0) + 1;
    var BIN = 0.02, MAXB = 1000; // 20s (più affidabile sui film con intro lunga/silenziosa)
    var cap = {
      bin: BIN, max: MAXB, t0: v.currentTime,
      sumV: new Float32Array(MAXB), cntV: new Uint16Array(MAXB),
      sumA: new Float32Array(MAXB), cntA: new Uint16Array(MAXB),
      done: false, started: Date.now()
    };
    scAudio.cap = cap;
    var bufV = new Float32Array(1024), bufA = new Float32Array(1024);
    var iv = setInterval(function () {
      if (cap.done) { clearInterval(iv); return; }
      if (!scAudio.ctx) return;
      if (scAudio.ctx.state !== 'running') { scAudio.ctx.resume().catch(function () {}); return; }
      if (!v || !a || v.paused || a.paused || v.readyState < 2 || a.readyState < 2) return;
      try {
        var tv = v.currentTime, ta = a.currentTime;
        var rv = rmsOf(scAudio.anV, bufV), ra = rmsOf(scAudio.anA, bufA);
        var bv = Math.floor((tv - cap.t0) / BIN), ba = Math.floor((ta - cap.t0) / BIN);
        if (bv >= 0 && bv < MAXB && rv >= 0) { cap.sumV[bv] += rv; cap.cntV[bv]++; }
        if (ba >= 0 && ba < MAXB && ra >= 0) { cap.sumA[ba] += ra; cap.cntA[ba]++; }
      } catch (e) {}
      var fv = 0, fa = 0;
      for (var i = 0; i < MAXB; i++) { if (cap.cntV[i]) fv++; if (cap.cntA[i]) fa++; }
      var elapsed = Date.now() - cap.started;
      if ((fv >= 600 && fa >= 600) || elapsed > 26000) {
        cap.done = true;
        clearInterval(iv);
        computeOffset(cap);
      }
    }, 20);
    console.log('scv capture started');
  }

  function computeOffset(cap) {
    var N = cap.max, BIN = cap.bin;
    var V = new Float32Array(N), A = new Float32Array(N);
    var vOk = new Uint8Array(N), aOk = new Uint8Array(N);
    var sumV = 0, sumA = 0, nV = 0, nA = 0;
    for (var i = 0; i < N; i++) {
      if (cap.cntV[i] > 0) { V[i] = cap.sumV[i] / cap.cntV[i]; vOk[i] = 1; sumV += V[i]; nV++; }
      if (cap.cntA[i] > 0) { A[i] = cap.sumA[i] / cap.cntA[i]; aOk[i] = 1; sumA += A[i]; nA++; }
    }
    if (nV < 120 || nA < 120) {
      captureFailed('scv offset skipped bins v=' + nV + ' a=' + nA);
      return;
    }
    var meanV = sumV / nV, meanA = sumA / nA, varV = 0, varA = 0;
    for (i = 0; i < N; i++) {
      if (vOk[i]) { V[i] -= meanV; varV += V[i] * V[i]; }
      if (aOk[i]) { A[i] -= meanA; varA += A[i] * A[i]; }
    }
    var sdV = Math.sqrt(varV / Math.max(1, nV - 1)), sdA = Math.sqrt(varA / Math.max(1, nA - 1));
    if (sdV < 1e-6 || sdA < 1e-6) { captureFailed('scv offset skipped flat'); return; }
    for (i = 0; i < N; i++) { if (vOk[i]) V[i] /= sdV; if (aOk[i]) A[i] /= sdA; }
    var maxLag = 350; // ±7s (intro offset Movy vs SC: tipicamente 0.5-4s)
    var bestScore = -2, bestLag = 0;
    for (var d = -maxLag; d <= maxLag; d++) {
      var dot = 0, sv = 0, sa = 0, cnt = 0;
      for (i = 0; i < N; i++) {
        var j = i + d;
        if (j < 0 || j >= N) continue;
        if (!vOk[i] || !aOk[j]) continue;
        dot += V[i] * A[j]; sv += V[i] * V[i]; sa += A[j] * A[j]; cnt++;
      }
      if (cnt < 100) continue;
      var score = dot / Math.sqrt(sv * sa + 1e-12);
      if (score > bestScore) { bestScore = score; bestLag = d; }
    }
    if (Math.abs(bestLag) >= maxLag - 1) { captureFailed('scv offset boundary'); return; }
    if (bestScore < 0.55) {
      captureFailed('scv offset low score=' + bestScore.toFixed(3) + ' lag=' + (bestLag * BIN).toFixed(2));
      return;
    }
    var off = bestLag * BIN;
    scAudio.offset = off;
    scAudio.offsetKnown = true;
    if (scAudio.savedKey) { try { window.localStorage.setItem(scAudio.savedKey, String(off)); } catch (e) {} }
    if (scAudio.rawKey) {
      try { if (typeof AndroidJs !== 'undefined' && AndroidJs.saveSyncOffset) AndroidJs.saveSyncOffset(scAudio.rawKey, off); } catch (e) {}
      notifyActiveSyncOffset(scAudio.rawKey, off, 'calculated');
    }
    scAudio.seeking = false;
    scAudio.lastSeek = 0;
    var v2 = scAudio.video || findJwVideo();
    if (v2 && scAudio.el) alignExternalAudio(v2, scAudio.el);
    console.log('scv offset found ' + off.toFixed(3) + ' score=' + bestScore.toFixed(3) + ' bins=' + nV);
  }

  function startScAudio(url) {
    if (scAudio.starting || scAudio.el) return;
    if (typeof Hls === 'undefined') {
      if (!scAudio.hlsTried) {
        scAudio.hlsTried = true;
        var s = document.createElement('script');
        s.src = 'https://scviewer.local/hls.min.js';
        s.onload = function () { scAudio.hlsTried = false; console.log('scv hls loaded'); };
        s.onerror = function () { setTimeout(function () { scAudio.hlsTried = false; }, 2000); };
        (document.head || document.documentElement).appendChild(s);
      }
      return;
    }
    scAudio.starting = true;
    try {
      var a = new Audio();
      a.crossOrigin = 'anonymous';
      a.preload = 'auto';
      a.style.display = 'none';
      document.body.appendChild(a);
      scAudio.el = a;
      a.addEventListener('seeking', function () { scAudio.seeking = true; });
      a.addEventListener('seeked', function () {
        scAudio.seeking = false;
        if (a.readyState >= 2) {
          var v = scAudio.video || findJwVideo();
          if (v && Math.abs(a.currentTime - (v.currentTime + scAudio.offset)) <= 0.35) {
            scAudio.audioStalled = false;
            applyAudioRoute();
          }
        }
      });
      var h = new Hls({
        enableWorker: false,
        lowLatencyMode: false,
        manifestLoadingMaxRetry: 5,
        levelLoadingMaxRetry: 5,
        fragLoadingMaxRetry: 8,
        fragLoadingRetryDelay: 500,
        fragLoadingMaxRetryTimeout: 12000
      });
      scAudio.hls = h;
      function fallbackToVideoAudio(reason) {
        if (scAudio.failed) return;
        scAudio.failed = true;
        console.log('scv audio fallback to video audio: ' + reason);
        try { if (scAudio.tick) { clearInterval(scAudio.tick); scAudio.tick = null; } } catch (e) {}
        try { if (scAudio.hls) scAudio.hls.destroy(); } catch (e) {}
        try { if (scAudio.el) { scAudio.el.pause(); scAudio.el.remove(); } } catch (e) {}
        scAudio.el = null;
        var m = (nativeMuteWanted === true);
        if (scAudio.gA) { try { scAudio.gA.gain.value = 0; } catch (e) {} }
        if (scAudio.gV) { try { scAudio.gV.gain.value = m ? 0 : 1; } catch (e) {} }
        var vf = scAudio.video || findJwVideo();
        if (vf) {
          try { vf.muted = m; vf.volume = m ? 0 : 1; } catch (e) {}
        }
      }
      a.addEventListener('waiting', function () {
        scAudio.audioStalled = true;
        applyAudioRoute(); // keep muxed video audio audible during a stall
      });
      a.addEventListener('stalled', function () {
        scAudio.audioStalled = true;
        applyAudioRoute();
      });
      function onAudioReady() {
        if (scAudio.failed) return;
        var v = scAudio.video || findJwVideo();
        if (v) {
          scAudio.seeking = false;
          scAudio.lastSeek = 0;
          alignExternalAudio(v, a);
        } else {
          scAudio.audioStalled = false;
          applyAudioRoute();
        }
      }
      a.addEventListener('canplay', onAudioReady);
      a.addEventListener('playing', onAudioReady);
      a.addEventListener('error', function () {
        fallbackToVideoAudio('audio element error');
      });

      h.on(Hls.Events.ERROR, function (ev, d) {
        if (!d || !d.fatal) return;
        console.log('scv audio error ' + d.type + ' ' + d.details);
        if (d.type === Hls.ErrorTypes.NETWORK_ERROR && scAudio.netRetries < 4) {
          scAudio.netRetries++;
          setTimeout(function () { try { if (!scAudio.failed) h.startLoad(); } catch (e) {} }, 800);
        } else if (d.type === Hls.ErrorTypes.MEDIA_ERROR && scAudio.mediaRetries < 3) {
          scAudio.mediaRetries++;
          try { h.recoverMediaError(); } catch (e) {}
        } else {
          fallbackToVideoAudio(d.details || d.type);
        }
      });
      h.loadSource(url);
      h.attachMedia(a);
      a.muted = (nativeMuteWanted === true);

      function initialSync() {
        var v = findJwVideo();
        if (!v) { setTimeout(initialSync, 200); return; }
        bindScVideo(v);
        var waOk = setupWebAudio(v, a);
        if (waOk) { try { v.muted = false; v.volume = 1; } catch (e) {} }
        loadSavedOffset();
        scAudio.seeking = false;
        scAudio.lastSeek = 0;
        alignExternalAudio(v, a);
        console.log('scv audio ready v=' + v.currentTime.toFixed(2) + ' a=' + a.currentTime.toFixed(2) +
          ' off=' + scAudio.offset.toFixed(3) + ' known=' + scAudio.offsetKnown + ' wa=' + waOk);
        // The initial value (catalogue/local) is used immediately, while a
        // fresh capture runs in parallel to verify/recalculate this title.
        startCapture(v, a);
      }
      if (a.readyState >= 1) initialSync();
      else a.addEventListener('loadedmetadata', initialSync, { once: true });

      scAudio.tick = setInterval(function () {
        var v2 = scAudio.video || findJwVideo();
        if (!v2 || !scAudio.el) return;
        if (scAudio.video !== v2) bindScVideo(v2);
        try {
          if (scAudio.ctx && scAudio.ctx.state !== 'running') scAudio.ctx.resume().catch(function () {});
          if (v2.paused || v2.ended) {
            if (!a.paused) a.pause();
            return;
          }
          var desired = v2.currentTime + scAudio.offset;
          if (scAudio.audioStalled && a.readyState >= 2 && !scAudio.seeking &&
              Math.abs(a.currentTime - desired) <= 0.35) {
            scAudio.audioStalled = false;
            applyAudioRoute();
          }
          if (desired <= 0) {
            if (!a.paused) a.pause();
            try { if (a.currentTime > 0.05) a.currentTime = 0; } catch (e) {}
            return;
          }
          if (a.paused && a.readyState >= 2) a.play().catch(function () {});
          var baseRate = v2.playbackRate || 1;
          var diff = a.currentTime - desired;
          var targetRate = baseRate;
          if (a.readyState >= 1 && !scAudio.seeking) {
            if (Math.abs(diff) > 0.25) {
              scAudio.audioStalled = true;
              applyAudioRoute();
              seekScAudio(desired);
            } else if (diff < -0.04) {
              targetRate = baseRate * 1.05;
            } else if (diff > 0.04) {
              targetRate = baseRate * 0.95;
            }
          }
          if (Math.abs(a.playbackRate - targetRate) > 0.001) {
            a.playbackRate = targetRate;
          }
          var now = Date.now();
          if (now - scAudio.lastLog > 1500) {
            scAudio.lastLog = now;
            console.log('scv sync v=' + v2.currentTime.toFixed(2) +
              ' a=' + a.currentTime.toFixed(2) + ' off=' + scAudio.offset.toFixed(3) +
              ' diff=' + diff.toFixed(2) + ' rs=' + a.readyState +
              ' seeking=' + scAudio.seeking + ' paused=' + a.paused);
          }
        } catch (e) {}
      }, 250);
    } catch (e) {
      console.log('scv audio start failed ' + e);
      scAudio.starting = false;
      scAudio.el = null;
    }
  }

  setInterval(function () {
    if (scAudio.el || scAudio.failed) return;
    var url = '';
    try {
      url = (typeof AndroidJs !== 'undefined' && AndroidJs.getScAudioUrl)
        ? AndroidJs.getScAudioUrl() : '';
    } catch (e) {}
    if (url) startScAudio(url);
  }, 400);


  // cover: riempie lo schermo su telefoni alti (niente barre nere sopra/sotto).
  try {
    var st = document.createElement('style');
    st.textContent = '.jw-video{object-fit:cover !important;} .jw-reset{color:inherit;}';
    (document.head || document.documentElement).appendChild(st);
  } catch (e) { /* no-op */ }
})();
