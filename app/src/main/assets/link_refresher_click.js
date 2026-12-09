(function () {
  // Used by LinkRefresher in a hidden browser: find the page's "play" button
  // (or the video itself), press it, and report any video addresses seen.
  // Returns a JSON string: {"tap": {"x":..,"y":..} | null, "srcs": [..], "clicked": ".."}
  var out = { tap: null, srcs: [], clicked: "" };
  try {
    var vw = window.innerWidth || 1280, vh = window.innerHeight || 720;

    function visible(el, r) {
      if (r.width < 16 || r.height < 16) return false;
      if (r.bottom < 0 || r.right < 0) return false;
      var st = window.getComputedStyle(el);
      return st.visibility !== "hidden" && st.display !== "none" && parseFloat(st.opacity || "1") > 0.05;
    }

    function labelOf(el) {
      var cls = typeof el.className === "string" ? el.className : (el.className && el.className.baseVal) || "";
      var text = el.children.length <= 3 ? (el.innerText || el.textContent || "") : "";
      return [el.getAttribute("aria-label") || "", el.getAttribute("title") || "",
              el.getAttribute("alt") || "", el.getAttribute("value") || "", cls, el.id || "",
              text.slice(0, 60)].join(" ");
    }

    // 1. Any media elements: note their address and try to start them.
    var media = document.querySelectorAll("video, audio, source");
    for (var m = 0; m < media.length; m++) {
      var v = media[m];
      var s = v.currentSrc || v.src || "";
      if (/^https?:/i.test(s)) out.srcs.push(s);
      if (v.tagName !== "SOURCE" && v.paused && typeof v.play === "function") {
        try { v.muted = true; var p = v.play(); if (p && p.catch) p.catch(function () {}); } catch (e) {}
      }
    }

    // 2. The best-looking "play" control.
    var GOOD = /(^|[^a-z])play([^a-z]|$)|play[-_ ]?(video|button|btn|icon|now|large|big)|big[-_ ]?play/i;
    var BAD = /playlist|replay|autoplay|display|played|playback|player[-_ ]?(settings|speed|controls?-bar)|screenplay|playstation|google ?play|play ?store/i;
    var els = document.querySelectorAll("button, a, [role=button], div, span, svg, i, img, input");
    var best = null, bestScore = 0;
    for (var i = 0; i < els.length; i++) {
      var el = els[i];
      var tries = parseInt(el.getAttribute("data-lr-tries") || "0", 10);
      if (tries >= 2) continue;
      var label = labelOf(el);
      if (!GOOD.test(label)) continue;
      if (BAD.test(label) && !/play[-_ ]?(video|button|btn)|^\s*play\s*$/i.test(label)) continue;
      var r = el.getBoundingClientRect();
      if (!visible(el, r)) continue;
      var score = 10;
      var tag = el.tagName;
      if (tag === "BUTTON" || el.getAttribute("role") === "button") score += 5;
      if (/^\s*play( video| now)?\s*$/i.test((el.innerText || "").trim()) ||
          /^\s*play/i.test(el.getAttribute("aria-label") || "")) score += 10;
      // Prefer larger controls near the middle of the screen, penalise huge containers.
      var area = r.width * r.height;
      if (area > vw * vh * 0.6) score -= 8;
      score += Math.min(area / 5000, 6);
      var cx = r.left + r.width / 2, cy = r.top + r.height / 2;
      score -= Math.min(Math.abs(cy - vh / 2) / vh * 4, 4);
      score -= tries * 6;
      if (score > bestScore) { bestScore = score; best = el; }
    }

    // 3. Nothing labelled "play": fall back to the biggest video or embedded player.
    if (!best) {
      var bigs = document.querySelectorAll("video, iframe, [class*=player], [id*=player]");
      var bestArea = 0;
      for (var b = 0; b < bigs.length; b++) {
        var bel = bigs[b];
        if (parseInt(bel.getAttribute("data-lr-tries") || "0", 10) >= 2) continue;
        var br = bel.getBoundingClientRect();
        if (!visible(bel, br)) continue;
        var a = br.width * br.height;
        if (a > bestArea) { bestArea = a; best = bel; }
      }
    }

    if (best) {
      best.setAttribute("data-lr-tries", String(parseInt(best.getAttribute("data-lr-tries") || "0", 10) + 1));
      try { best.scrollIntoView({ block: "center", inline: "center" }); } catch (e) {}
      var rr = best.getBoundingClientRect();
      var x = rr.left + rr.width / 2, y = rr.top + rr.height / 2;
      out.tap = { x: x, y: y };
      out.clicked = (best.tagName + " " + labelOf(best)).slice(0, 80);
      if (best.tagName !== "IFRAME") {
        try {
          var opts = { bubbles: true, cancelable: true, view: window, clientX: x, clientY: y };
          ["pointerdown", "mousedown", "pointerup", "mouseup"].forEach(function (t) {
            try {
              var ev = t.indexOf("pointer") === 0 && window.PointerEvent ? new PointerEvent(t, opts) : new MouseEvent(t, opts);
              best.dispatchEvent(ev);
            } catch (e) {}
          });
          if (typeof best.click === "function") best.click();
          else best.dispatchEvent(new MouseEvent("click", opts));
        } catch (e) {}
      }
    }
  } catch (e) {
    out.error = String(e);
  }
  return JSON.stringify(out);
})();
