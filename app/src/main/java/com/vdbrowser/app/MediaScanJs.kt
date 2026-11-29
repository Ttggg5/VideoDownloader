package com.vdbrowser.app

/** Page scripts that report video URLs through the "VDBridge" JavaScript interface. */
object MediaScanJs {

    /** Report every <video>/<source> URL currently in the DOM. */
    val SCRIPT = """
        (function() {
          try {
            var add = function(u) {
              if (u && u.indexOf('blob:') !== 0 && u.indexOf('data:') !== 0) {
                VDBridge.onMediaFound(u);
              }
            };
            document.querySelectorAll('video').forEach(function(v) {
              add(v.currentSrc); add(v.src);
              v.querySelectorAll('source').forEach(function(s) { add(s.src); });
            });
            document.querySelectorAll('source').forEach(function(s) { add(s.src); });
          } catch (e) {}
        })();
    """.trimIndent()

    /** Muted playback: many players only request the real video file once it starts. */
    val START_PLAYBACK = """
        (function() {
          try {
            document.querySelectorAll('video').forEach(function(v) {
              v.muted = true;
              var p = v.play();
              if (p && p.catch) p.catch(function() {});
            });
          } catch (e) {}
        })();
    """.trimIndent()

    /**
     * True when the point is on a thumbnail that plays a preview while held:
     * a <video> inside the card, or preview markers in its attributes.
     */
    fun previewCheck(x: Float, y: Float): String = """
        (function(){
          try {
            var e = document.elementFromPoint($x, $y);
            if (!e) return false;
            var re = /preview|trailer|mediabook|teaser|webm|\.mp4|hover/i;
            var n = e.closest ? (e.closest('a[href]') || e) : e;
            for (var depth = 0; n && depth < 5; depth++, n = n.parentElement) {
              if (n.tagName === 'VIDEO' || (n.querySelector && n.querySelector('video'))) return true;
              var nodes = [n];
              if (n.querySelectorAll) {
                var kids = n.querySelectorAll('img,div,span,picture,source');
                for (var k = 0; k < kids.length && k < 30; k++) nodes.push(kids[k]);
              }
              for (var j = 0; j < nodes.length; j++) {
                var at = nodes[j].attributes || [];
                for (var i = 0; i < at.length; i++) {
                  var a = at[i];
                  if (a.name === 'href' || a.name === 'class' || a.name === 'id') continue;
                  if (re.test(a.name) || (a.name.indexOf('data-') === 0 && re.test(a.value))) return true;
                }
              }
              if (n.tagName === 'BODY') break;
            }
          } catch (err) {}
          return false;
        })()
    """.trimIndent()

    /**
     * Touch "hover": holding a finger still sends mouseover/mouseenter so
     * hover-only preview thumbnails start playing; touching elsewhere or
     * scrolling sends mouseout/mouseleave to stop them.
     */
    val HOVER_JS = """
        (function(){
          if (window.__vdHover) return;
          window.__vdHover = true;
          var timer = null, sx = 0, sy = 0, hovered = null;
          function chain(el){ var c = []; while (el && el.nodeType === 1) { c.push(el); el = el.parentElement; } return c; }
          function fire(el, type, bubbles, x, y){
            try {
              var Ctor = type.indexOf('pointer') === 0 && window.PointerEvent ? PointerEvent : MouseEvent;
              el.dispatchEvent(new Ctor(type, {bubbles: bubbles, cancelable: true, clientX: x, clientY: y, view: window, pointerType: 'mouse'}));
            } catch (e) {}
          }
          function leave(){
            if (!hovered) return;
            var el = hovered; hovered = null;
            fire(el, 'pointerout', true, 0, 0); fire(el, 'mouseout', true, 0, 0);
            chain(el).forEach(function(n){ fire(n, 'pointerleave', false, 0, 0); fire(n, 'mouseleave', false, 0, 0); });
          }
          document.addEventListener('touchstart', function(ev){
            if (ev.touches.length !== 1) return;
            var t = ev.touches[0], target = ev.target;
            sx = t.clientX; sy = t.clientY;
            if (hovered && !(hovered === target || hovered.contains(target))) leave();
            clearTimeout(timer);
            timer = setTimeout(function(){
              timer = null;
              if (hovered === target) return;
              hovered = target;
              fire(target, 'pointerover', true, sx, sy); fire(target, 'mouseover', true, sx, sy);
              chain(target).reverse().forEach(function(n){ fire(n, 'pointerenter', false, sx, sy); fire(n, 'mouseenter', false, sx, sy); });
              fire(target, 'mousemove', true, sx, sy);
            }, 250);
          }, {passive: true, capture: true});
          document.addEventListener('touchmove', function(ev){
            var t = ev.touches[0];
            if (timer && t && (Math.abs(t.clientX - sx) > 10 || Math.abs(t.clientY - sy) > 10)) { clearTimeout(timer); timer = null; }
          }, {passive: true, capture: true});
          document.addEventListener('touchend', function(){ if (timer) { clearTimeout(timer); timer = null; } }, {passive: true, capture: true});
          window.addEventListener('scroll', leave, {passive: true});
        })();
    """.trimIndent()
}
