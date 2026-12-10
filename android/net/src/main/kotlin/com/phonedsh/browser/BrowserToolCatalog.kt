// SPDX-License-Identifier: MIT
// phone-dsh — :net / com.phonedsh.browser: Data models, DOM automation scripts, and tool catalog.
package com.phonedsh.browser

import com.phonedsh.agentcore.JsonArray
import com.phonedsh.agentcore.JsonBool
import com.phonedsh.agentcore.JsonNumber
import com.phonedsh.agentcore.JsonObject
import com.phonedsh.agentcore.JsonString
import com.phonedsh.agentcore.JsonValue
import com.phonedsh.agentcore.toJsonString

// MARK: - Data Models & Driver Interface

public data class BrowserTabSummary(
    val tabId: String,
    val url: String,
    val title: String,
    val active: Boolean,
    val loading: Boolean,
    val desktopMode: Boolean = false,
) {
    public fun toJson(): JsonObject = JsonObject(
        mapOf(
            "tabId" to JsonString(tabId),
            "url" to JsonString(url),
            "title" to JsonString(title),
            "active" to JsonBool(active),
            "loading" to JsonBool(loading),
            "desktopMode" to JsonBool(desktopMode),
        ),
    )
}

public data class BrowserElementInfo(
    val ref: String,
    val tag: String,
    val role: String = "",
    val type: String = "",
    val name: String = "",
    val value: String = "",
    val placeholder: String = "",
    val href: String = "",
    val disabled: Boolean = false,
    val checked: Boolean? = null,
) {
    public fun toJson(): JsonObject {
        val m = LinkedHashMap<String, JsonValue>()
        m["ref"] = JsonString(ref)
        m["tag"] = JsonString(tag)
        if (role.isNotEmpty()) m["role"] = JsonString(role)
        if (type.isNotEmpty()) m["type"] = JsonString(type)
        if (name.isNotEmpty()) m["name"] = JsonString(name)
        if (value.isNotEmpty()) m["value"] = JsonString(value)
        if (placeholder.isNotEmpty()) m["placeholder"] = JsonString(placeholder)
        if (href.isNotEmpty()) m["href"] = JsonString(href)
        if (disabled) m["disabled"] = JsonBool(true)
        if (checked != null) m["checked"] = JsonBool(checked)
        return JsonObject(m)
    }
}

public data class BrowserSnapshotResult(
    val tabId: String,
    val url: String,
    val title: String,
    val loading: Boolean,
    val desktopMode: Boolean,
    val scope: String = "viewport",
    val moreBelow: Boolean = false,
    val elements: List<BrowserElementInfo>,
    val text: String,
) {
    public fun toJson(): JsonObject = JsonObject(
        mapOf(
            "tabId" to JsonString(tabId),
            "url" to JsonString(url),
            "title" to JsonString(title),
            "loading" to JsonBool(loading),
            "desktopMode" to JsonBool(desktopMode),
            "scope" to JsonString(scope),
            "moreBelow" to JsonBool(moreBelow),
            "elements" to JsonArray(elements.map { it.toJson() }),
            "text" to JsonString(text),
        ),
    )
}

public data class BrowserActionResult(
    val tabId: String,
    val url: String,
    val title: String,
    val detail: String = "",
) {
    public fun toJson(): JsonObject {
        val m = LinkedHashMap<String, JsonValue>()
        m["ok"] = JsonBool(true)
        m["tabId"] = JsonString(tabId)
        m["url"] = JsonString(url)
        m["title"] = JsonString(title)
        if (detail.isNotEmpty()) m["detail"] = JsonString(detail)
        return JsonObject(m)
    }
}

public data class BrowserFetchResult(
    val ok: Boolean,
    val status: Int,
    val statusText: String,
    val url: String,
    val headers: Map<String, String>,
    val body: String,
) {
    public fun toJson(): JsonObject = JsonObject(
        mapOf(
            "ok" to JsonBool(ok),
            "status" to JsonNumber(status.toString()),
            "statusText" to JsonString(statusText),
            "url" to JsonString(url),
            "headers" to JsonObject(headers.mapValues { JsonString(it.value) }),
            "body" to JsonString(body),
        ),
    )
}

public data class BrowserScreenshotResult(
    val tabId: String,
    val url: String,
    val title: String,
    val mimeType: String,
    val data: ByteArray,
    val width: Int,
    val height: Int,
)

public enum class BrowserUserHandoffStatus(public val wire: String) {
    COMPLETED("completed"),
    CANCELLED("cancelled"),
    TIMEOUT("timeout"),
}

public data class BrowserUserHandoffResult(
    val status: BrowserUserHandoffStatus,
    val tabId: String,
    val url: String,
    val title: String,
) {
    public fun toJson(): JsonObject = JsonObject(
        mapOf(
            "status" to JsonString(status.wire),
            "tabId" to JsonString(tabId),
            "url" to JsonString(url),
            "title" to JsonString(title),
        ),
    )
}

public class BrowserDriverException(
    public val code: String,
    override val message: String,
) : Exception(message)

/** Platform implementation driving the hidden/visible native Android WebView browser. */
public interface BrowserDriving {
    public suspend fun navigate(url: String, tabId: String?, timeoutMs: Int): BrowserActionResult
    public suspend fun goBack(tabId: String?): BrowserActionResult
    public suspend fun goForward(tabId: String?): BrowserActionResult
    public suspend fun reload(tabId: String?): BrowserActionResult
    public suspend fun snapshot(tabId: String?, scope: String, maxTextChars: Int, maxElements: Int): BrowserSnapshotResult
    public suspend fun click(target: String, tabId: String?): BrowserActionResult
    public suspend fun fill(target: String?, text: String, clear: Boolean, submit: Boolean, tabId: String?): BrowserActionResult
    public suspend fun press(key: String, target: String?, tabId: String?): BrowserActionResult
    public suspend fun selectOption(target: String, value: String?, label: String?, index: Int?, tabId: String?): BrowserActionResult
    public suspend fun scroll(direction: String, amount: Int, selector: String?, tabId: String?): BrowserActionResult
    public suspend fun waitFor(selector: String?, urlContains: String?, expression: String?, timeoutMs: Int, tabId: String?): BrowserActionResult
    public suspend fun fetch(url: String, method: String, headers: Map<String, String>, body: String?, timeoutMs: Int, tabId: String?): BrowserFetchResult
    public suspend fun evaluate(expression: String, tabId: String?): String
    public suspend fun screenshot(tabId: String?): BrowserScreenshotResult
    public suspend fun listTabs(): List<BrowserTabSummary>
    public suspend fun newTab(url: String?, activate: Boolean): BrowserTabSummary
    public suspend fun switchTab(tabId: String): BrowserTabSummary
    public suspend fun closeTab(tabId: String): List<BrowserTabSummary>
    public suspend fun clearData(scope: String): String
    public suspend fun handoffToUser(reason: String, url: String?, tabId: String?, timeoutSeconds: Int): BrowserUserHandoffResult
    public suspend fun cancelPendingUserHandoff()
}

// MARK: - Shared Ego-Lite-Inspired DOM Automation Scripts

public object BrowserAutomationScripts {
    public const val PASSWORD_BLOCKED_ERROR_CODE: String = "password_field_blocked"
    public const val PASSWORD_BLOCKED_MESSAGE: String =
        "安全限制：禁止通过 browser_fill 自动填写密码框（input[type=password]），请调用 browser_handoff 让用户在内置浏览器中自行输入密码。"

    private val resolverHelper = """
    const __pdshNorm = (s) => String(s || '').replace(/\s+/g, ' ').trim();
    const __pdshAllNodes = (root = document) => {
      const out = [];
      const walk = (node) => {
        if (!node) return;
        const els = node.querySelectorAll ? node.querySelectorAll('*') : [];
        for (const el of els) {
          out.push(el);
          if (el.shadowRoot) walk(el.shadowRoot);
        }
      };
      walk(root);
      return out;
    };
    const __pdshRoleOf = (el) => {
      const explicit = __pdshNorm(el.getAttribute && el.getAttribute('role')).toLowerCase();
      if (explicit) return explicit;
      const tag = (el.tagName || '').toLowerCase();
      if (tag === 'a' && el.hasAttribute('href')) return 'link';
      if (tag === 'button') return 'button';
      if (tag === 'textarea') return 'textbox';
      if (tag === 'select') return 'combobox';
      if (tag === 'input') {
        const t = (el.getAttribute('type') || 'text').toLowerCase();
        if (t === 'button' || t === 'submit' || t === 'reset') return 'button';
        if (t === 'checkbox') return 'checkbox';
        if (t === 'radio') return 'radio';
        return 'textbox';
      }
      if (el.isContentEditable) return 'textbox';
      return tag;
    };
    const __pdshNameOf = (el) => {
      if (!el || !el.getAttribute) return '';
      let label = __pdshNorm(el.getAttribute('aria-label') || el.getAttribute('title') || el.getAttribute('alt') || '');
      if (!label && el.id) {
        try {
          const lbl = document.querySelector('label[for="' + CSS.escape(el.id) + '"]');
          if (lbl) label = __pdshNorm(lbl.innerText || lbl.textContent || '');
        } catch (_) {}
      }
      if (!label) label = __pdshNorm(el.innerText || el.textContent || '');
      if (!label) label = __pdshNorm(el.getAttribute('placeholder') || el.value || '');
      return label.slice(0, 160);
    };
    const __pdshQueryCSS = (sel) => {
      const direct = document.querySelector(sel);
      if (direct) return direct;
      for (const el of __pdshAllNodes()) {
        if (el.shadowRoot) {
          try {
            const hit = el.shadowRoot.querySelector(sel);
            if (hit) return hit;
          } catch (_) {}
        }
      }
      return null;
    };
    const __pdshResolve = (rawTarget) => {
      const t = __pdshNorm(rawTarget);
      if (!t) return null;
      const refMatch = t.match(/^(?:@|ref=|e)(\d+)$/i);
      if (refMatch) {
        const ref = '@' + refMatch[1];
        return __pdshQueryCSS('[data-pdsh-ref="' + ref + '"]');
      }
      if (t.startsWith('text=')) {
        const q = t.slice(5);
        const exact = (q.startsWith('"') && q.endsWith('"')) || (q.startsWith("'") && q.endsWith("'"));
        const needle = exact ? q.slice(1, -1) : q.toLowerCase();
        const nodes = __pdshAllNodes().filter((el) => {
          const rect = el.getBoundingClientRect();
          if (rect.width <= 1 || rect.height <= 1) return false;
          const txt = __pdshNorm(el.innerText || el.textContent || el.getAttribute('aria-label') || '');
          if (!txt) return false;
          return exact ? txt === needle : txt.toLowerCase().includes(needle);
        });
        return nodes.length ? nodes[nodes.length - 1] : null;
      }
      if (t.startsWith('loc=role:')) {
        const spec = t.slice(9);
        const m = spec.match(/^([a-zA-Z0-9_-]+)(?:\[name([*]?)=['"](.+?)['"]\])?$/);
        if (m) {
          const wantRole = m[1].toLowerCase();
          const substr = m[2] === '*';
          const wantName = m[3] || '';
          for (const el of __pdshAllNodes()) {
            if (__pdshRoleOf(el) !== wantRole) continue;
            if (!wantName) return el;
            const n = __pdshNameOf(el);
            if (substr ? n.toLowerCase().includes(wantName.toLowerCase()) : n === wantName) return el;
          }
        }
        return null;
      }
      if (t.startsWith('loc=href:')) {
        const sub = t.slice(9).toLowerCase();
        for (const el of __pdshAllNodes()) {
          if ((el.tagName || '').toLowerCase() === 'a') {
            const href = String(el.href || el.getAttribute('href') || '').toLowerCase();
            if (href.includes(sub)) return el;
          }
        }
        return null;
      }
      if (t.startsWith('xpath=')) {
        try {
          const res = document.evaluate(t.slice(6), document, null, XPathResult.FIRST_ORDERED_NODE_TYPE, null);
          return res.singleNodeValue;
        } catch (_) { return null; }
      }
      const css = t.startsWith('loc=css:') ? t.slice(8) : (t.startsWith('css=') ? t.slice(4) : t);
      try { return __pdshQueryCSS(css); } catch (_) { return null; }
    };
    """.trimIndent()

    public fun snapshot(scope: String, maxTextChars: Int, maxElements: Int): String {
        val scopeJson = JsonString(scope).toJsonString()
        return """
        (() => {
          $resolverHelper
          const scope = $scopeJson;
          const maxText = $maxTextChars;
          const maxEls = $maxElements;
          const vh = window.innerHeight || document.documentElement.clientHeight || 800;
          const vw = window.innerWidth || document.documentElement.clientWidth || 400;
          const visible = (el) => {
            if (!el || el.nodeType !== 1) return false;
            const style = window.getComputedStyle(el);
            if (!style || style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity || '1') === 0) return false;
            const rect = el.getBoundingClientRect();
            if (rect.width <= 1 || rect.height <= 1) return false;
            if (scope === 'viewport') {
              if (rect.bottom < -20 || rect.top > vh + 20 || rect.right < -20 || rect.left > vw + 20) return false;
            }
            return true;
          };
          const interactive = new Set(['a', 'button', 'input', 'textarea', 'select']);
          const interactiveRoles = new Set(['button', 'link', 'textbox', 'tab', 'menuitem', 'checkbox', 'radio', 'switch', 'combobox']);
          const elements = [];
          let idx = 0;
          for (const el of __pdshAllNodes()) {
            if (elements.length >= maxEls) break;
            const tag = (el.tagName || '').toLowerCase();
            const role = __pdshRoleOf(el);
            const isInteractive = (tag === 'a' && el.hasAttribute('href')) ||
              (interactive.has(tag) && tag !== 'a') ||
              interactiveRoles.has(role) ||
              el.isContentEditable;
            if (!isInteractive || !visible(el)) continue;
            idx += 1;
            const ref = '@' + idx;
            el.setAttribute('data-pdsh-ref', ref);
            const type = tag === 'input' ? __pdshNorm(el.getAttribute('type') || 'text').slice(0, 32) : '';
            const name = __pdshNameOf(el);
            const placeholder = __pdshNorm(el.getAttribute('placeholder') || '').slice(0, 120);
            const isPassword = tag === 'input' && type.toLowerCase() === 'password';
            const value = isPassword ? (el.value ? '••••••' : '') : __pdshNorm(typeof el.value === 'string' ? el.value : '').slice(0, 120);
            const href = tag === 'a' ? __pdshNorm(el.href || el.getAttribute('href') || '').slice(0, 240) : '';
            const disabled = Boolean(el.disabled || el.getAttribute('aria-disabled') === 'true');
            const checked = (tag === 'input' && (type === 'checkbox' || type === 'radio')) ? Boolean(el.checked) : null;
            const entry = { ref, tag, role, type, name, value, placeholder, href, disabled };
            if (checked !== null) entry.checked = checked;
            elements.push(entry);
          }
          const scroller = document.scrollingElement || document.documentElement || document.body;
          const moreBelow = Boolean(scroller && (scroller.scrollTop + vh + 24 < scroller.scrollHeight));
          const rawText = document.body ? (document.body.innerText || document.body.textContent || '') : '';
          const text = rawText.replace(/[ \t]+/g, ' ').replace(/\n{3,}/g, '\n\n').trim().slice(0, maxText);
          return JSON.stringify({
            url: String(location.href || ''),
            title: String(document.title || ''),
            scope,
            moreBelow,
            elements,
            text
          });
        })()
        """.trimIndent()
    }

    public fun click(target: String): String {
        val targetJson = JsonString(target).toJsonString()
        return """
        (() => {
          $resolverHelper
          const el = __pdshResolve($targetJson);
          if (!el) return JSON.stringify({ ok: false, error: '未找到目标元素（请先调用 browser_snapshot 刷新 @ref）。' });
          try { el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' }); } catch (_) {}
          try { el.focus(); } catch (_) {}
          el.click();
          const name = __pdshNameOf(el);
          return JSON.stringify({ ok: true, detail: '已点击 ' + $targetJson + (name ? ' (' + name + ')' : '') });
        })()
        """.trimIndent()
    }

    public fun fill(target: String?, text: String, clear: Boolean, submit: Boolean): String {
        val targetJson = JsonString(target.orEmpty()).toJsonString()
        val textJson = JsonString(text).toJsonString()
        val pwdCodeJson = JsonString(PASSWORD_BLOCKED_ERROR_CODE).toJsonString()
        val pwdMsgJson = JsonString(PASSWORD_BLOCKED_MESSAGE).toJsonString()
        return """
        (() => {
          $resolverHelper
          let el = $targetJson ? __pdshResolve($targetJson) : document.activeElement;
          if (el && !(el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.isContentEditable)) {
            const inner = el.querySelector && el.querySelector('input, textarea, [contenteditable="true"]');
            if (inner) el = inner;
          }
          if (!el || el === document.body) return JSON.stringify({ ok: false, error: '未找到可输入元素。' });
          const tag = (el.tagName || '').toLowerCase();
          const inputType = tag === 'input'
            ? String((el.getAttribute && el.getAttribute('type')) || el.type || 'text').trim().toLowerCase()
            : '';
          if (tag === 'input' && inputType === 'password') {
            return JSON.stringify({ ok: false, code: $pwdCodeJson, error: $pwdMsgJson });
          }
          try { el.scrollIntoView({ behavior: 'instant', block: 'center' }); } catch (_) {}
          el.focus();
          const text = $textJson;
          const clear = ${if (clear) "true" else "false"};
          const submit = ${if (submit) "true" else "false"};
          if (tag === 'input' || tag === 'textarea') {
            const proto = tag === 'textarea' ? window.HTMLTextAreaElement.prototype : window.HTMLInputElement.prototype;
            const setter = Object.getOwnPropertyDescriptor(proto, 'value')?.set;
            const nextVal = clear ? text : (String(el.value || '') + text);
            if (setter) setter.call(el, nextVal); else el.value = nextVal;
            el.dispatchEvent(new Event('input', { bubbles: true }));
            el.dispatchEvent(new Event('change', { bubbles: true }));
          } else if (el.isContentEditable) {
            el.textContent = clear ? text : ((el.textContent || '') + text);
            el.dispatchEvent(new Event('input', { bubbles: true }));
          } else {
            return JSON.stringify({ ok: false, error: '目标元素不可输入：' + tag });
          }
          if (submit) {
            const opts = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true };
            el.dispatchEvent(new KeyboardEvent('keydown', opts));
            el.dispatchEvent(new KeyboardEvent('keypress', opts));
            el.dispatchEvent(new KeyboardEvent('keyup', opts));
            if (el.form) {
              if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
              else el.form.submit();
            }
          }
          return JSON.stringify({ ok: true, detail: '已填充 ' + text.length + ' 个字符' + (submit ? '并提交' : '') });
        })()
        """.trimIndent()
    }

    public fun press(key: String, target: String?): String {
        val keyJson = JsonString(key).toJsonString()
        val targetJson = JsonString(target.orEmpty()).toJsonString()
        return """
        (() => {
          $resolverHelper
          const el = ($targetJson ? __pdshResolve($targetJson) : document.activeElement) || document.body;
          if (!el) return JSON.stringify({ ok: false, error: '未找到目标元素。' });
          try { el.focus(); } catch (_) {}
          const key = $keyJson;
          const codeMap = { Enter: 13, Escape: 27, Tab: 9, Backspace: 8, ArrowUp: 38, ArrowDown: 40, ArrowLeft: 37, ArrowRight: 39, Space: 32 };
          const keyCode = codeMap[key] || (key.length === 1 ? key.charCodeAt(0) : 0);
          const opts = { key, code: key, keyCode, which: keyCode, bubbles: true, cancelable: true };
          el.dispatchEvent(new KeyboardEvent('keydown', opts));
          el.dispatchEvent(new KeyboardEvent('keypress', opts));
          el.dispatchEvent(new KeyboardEvent('keyup', opts));
          if (key === 'Enter' && el.form) {
            if (typeof el.form.requestSubmit === 'function') el.form.requestSubmit();
            else el.form.submit();
          }
          return JSON.stringify({ ok: true, detail: '已按键 ' + key });
        })()
        """.trimIndent()
    }

    public fun selectOption(target: String, value: String?, label: String?, index: Int?): String {
        val targetJson = JsonString(target).toJsonString()
        val valueJson = value?.let { JsonString(it).toJsonString() } ?: "null"
        val labelJson = label?.let { JsonString(it).toJsonString() } ?: "null"
        val indexJson = index?.toString() ?: "null"
        return """
        (() => {
          $resolverHelper
          const el = __pdshResolve($targetJson);
          if (!el || (el.tagName || '').toLowerCase() !== 'select') {
            return JSON.stringify({ ok: false, error: '目标不是 <select> 下拉框。' });
          }
          const wantVal = $valueJson;
          const wantLabel = $labelJson;
          const wantIdx = $indexJson;
          const opts = Array.from(el.options || []);
          let chosen = null;
          if (wantIdx !== null && wantIdx >= 0 && wantIdx < opts.length) chosen = opts[wantIdx];
          else if (wantVal !== null) chosen = opts.find((o) => o.value === wantVal);
          else if (wantLabel !== null) chosen = opts.find((o) => __pdshNorm(o.textContent) === __pdshNorm(wantLabel));
          if (!chosen) return JSON.stringify({ ok: false, error: '未找到匹配的下拉选项。' });
          el.value = chosen.value;
          chosen.selected = true;
          el.dispatchEvent(new Event('input', { bubbles: true }));
          el.dispatchEvent(new Event('change', { bubbles: true }));
          return JSON.stringify({ ok: true, detail: '已选择 ' + __pdshNorm(chosen.textContent || chosen.value) });
        })()
        """.trimIndent()
    }

    public fun scroll(direction: String, amount: Int, selector: String?): String {
        val dirJson = JsonString(direction).toJsonString()
        val selJson = JsonString(selector.orEmpty()).toJsonString()
        return """
        (() => {
          $resolverHelper
          const dir = $dirJson;
          const amount = $amount;
          const sel = $selJson;
          const target = sel ? __pdshResolve(sel) : null;
          if (sel && !target) return JSON.stringify({ ok: false, error: '未找到滚动容器：' + sel });
          const el = target || document.scrollingElement || document.documentElement || document.body;
          if (dir === 'top') el.scrollTop = 0;
          else if (dir === 'bottom') el.scrollTop = el.scrollHeight;
          else if (dir === 'up') el.scrollTop = Math.max(0, el.scrollTop - amount);
          else el.scrollTop = Math.min(el.scrollHeight, el.scrollTop + amount);
          return JSON.stringify({ ok: true, detail: 'scrollTop=' + Math.round(el.scrollTop) + '/' + Math.round(el.scrollHeight) });
        })()
        """.trimIndent()
    }

    public fun waitCheck(selector: String?, urlContains: String?, expression: String?): String {
        val selJson = JsonString(selector.orEmpty()).toJsonString()
        val urlJson = JsonString(urlContains.orEmpty()).toJsonString()
        val exprJson = JsonString(expression.orEmpty()).toJsonString()
        return """
        (() => {
          $resolverHelper
          const sel = $selJson;
          const urlSub = $urlJson;
          const expr = $exprJson;
          if (urlSub && !String(location.href || '').includes(urlSub)) return JSON.stringify({ ready: false });
          if (sel) {
            const el = __pdshResolve(sel);
            if (!el) return JSON.stringify({ ready: false });
            const rect = el.getBoundingClientRect();
            if (rect.width <= 0 && rect.height <= 0) return JSON.stringify({ ready: false });
          }
          if (expr) {
            try {
              const v = (0, eval)(expr);
              const ok = typeof v === 'function' ? Boolean(v()) : Boolean(v);
              if (!ok) return JSON.stringify({ ready: false });
            } catch (_) {
              return JSON.stringify({ ready: false });
            }
          }
          return JSON.stringify({ ready: true, url: String(location.href || ''), title: String(document.title || '') });
        })()
        """.trimIndent()
    }

    /**
     * Kicks off an in-page `window.fetch` storing the result in a one-shot slot
     * (`window.__pdshFetchSlots[slotId]`) polled by the host (no `@JavascriptInterface` needed!).
     */
    public fun startPageFetch(slotId: String, url: String, method: String, headers: Map<String, String>, body: String?, timeoutMs: Int): String {
        val slotJson = JsonString(slotId).toJsonString()
        val urlJson = JsonString(url).toJsonString()
        val methodJson = JsonString(method).toJsonString()
        val headersJson = JsonObject(headers.mapValues { JsonString(it.value) }).toJsonString()
        val bodyJson = body?.let { JsonString(it).toJsonString() } ?: "undefined"
        return """
        (() => {
          window.__pdshFetchSlots = window.__pdshFetchSlots || {};
          const slot = $slotJson;
          window.__pdshFetchSlots[slot] = { done: false };
          const controller = new AbortController();
          const timer = setTimeout(() => controller.abort(), $timeoutMs);
          (async () => {
            try {
              const init = { method: $methodJson, headers: $headersJson, credentials: 'include', signal: controller.signal };
              const bodyVal = $bodyJson;
              if (bodyVal !== undefined && init.method !== 'GET' && init.method !== 'HEAD') init.body = bodyVal;
              const res = await window.fetch($urlJson, init);
              const text = await res.text();
              const hdrs = {};
              res.headers.forEach((v, k) => { hdrs[k] = v; });
              window.__pdshFetchSlots[slot] = {
                done: true,
                payload: {
                  ok: res.ok,
                  status: res.status,
                  statusText: String(res.statusText || ''),
                  url: String(res.url || ''),
                  headers: hdrs,
                  body: text.slice(0, 32000)
                }
              };
            } catch (err) {
              window.__pdshFetchSlots[slot] = { done: true, error: String(err && err.message ? err.message : err) };
            } finally {
              clearTimeout(timer);
            }
          })();
          return 'started';
        })()
        """.trimIndent()
    }

    public fun pollPageFetch(slotId: String): String {
        val slotJson = JsonString(slotId).toJsonString()
        return """
        (() => {
          const slots = window.__pdshFetchSlots || {};
          const entry = slots[$slotJson];
          if (!entry || !entry.done) return JSON.stringify({ done: false });
          delete slots[$slotJson];
          return JSON.stringify(entry);
        })()
        """.trimIndent()
    }

    public fun evaluate(expression: String): String {
        val exprJson = JsonString(expression).toJsonString()
        return """
        (() => {
          try {
            let raw = (0, eval)($exprJson);
            if (typeof raw === 'function') raw = raw();
            if (raw === undefined) return JSON.stringify({ ok: true, value: 'undefined' });
            if (typeof raw === 'string') return JSON.stringify({ ok: true, value: raw.slice(0, 32000) });
            const serialized = JSON.stringify(raw);
            return JSON.stringify({ ok: true, value: (serialized === undefined ? String(raw) : serialized).slice(0, 32000) });
          } catch (err) {
            return JSON.stringify({ ok: false, error: String(err && err.message ? err.message : err) });
          }
        })()
        """.trimIndent()
    }
}

// MARK: - Tool Catalog & Instructions

public object BrowserToolCatalog {
    public const val INSTRUCTIONS: String =
        "Built-in browser tools (`browser_*`) drive a persistent, hidden native WebView with shared cookies and tabs (modelled after ego-lite). " +
            "Workflow: use `browser_navigate`, inspect with `browser_snapshot` (default `scope: \"viewport\"`, or `full_page` when `moreBelow` is true), " +
            "act with `browser_click` / `browser_fill` / `browser_press` / `browser_select_option` using snapshot refs (`@1`, `@2`) or semantic targets " +
            "(`text=...`, `loc=role:button[name='...']`, `loc=href:...`, `xpath=...`, or CSS), and wait for transitions with `browser_wait_for`. " +
            "Use `browser_fetch` to call APIs in-page with the logged-in cookies, and `browser_screenshot` only when visual confirmation is needed. " +
            "`browser_fill` refuses `input[type=password]` fields; whenever a target site requires user login, password entry, 2FA, SMS verification, QR login, CAPTCHA/human verification, or manual confirmation, " +
            "DO NOT silently abandon the official page for an unverified mirror, DO NOT guess credentials, and DO NOT attempt to bypass CAPTCHAs: " +
            "prefer calling `browser_handoff` with a concise `reason` (and optional `url`) " +
            "to pop an interactive card letting the user open the built-in browser and sign in (cookies persist across turns), then continue seamlessly once it returns; " +
            "for a simple phone + SMS-code login with no CAPTCHA, you may also ask the user for their phone number and SMS code to fill via `browser_fill` (never ask for passwords or bank cards)."

    private fun prop(type: String, description: String): JsonObject = JsonObject(
        mapOf("type" to JsonString(type), "description" to JsonString(description)),
    )

    private fun tool(
        name: String,
        description: String,
        properties: Map<String, JsonValue> = emptyMap(),
        required: List<String> = emptyList(),
    ): JsonObject {
        val schema = LinkedHashMap<String, JsonValue>()
        schema["type"] = JsonString("object")
        schema["properties"] = JsonObject(properties)
        schema["additionalProperties"] = JsonBool(false)
        if (required.isNotEmpty()) {
            schema["required"] = JsonArray(required.map { JsonString(it) })
        }
        return JsonObject(
            mapOf(
                "name" to JsonString(name),
                "description" to JsonString(description),
                "inputSchema" to JsonObject(schema),
            ),
        )
    }

    public val toolDescriptors: List<JsonObject> = listOf(
        tool(
            "browser_navigate",
            "Open an http(s) URL in the built-in browser and wait for load.",
            mapOf(
                "url" to prop("string", "Target http:// or https:// URL (loopback and local file URLs are blocked)."),
                "tabId" to prop("string", "Optional target tab ID; defaults to active tab."),
                "timeoutMs" to prop("integer", "Load timeout in milliseconds (1000-60000, default 25000)."),
            ),
            required = listOf("url"),
        ),
        tool("browser_back", "Navigate back in the browser tab history.", mapOf("tabId" to prop("string", "Optional tab ID."))),
        tool("browser_forward", "Navigate forward in the browser tab history.", mapOf("tabId" to prop("string", "Optional tab ID."))),
        tool("browser_reload", "Reload the current page in the browser tab.", mapOf("tabId" to prop("string", "Optional tab ID."))),
        tool(
            "browser_snapshot",
            "Read current page URL, title, visible text, `moreBelow` flag, and interactive elements tagged with `@1`, `@2`, ... refs.",
            mapOf(
                "tabId" to prop("string", "Optional tab ID."),
                "scope" to prop("string", "viewport (default) or full_page."),
                "maxTextChars" to prop("integer", "Max text characters returned (default 8000, max 32000)."),
                "maxElements" to prop("integer", "Max interactive elements returned (default 80, max 200)."),
            ),
        ),
        tool(
            "browser_click",
            "Click a visible element by target (`@3`, `text=Sign in`, `loc=role:button[name='Sign in']`, `loc=href:...`, `xpath=...`, or CSS selector).",
            mapOf(
                "target" to prop("string", "Target selector or snapshot ref such as `@3`."),
                "ref" to prop("string", "Alias for target when passing a snapshot ref."),
                "selector" to prop("string", "Alias for target when passing a CSS selector."),
                "tabId" to prop("string", "Optional tab ID."),
            ),
        ),
        tool(
            "browser_fill",
            "Fill text into a non-password input, textarea, or contenteditable element (React/Vue compatible), optionally submitting. Refuses `input[type=password]` fields (call `browser_handoff` instead).",
            mapOf(
                "text" to prop("string", "Text to enter."),
                "target" to prop("string", "Target selector or `@ref`; omits to use currently focused element."),
                "ref" to prop("string", "Alias for target."),
                "selector" to prop("string", "Alias for target."),
                "clear" to prop("boolean", "Clear existing value before filling (default true)."),
                "submit" to prop("boolean", "Press Enter / submit form after filling (default false)."),
                "tabId" to prop("string", "Optional tab ID."),
            ),
            required = listOf("text"),
        ),
        tool(
            "browser_press",
            "Press a keyboard key (`Enter`, `Escape`, `Tab`, `ArrowDown`, `Backspace`, etc.) on the target or active element.",
            mapOf(
                "key" to prop("string", "Key name such as Enter, Escape, Tab, ArrowDown."),
                "target" to prop("string", "Optional target selector or `@ref` to focus first."),
                "ref" to prop("string", "Alias for target."),
                "selector" to prop("string", "Alias for target."),
                "tabId" to prop("string", "Optional tab ID."),
            ),
            required = listOf("key"),
        ),
        tool(
            "browser_select_option",
            "Select an option inside a `<select>` element by value, visible label, or zero-based index.",
            mapOf(
                "target" to prop("string", "Target `<select>` selector or `@ref`."),
                "ref" to prop("string", "Alias for target."),
                "selector" to prop("string", "Alias for target."),
                "value" to prop("string", "Option value attribute to select."),
                "label" to prop("string", "Option visible text to select."),
                "index" to prop("integer", "Zero-based option index to select."),
                "tabId" to prop("string", "Optional tab ID."),
            ),
        ),
        tool(
            "browser_scroll",
            "Scroll the page or a scrollable container.",
            mapOf(
                "direction" to prop("string", "Scroll direction: up, down, top, or bottom (default down)."),
                "amount" to prop("integer", "Pixels to scroll for up/down (default 600)."),
                "selector" to prop("string", "Optional target selector of scroll container."),
                "tabId" to prop("string", "Optional tab ID."),
            ),
        ),
        tool(
            "browser_wait_for",
            "Wait until a selector becomes visible, the URL contains a substring, or a JS expression evaluates truthy.",
            mapOf(
                "selector" to prop("string", "Optional target selector to wait for visibility."),
                "urlContains" to prop("string", "Optional substring expected in `location.href`."),
                "expression" to prop("string", "Optional JS expression/predicate expected to evaluate truthy."),
                "timeoutMs" to prop("integer", "Wait timeout in milliseconds (200-30000, default 10000)."),
                "tabId" to prop("string", "Optional tab ID."),
            ),
        ),
        tool(
            "browser_fetch",
            "Run `window.fetch()` inside the current page so logged-in cookies and relative URLs apply.",
            mapOf(
                "url" to prop("string", "Relative path (e.g. `/api/me`) or validated http(s) URL."),
                "method" to prop("string", "HTTP method (default GET)."),
                "headers" to prop("object", "Optional request headers object."),
                "body" to prop("string", "Optional request body string."),
                "timeoutMs" to prop("integer", "Request timeout in ms (1000-30000, default 15000)."),
                "tabId" to prop("string", "Optional tab ID."),
            ),
            required = listOf("url"),
        ),
        tool(
            "browser_eval",
            "Evaluate a JavaScript expression or arrow function in the current page and return its JSON-serialized result.",
            mapOf(
                "expression" to prop("string", "JavaScript expression or zero-arg function to evaluate."),
                "tabId" to prop("string", "Optional tab ID."),
            ),
            required = listOf("expression"),
        ),
        tool(
            "browser_screenshot",
            "Capture a visual screenshot of the current browser viewport as an MCP image.",
            mapOf("tabId" to prop("string", "Optional tab ID.")),
        ),
        tool("browser_tabs", "List all open tabs in the built-in browser."),
        tool(
            "browser_new_tab",
            "Create a new tab, optionally navigating to an http(s) URL.",
            mapOf(
                "url" to prop("string", "Optional initial http(s) URL (defaults to about:blank)."),
                "activate" to prop("boolean", "Switch to the new tab immediately (default true)."),
            ),
        ),
        tool(
            "browser_switch_tab",
            "Switch the active browser tab by `tabId`.",
            mapOf("tabId" to prop("string", "Tab ID from `browser_tabs`.")),
            required = listOf("tabId"),
        ),
        tool(
            "browser_close_tab",
            "Close a browser tab by `tabId`.",
            mapOf("tabId" to prop("string", "Tab ID to close.")),
            required = listOf("tabId"),
        ),
        tool(
            "browser_clear_data",
            "Clear cookies or all browsing data from the built-in browser.",
            mapOf("scope" to prop("string", "all or cookies (default all).")),
        ),
        tool(
            "browser_handoff",
            "Hand control to the user when manual action is required (login, 2FA, CAPTCHA, confirmation). Shows an interactive card in chat to open the built-in browser and waits until the user completes or cancels.",
            mapOf(
                "reason" to prop("string", "Clear short explanation shown on the card telling the user what to do."),
                "url" to prop("string", "Optional http(s) URL to open before presenting the card."),
                "tabId" to prop("string", "Optional target tab ID."),
                "timeoutSeconds" to prop("integer", "Max wait seconds (15-600, default 300)."),
            ),
            required = listOf("reason"),
        ),
    )

    public val toolNames: Set<String> = toolDescriptors.mapNotNull { (it["name"] as? JsonString)?.value }.toSet()
}
