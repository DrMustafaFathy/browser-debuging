(function () {
  if (window.__clintMediaScan) return;
  var bridge = window.ClintMediaBridge;
  if (!bridge) return;
  var stringify = JSON.stringify;
  var mediaScan = (function () {
    function shadowOf(el) {
      try { return el.shadowRoot || null; } catch (e) { return null; }
    }

    var EXT = "mp4|m4v|webm|mkv|mov|3gp|3g2|flv|avi|wmv|m3u8|mpd|mp3|m4a|aac|ogg|oga|opus|flac|wav|weba|vtt|srt|ass|ssa|ttml";
    var SUB_EXT = /\.(vtt|srt|ass|ssa|ttml)$/i;
    var AUDIO_EXT = /\.(mp3|m4a|aac|oga|opus|flac|wav|weba)$/i;
    var MEDIA_EXT_NO_SUB = "mp4|m4v|webm|mkv|mov|3gp|3g2|flv|avi|wmv|m3u8|mpd|mp3|m4a|aac|ogg|oga|opus|flac|wav|weba";
    var PATH_RE = new RegExp("\\.(" + EXT + ")$", "i");
    var ABS_RE = new RegExp("https?://[^\\s\"'<>()\\[\\]{}|^`\\\\]+?\\.(?:" + MEDIA_EXT_NO_SUB + ")(?:[?#][^\\s\"'<>()\\[\\]{}|^`\\\\]*)?(?=[\\s\"'<>()\\[\\]{}|^`\\\\,;]|$)", "gi");
    var QUOTED_RE = new RegExp("[\"']((?:\\.{0,2}/)?[^\\s\"'<>()\\[\\]{}|^`\\\\:]{1,1024}?\\.(?:" + MEDIA_EXT_NO_SUB + ")(?:\\?[^\\s\"'<>\\\\]*)?)[\"']", "gi");
    var FB_STUB_RE = /(\/captions\/empty|\/subtitles\/empty|\/api\/graphql|\/ajax\/|\/logging|placeholder|auto_caption_stub|dummy)/i;
    var LABEL_ATTRS = ["label", "data-label", "title", "res", "data-res", "size", "data-size", "data-quality", "quality", "data-title"];
    var DATA_SELECTOR = "[data-setup],[data-config],[data-video],[data-videos],[data-sources],[data-src],[data-file],[data-url],[data-hls],[data-mp4],[data-stream],[data-source],[data-video-src],[data-video-url],[data-media],[data-mp4-url],[data-hls-url],[data-dash],[flashvars]";
    var META_SELECTOR = "meta[property^='og:video'],meta[property^='og:audio'],meta[name^='twitter:player:stream'],meta[itemprop='contentUrl'],meta[itemprop='embedUrl'],link[itemprop='contentUrl'],link[rel='preload'][as='video'],link[rel='preload'][as='audio'],link[rel='preload'][as='fetch']";
    var MAX_ITEMS = 120;
    var MAX_SCRIPT_CHARS = 4 * 1024 * 1024;
    var sent = new Set();
    var scannedScripts = new WeakSet();
    var active = false;
    var observer = null;
    var timer = 0;
    var sentCount = 0;
    var activeTimer = 0;
    var lastSpaUrl = "";
    var lastActiveSig = "";
    var spaHooked = false;

    function isFacebookHost() {
      var h = (location.hostname || "").toLowerCase();
      return h === "facebook.com" || h.endsWith(".facebook.com") || h === "fb.watch" || h.endsWith(".fb.watch") || h === "fb.com" || h.endsWith(".fb.com");
    }

    function absolute(u) {
      if (!u) return null;
      var s = String(u).trim();
      if (!s || s.length > 4096) return null;
      if (/^(blob|data|javascript|mediasource|about):/i.test(s)) return null;
      try {
        var r = new URL(s, document.baseURI);
        return r.protocol === "http:" || r.protocol === "https:" ? r.href.split("#")[0] : null;
      } catch (e) { return null; }
    }

    function hasMediaPath(u) {
      try { return PATH_RE.test(new URL(u).pathname); } catch (e) { return false; }
    }

    function kindOf(u, hint) {
      if (hint) return hint;
      var p = "";
      try { p = new URL(u).pathname; } catch (e) {}
      if (SUB_EXT.test(p)) return "s";
      if (AUDIO_EXT.test(p)) return "a";
      return "";
    }

    function cleanLabel(v) {
      if (v === null || v === undefined) return "";
      var s = String(v).replace(/\s+/g, " ").trim();
      if (/^\d{3,4}$/.test(s)) s += "p";
      return s.length > 40 ? "" : s;
    }

    function add(out, raw, hint, label, lang, fromTrack) {
      if (sentCount + out.length >= MAX_ITEMS) return;
      var u = absolute(raw);
      if (!u || u === location.href || sent.has(u)) return;
      var t = kindOf(u, hint);
      if (t === "s" && isFacebookHost() && FB_STUB_RE.test(u)) return;
      sent.add(u);
      var entry = { u: u, t: t, l: cleanLabel(label), g: lang ? String(lang).slice(0, 16) : "" };
      if (fromTrack === true) entry.tr = true;
      out.push(entry);
    }

    function normalize(text) {
      return text
        .replace(/\\u002[fF]/g, "/")
        .replace(/\\u0026/g, "&")
        .replace(/\\u003[dD]/g, "=")
        .replace(/\\\//g, "/")
        .replace(/&amp;/g, "&");
    }

    function scanText(out, text, quoted) {
      if (!text || text.indexOf(".") < 0) return;
      var t = normalize(text);
      var m;
      ABS_RE.lastIndex = 0;
      while ((m = ABS_RE.exec(t)) !== null) add(out, m[0], "", "", "");
      if (!quoted) return;
      QUOTED_RE.lastIndex = 0;
      while ((m = QUOTED_RE.exec(t)) !== null) {
        if (m[1].indexOf("/") >= 0) add(out, m[1], "", "", "");
      }
    }

    function labelOf(el) {
      for (var i = 0; i < LABEL_ATTRS.length; i++) {
        var v = el.getAttribute(LABEL_ATTRS[i]);
        if (v) return v;
      }
      return "";
    }

    function roots(full) {
      var list = [document];
      if (!full || !document.documentElement) return list;
      var all = document.querySelectorAll("*");
      for (var i = 0; i < all.length; i++) {
        var sr = shadowOf(all[i]);
        if (sr) list.push(sr);
      }
      return list;
    }

    function scanMediaElements(out, root) {
      var media = root.querySelectorAll("video,audio");
      for (var i = 0; i < media.length; i++) {
        var el = media[i];
        var hint = el.tagName === "AUDIO" ? "a" : "";
        add(out, el.getAttribute("src"), hint, labelOf(el), "");
        add(out, el.currentSrc, hint, labelOf(el), "");
        add(out, el.getAttribute("data-src"), hint, labelOf(el), "");
      }
      var sources = root.querySelectorAll("source");
      for (var j = 0; j < sources.length; j++) {
        var s = sources[j];
        var parent = s.parentElement ? s.parentElement.tagName : "";
        if (parent === "PICTURE") continue;
        var type = (s.getAttribute("type") || "").toLowerCase();
        var sh = parent === "AUDIO" || type.indexOf("audio/") === 0 ? "a" : "";
        add(out, s.getAttribute("src"), sh, labelOf(s), "");
        add(out, s.getAttribute("data-src"), sh, labelOf(s), "");
      }
      var tracks = root.querySelectorAll("track");
      for (var k = 0; k < tracks.length; k++) {
        var tr = tracks[k];
        var kind = (tr.getAttribute("kind") || "subtitles").toLowerCase();
        if (kind !== "subtitles" && kind !== "captions") continue;
        add(out, tr.getAttribute("src"), "s", tr.getAttribute("label"), tr.getAttribute("srclang"), true);
      }
    }

    function scanLinks(out, root) {
      var links = root.querySelectorAll("a[href]");
      for (var i = 0; i < links.length; i++) {
        var href = absolute(links[i].getAttribute("href"));
        if (href && hasMediaPath(href)) add(out, href, "", "", "");
      }
      var metas = root.querySelectorAll(META_SELECTOR);
      for (var j = 0; j < metas.length; j++) {
        var v = metas[j].getAttribute("content") || metas[j].getAttribute("href");
        var u = absolute(v);
        if (!u) continue;
        var prop = (metas[j].getAttribute("property") || metas[j].getAttribute("name") || metas[j].getAttribute("as") || "").toLowerCase();
        if (hasMediaPath(u) || prop.indexOf("stream") >= 0 || prop === "video" || prop === "audio" ||
            prop === "og:video" || prop === "og:video:url" || prop === "og:video:secure_url" ||
            prop === "og:audio" || prop === "og:audio:url" || prop === "og:audio:secure_url") {
          add(out, u, prop.indexOf("audio") >= 0 ? "a" : "", "", "");
        }
      }
      var embeds = root.querySelectorAll("embed[src],object[data],param[value]");
      for (var k = 0; k < embeds.length; k++) {
        var e = embeds[k];
        var val = e.getAttribute("src") || e.getAttribute("data") || e.getAttribute("value") || "";
        scanText(out, val, false);
        var abs = absolute(val);
        if (abs && hasMediaPath(abs)) add(out, abs, "", "", "");
      }
    }

    function scanDataAttributes(out, root) {
      var els = root.querySelectorAll(DATA_SELECTOR);
      for (var i = 0; i < els.length && i < 500; i++) {
        var attrs = els[i].attributes;
        for (var j = 0; j < attrs.length; j++) {
          var name = attrs[j].name;
          if (name.indexOf("data-") !== 0 && name !== "flashvars") continue;
          var value = attrs[j].value;
          if (!value || value.length > 200000) continue;
          scanText(out, value, true);
          var abs = /^[\w./-]/.test(value) && value.indexOf(" ") < 0 ? absolute(value) : null;
          if (abs && hasMediaPath(abs)) add(out, abs, "", labelOf(els[i]), "");
        }
      }
    }

    function scanScripts(out) {
      var scripts = document.querySelectorAll("script:not([src])");
      var budget = MAX_SCRIPT_CHARS;
      for (var i = 0; i < scripts.length && budget > 0; i++) {
        var s = scripts[i];
        if (scannedScripts.has(s)) continue;
        var type = (s.getAttribute("type") || "").toLowerCase();
        if (type && type.indexOf("javascript") < 0 && type.indexOf("json") < 0 && type !== "module" && type.indexOf("text/x-") !== 0) continue;
        var text = s.textContent || "";
        if (!text) continue;
        scannedScripts.add(s);
        if (text.length > budget) text = text.slice(0, budget);
        budget -= text.length;
        scanText(out, text, true);
      }
    }

    function readProp(obj, name) {
      try { return obj ? obj[name] : undefined; } catch (e) { return undefined; }
    }

    function scanPlayerList(out, list) {
      var n = Math.min(readProp(list, "length") || 0, 50);
      for (var i = 0; i < n; i++) {
        var item = readProp(list, i);
        if (!item) continue;
        var file = readProp(item, "file") || readProp(item, "src") || readProp(item, "url");
        if (typeof file === "string") add(out, file, "", readProp(item, "label") || readProp(item, "res") || readProp(item, "size") || readProp(item, "quality"), "");
        var sources = readProp(item, "sources");
        if (sources) scanPlayerList(out, sources);
        var tracks = readProp(item, "tracks");
        var tn = Math.min(readProp(tracks, "length") || 0, 50);
        for (var j = 0; j < tn; j++) {
          var tr = readProp(tracks, j);
          var tk = String(readProp(tr, "kind") || "captions").toLowerCase();
          if (tk !== "captions" && tk !== "subtitles") continue;
          var tf = readProp(tr, "file") || readProp(tr, "src");
          if (typeof tf === "string") add(out, tf, "s", readProp(tr, "label"), readProp(tr, "language") || readProp(tr, "srclang"), true);
        }
      }
    }

    function scanPlayers(out) {
      try {
        var jw = window.jwplayer;
        if (typeof jw === "function") {
          for (var i = 0; i < 10; i++) {
            var p = jw(i);
            if (!p || typeof p.getPlaylist !== "function") break;
            scanPlayerList(out, p.getPlaylist());
          }
        }
      } catch (e) {}
      try {
        var vjs = window.videojs;
        var players = vjs && typeof vjs.getPlayers === "function" ? vjs.getPlayers() : null;
        if (players) {
          var keys = Object.keys(players);
          for (var k = 0; k < keys.length && k < 10; k++) {
            var pl = players[keys[k]];
            if (!pl) continue;
            if (typeof pl.currentSources === "function") scanPlayerList(out, pl.currentSources());
            var opts = readProp(pl, "options_");
            if (opts) scanPlayerList(out, readProp(opts, "sources"));
          }
        }
      } catch (e) {}
      try {
        var plyr = readProp(window, "player");
        var src = plyr ? readProp(plyr, "source") : null;
        if (src && typeof src === "object") scanPlayerList(out, readProp(src, "sources"));
      } catch (e) {}
    }

    function report(out) {
      if (!out.length) return;
      sentCount += out.length;
      try { bridge.report(stringify({ f: location.href, ua: navigator.userAgent, items: out })); } catch (e) {}
    }

    function reportActiveVideo() {
      if (!isFacebookHost() || typeof bridge.reportActiveVideo !== "function") return;
      try {
        var videos = document.querySelectorAll("video");
        if (!videos.length) return;
        var vw = window.innerWidth || document.documentElement.clientWidth || 1;
        var vh = window.innerHeight || document.documentElement.clientHeight || 1;
        var best = null;
        var bestScore = -1;
        for (var i = 0; i < videos.length; i++) {
          var v = videos[i];
          var rect = v.getBoundingClientRect();
          if (rect.width < 20 || rect.height < 20) continue;
          var visW = Math.max(0, Math.min(rect.right, vw) - Math.max(rect.left, 0));
          var visH = Math.max(0, Math.min(rect.bottom, vh) - Math.max(rect.top, 0));
          var visArea = visW * visH;
          var ratio = (rect.width * rect.height) > 0 ? visArea / (rect.width * rect.height) : 0;
          var playing = !v.paused && !v.ended && v.currentTime > 0 ? 1 : 0;
          var score = playing * 10000000 + ratio * 100000 + visArea * 0.01;
          if (score > bestScore) {
            bestScore = score;
            best = v;
          }
        }
        if (!best) return;
        var srcs = [];
        function pushSrc(val) {
          var u = absolute(val);
          if (u && srcs.indexOf(u) < 0) srcs.push(u);
        }
        pushSrc(best.currentSrc);
        pushSrc(best.getAttribute("src"));
        pushSrc(best.getAttribute("data-src"));
        var children = best.querySelectorAll("source");
        for (var j = 0; j < children.length; j++) {
          pushSrc(children[j].getAttribute("src"));
          pushSrc(children[j].getAttribute("data-src"));
        }
        var poster = absolute(best.getAttribute("poster")) || "";
        var title = cleanLabel(best.getAttribute("aria-label") || best.getAttribute("title") || document.title || "");
        var payload = {
          f: location.href,
          srcs: srcs,
          poster: poster,
          title: title,
          w: best.videoWidth || 0,
          h: best.videoHeight || 0
        };
        var sig = payload.f + "|" + srcs.join(",") + "|" + poster + "|" + payload.w + "x" + payload.h;
        if (sig === lastActiveSig) return;
        lastActiveSig = sig;
        bridge.reportActiveVideo(stringify(payload));
      } catch (e) {}
    }

    function scheduleActiveVideo(delay) {
      if (!isFacebookHost() || activeTimer) return;
      activeTimer = setTimeout(function () {
        activeTimer = 0;
        reportActiveVideo();
      }, delay);
    }

    function notifySpaNavigation() {
      var href = location.href;
      if (!href || href === lastSpaUrl) return;
      lastSpaUrl = href;
      sent.clear();
      scannedScripts = new WeakSet();
      sentCount = 0;
      lastActiveSig = "";
      try {
        if (typeof bridge.onSpaNavigation === "function") bridge.onSpaNavigation(href);
      } catch (e) {}
      schedule(600, true);
      scheduleActiveVideo(700);
    }

    function hookSpaNavigation() {
      if (spaHooked) return;
      spaHooked = true;
      lastSpaUrl = location.href;
      try {
        var origPush = history.pushState;
        if (typeof origPush === "function") {
          history.pushState = function () {
            var res = origPush.apply(this, arguments);
            notifySpaNavigation();
            return res;
          };
        }
        var origReplace = history.replaceState;
        if (typeof origReplace === "function") {
          history.replaceState = function () {
            var res = origReplace.apply(this, arguments);
            notifySpaNavigation();
            return res;
          };
        }
      } catch (e) {}
      window.addEventListener("popstate", notifySpaNavigation, true);
    }

    function scan(full) {
      if (!document.documentElement || sentCount >= MAX_ITEMS) return;
      var out = [];
      try {
        var list = roots(full);
        for (var i = 0; i < list.length; i++) {
          scanMediaElements(out, list[i]);
          scanLinks(out, list[i]);
          scanDataAttributes(out, list[i]);
        }
        if (!isFacebookHost()) {
          scanScripts(out);
        }
        scanPlayers(out);
      } catch (e) {}
      report(out);
      if (isFacebookHost()) reportActiveVideo();
    }

    function schedule(delay, full) {
      if (timer) return;
      timer = setTimeout(function () {
        timer = 0;
        scan(full);
      }, delay);
    }

    function watch() {
      if (observer || !document.documentElement) return;
      observer = new MutationObserver(function (records) {
        for (var i = 0; i < records.length; i++) {
          var r = records[i];
          if (r.type === "attributes" || r.addedNodes.length) {
            schedule(1500, false);
            scheduleActiveVideo(500);
            return;
          }
        }
      });
      observer.observe(document.documentElement, {
        childList: true,
        subtree: true,
        attributes: true,
        attributeFilter: ["src", "data-src", "href"]
      });
      document.addEventListener("loadstart", function () { schedule(500, false); }, true);
      if (isFacebookHost()) {
        ["play", "playing", "pause", "loadedmetadata"].forEach(function (ev) {
          document.addEventListener(ev, function () { scheduleActiveVideo(500); }, true);
        });
        window.addEventListener("scroll", function () { scheduleActiveVideo(600); }, { passive: true, capture: true });
      }
    }

    function start() {
      hookSpaNavigation();
      scan(true);
      watch();
      setTimeout(function () { scan(true); }, 2500);
      setTimeout(function () { scan(true); }, 8000);
    }

    return function (m) {
      if (m && m.full) {
        sent.clear();
        scannedScripts = new WeakSet();
        sentCount = 0;
        lastActiveSig = "";
        for (var f = 0; f < window.frames.length; f++) {
          try { window.frames[f].postMessage({ __clintMediaScan: true }, "*"); } catch (e) {}
        }
      }
      if (active) { scan(true); return; }
      active = true;
      if (document.readyState === "loading") {
        document.addEventListener("DOMContentLoaded", start, { once: true });
      } else {
        start();
      }
      window.addEventListener("load", function () { scan(true); }, { once: true });
    };
  })();

  window.__clintMediaScan = mediaScan;
  window.addEventListener("message", function (e) {
    if (e.source === window.parent && e.source !== window && e.data && e.data.__clintMediaScan === true) mediaScan({ full: true });
  });
  var enabled = false;
  try { enabled = bridge.isEnabled() === true; } catch (e) {}
  if (enabled) mediaScan({});
})();
