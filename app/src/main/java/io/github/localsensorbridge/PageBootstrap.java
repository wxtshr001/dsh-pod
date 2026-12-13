package io.github.localsensorbridge;

import java.nio.charset.StandardCharsets;
import java.io.*;

/** Same-origin script, loaded before page code without weakening the offline CSP. */
final class PageBootstrap {
    private PageBootstrap() {}
    static final String FILE = "__phonehw_lifecycle.js";
    // Keep the original doctype first, and stream even very large HTML files.
    static InputStream inject(InputStream input) throws IOException {
        BufferedInputStream body = new BufferedInputStream(input);
        byte[] prefix = new byte[512];
        body.mark(prefix.length);
        int n = body.read(prefix);
        body.reset();
        String text = new String(prefix, 0, Math.max(n, 0), StandardCharsets.ISO_8859_1);
        int at = text.startsWith("\u00ef\u00bb\u00bf") ? 3 : 0;
        while (at < text.length() && Character.isWhitespace(text.charAt(at))) at++;
        if (text.regionMatches(true, at, "<!doctype", 0, 9) && text.indexOf('>', at) >= 0)
            at = text.indexOf('>', at) + 1;
        ByteArrayOutputStream first = new ByteArrayOutputStream();
        for (int i = 0; i < at; i++) first.write(body.read());
        first.write(("<script src=\"/" + FILE + "\"></script>").getBytes(StandardCharsets.US_ASCII));
        return new SequenceInputStream(new ByteArrayInputStream(first.toByteArray()), body);
    }

    static final byte[] SCRIPT = """
        (() => {
          'use strict'
          window.__phonehwStartupError = false
          addEventListener('error', e => {
            window.__phonehwStartupError = true
            if (e.message) PhoneHW.report('JS ' + e.lineno + ' ' + e.message)
            else if (e.target?.tagName) PhoneHW.report('resource ' + e.target.tagName)
          }, true) // Resource errors do not bubble. Never log the resource URL.
          addEventListener('unhandledrejection', e => {
            window.__phonehwStartupError = true
            PhoneHW.report('promise ' + String(e.reason).slice(0, 320))
          })
          // pauseTimers() would also suspend other WebViews in the same process.
          const later = window.setTimeout.bind(window), cancel = window.clearTimeout.bind(window)
          const tasks = new Map()
          let next = 0, paused = false, hidden = document.hidden
          function schedule(t) {
            if (hidden || paused) return
            t.due = performance.now() + t.remaining
            t.handle = later(() => {
              if (!tasks.has(t.id) || paused || hidden) return
              if (!t.repeat) tasks.delete(t.id)
              try { t.fn.apply(window, t.args) }
              finally {
                if (t.repeat && tasks.has(t.id)) {
                  t.remaining = t.ms
                  schedule(t)
                }
              }
            }, t.remaining)
          }
          function add(fn, delay, repeat, args) {
            if (typeof fn !== 'function') throw new TypeError('A function is required')
            const ms = Math.max(repeat ? 4 : 0, Number(delay) || 0)
            const t = {id: ++next, fn, ms, repeat, args, remaining:ms}
            tasks.set(t.id, t)
            schedule(t)
            return t.id
          }
          window.setTimeout = (fn, ms, ...args) => add(fn, ms, false, args)
          window.setInterval = (fn, ms, ...args) => add(fn, ms, true, args)
          window.clearTimeout = window.clearInterval = id => {
            const task = tasks.get(Number(id))
            if (task) { cancel(task.handle); tasks.delete(task.id) }
          }
          function visibility(background) {
            const wasStopped = paused || hidden
            paused = background
            hidden = document.hidden
            if (wasStopped === (paused || hidden)) return
            for (const task of tasks.values()) {
              if (wasStopped) schedule(task)
              else {
                cancel(task.handle)
                task.remaining = Math.max(0, task.due - performance.now())
              }
            }
          }
          window.__phonehwVisibility = visibility
          document.addEventListener('visibilitychange', () => visibility(paused))
        })()
        """.getBytes(StandardCharsets.UTF_8);
}
