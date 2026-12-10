// SPDX-License-Identifier: MIT
import Foundation
import PhoneDSHAgentCore

// MARK: - Driver Data Models & Protocol

public struct BrowserTabSummary: Equatable, Sendable {
    public let tabId: String
    public let url: String
    public let title: String
    public let active: Bool
    public let loading: Bool
    public let desktopMode: Bool

    public init(tabId: String, url: String, title: String, active: Bool, loading: Bool, desktopMode: Bool = false) {
        self.tabId = tabId
        self.url = url
        self.title = title
        self.active = active
        self.loading = loading
        self.desktopMode = desktopMode
    }

    public func toJSON() -> JSONValue {
        .object([
            "tabId": .string(tabId),
            "url": .string(url),
            "title": .string(title),
            "active": .bool(active),
            "loading": .bool(loading),
            "desktopMode": .bool(desktopMode),
        ])
    }
}

public struct BrowserElementInfo: Equatable, Sendable {
    public let ref: String
    public let tag: String
    public let role: String
    public let type: String
    public let name: String
    public let value: String
    public let placeholder: String
    public let href: String
    public let disabled: Bool
    public let checked: Bool?

    public init(ref: String, tag: String, role: String = "", type: String = "", name: String = "",
                value: String = "", placeholder: String = "", href: String = "",
                disabled: Bool = false, checked: Bool? = nil) {
        self.ref = ref
        self.tag = tag
        self.role = role
        self.type = type
        self.name = name
        self.value = value
        self.placeholder = placeholder
        self.href = href
        self.disabled = disabled
        self.checked = checked
    }

    public func toJSON() -> JSONValue {
        var obj: [String: JSONValue] = [
            "ref": .string(ref),
            "tag": .string(tag),
        ]
        if !role.isEmpty { obj["role"] = .string(role) }
        if !type.isEmpty { obj["type"] = .string(type) }
        if !name.isEmpty { obj["name"] = .string(name) }
        if !value.isEmpty { obj["value"] = .string(value) }
        if !placeholder.isEmpty { obj["placeholder"] = .string(placeholder) }
        if !href.isEmpty { obj["href"] = .string(href) }
        if disabled { obj["disabled"] = .bool(true) }
        if let checked { obj["checked"] = .bool(checked) }
        return .object(obj)
    }
}

public struct BrowserSnapshotResult: Equatable, Sendable {
    public let tabId: String
    public let url: String
    public let title: String
    public let loading: Bool
    public let desktopMode: Bool
    public let scope: String
    public let moreBelow: Bool
    public let elements: [BrowserElementInfo]
    public let text: String

    public init(tabId: String, url: String, title: String, loading: Bool, desktopMode: Bool,
                scope: String = "viewport", moreBelow: Bool = false,
                elements: [BrowserElementInfo], text: String) {
        self.tabId = tabId
        self.url = url
        self.title = title
        self.loading = loading
        self.desktopMode = desktopMode
        self.scope = scope
        self.moreBelow = moreBelow
        self.elements = elements
        self.text = text
    }

    public func toJSON() -> JSONValue {
        .object([
            "tabId": .string(tabId),
            "url": .string(url),
            "title": .string(title),
            "loading": .bool(loading),
            "desktopMode": .bool(desktopMode),
            "scope": .string(scope),
            "moreBelow": .bool(moreBelow),
            "elements": .array(elements.map { $0.toJSON() }),
            "text": .string(text),
        ])
    }
}

public struct BrowserActionResult: Equatable, Sendable {
    public let tabId: String
    public let url: String
    public let title: String
    public let detail: String

    public init(tabId: String, url: String, title: String, detail: String = "") {
        self.tabId = tabId
        self.url = url
        self.title = title
        self.detail = detail
    }

    public func toJSON() -> JSONValue {
        var obj: [String: JSONValue] = [
            "ok": .bool(true),
            "tabId": .string(tabId),
            "url": .string(url),
            "title": .string(title),
        ]
        if !detail.isEmpty { obj["detail"] = .string(detail) }
        return .object(obj)
    }
}

public struct BrowserFetchResult: Equatable, Sendable {
    public let ok: Bool
    public let status: Int
    public let statusText: String
    public let url: String
    public let headers: [String: String]
    public let body: String

    public init(ok: Bool, status: Int, statusText: String, url: String, headers: [String: String], body: String) {
        self.ok = ok
        self.status = status
        self.statusText = statusText
        self.url = url
        self.headers = headers
        self.body = body
    }

    public func toJSON() -> JSONValue {
        .object([
            "ok": .bool(ok),
            "status": .number(Double(status)),
            "statusText": .string(statusText),
            "url": .string(url),
            "headers": .object(headers.mapValues { .string($0) }),
            "body": .string(body),
        ])
    }
}

public struct BrowserScreenshotResult: Equatable, Sendable {
    public let tabId: String
    public let url: String
    public let title: String
    public let mimeType: String
    public let data: Data
    public let width: Int
    public let height: Int

    public init(tabId: String, url: String, title: String, mimeType: String, data: Data, width: Int, height: Int) {
        self.tabId = tabId
        self.url = url
        self.title = title
        self.mimeType = mimeType
        self.data = data
        self.width = width
        self.height = height
    }
}

public enum BrowserUserHandoffStatus: String, Equatable, Sendable {
    case completed
    case cancelled
    case timeout
}

public struct BrowserUserHandoffResult: Equatable, Sendable {
    public let status: BrowserUserHandoffStatus
    public let tabId: String
    public let url: String
    public let title: String

    public init(status: BrowserUserHandoffStatus, tabId: String, url: String, title: String) {
        self.status = status
        self.tabId = tabId
        self.url = url
        self.title = title
    }

    public func toJSON() -> JSONValue {
        .object([
            "status": .string(status.rawValue),
            "tabId": .string(tabId),
            "url": .string(url),
            "title": .string(title),
        ])
    }
}

public struct BrowserDriverError: Error, LocalizedError, Equatable, Sendable {
    public let code: String
    public let message: String

    public init(_ code: String, _ message: String) {
        self.code = code
        self.message = message
    }

    public var errorDescription: String? { message }
}

/// Platform implementation driving the hidden/visible native WebView browser environment.
public protocol BrowserDriving: AnyObject, Sendable {
    func navigate(url: URL, tabId: String?, timeoutMs: Int) async throws -> BrowserActionResult
    func goBack(tabId: String?) async throws -> BrowserActionResult
    func goForward(tabId: String?) async throws -> BrowserActionResult
    func reload(tabId: String?) async throws -> BrowserActionResult
    func snapshot(tabId: String?, scope: String, maxTextChars: Int, maxElements: Int) async throws -> BrowserSnapshotResult
    func click(target: String, tabId: String?) async throws -> BrowserActionResult
    func fill(target: String?, text: String, clear: Bool, submit: Bool, tabId: String?) async throws -> BrowserActionResult
    func press(key: String, target: String?, tabId: String?) async throws -> BrowserActionResult
    func selectOption(target: String, value: String?, label: String?, index: Int?, tabId: String?) async throws -> BrowserActionResult
    func scroll(direction: String, amount: Int, selector: String?, tabId: String?) async throws -> BrowserActionResult
    func waitFor(selector: String?, urlContains: String?, expression: String?, timeoutMs: Int, tabId: String?) async throws -> BrowserActionResult
    func fetch(url: String, method: String, headers: [String: String], body: String?, timeoutMs: Int, tabId: String?) async throws -> BrowserFetchResult
    func evaluate(expression: String, tabId: String?) async throws -> String
    func screenshot(tabId: String?) async throws -> BrowserScreenshotResult
    func listTabs() async throws -> [BrowserTabSummary]
    func newTab(url: URL?, activate: Bool) async throws -> BrowserTabSummary
    func switchTab(tabId: String) async throws -> BrowserTabSummary
    func closeTab(tabId: String) async throws -> [BrowserTabSummary]
    func clearData(scope: String) async throws -> String
    func handoffToUser(reason: String, url: URL?, tabId: String?, timeoutSeconds: Int) async throws -> BrowserUserHandoffResult
    func cancelPendingUserHandoff() async
}

// MARK: - Shared Ego-Lite-Inspired DOM Automation Scripts

/// Pure JS snippets injected into the isolated browser WebView by both iOS and Android hosts.
/// Supports ego-lite selector syntax: `@1` / `ref=1` / `e1`, `text=...`, `text="..."`,
/// `loc=role:button[name='Sign in']`, `loc=href:...`, `xpath=...`, `css=...`, and raw CSS
/// (traversing open shadow roots).
public enum BrowserAutomationScripts {
    public static let passwordBlockedErrorCode = "password_field_blocked"
    public static let passwordBlockedMessage =
        "安全限制：禁止通过 browser_fill 自动填写密码框（input[type=password]），请调用 browser_handoff 让用户在内置浏览器中自行输入密码。"

    private static let resolverHelper = """
    const __pdshNorm = (s) => String(s || '').replace(/\\s+/g, ' ').trim();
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
      const refMatch = t.match(/^(?:@|ref=|e)(\\d+)$/i);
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
        const m = spec.match(/^([a-zA-Z0-9_-]+)(?:\\[name([*]?)=['"](.+?)['"]\\])?$/);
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
    """

    public static func snapshot(scope: String, maxTextChars: Int, maxElements: Int) -> String {
        let scopeJSON = encodeJSString(scope)
        return """
        (() => {
          \(resolverHelper)
          const scope = \(scopeJSON);
          const maxText = \(maxTextChars);
          const maxEls = \(maxElements);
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
          const text = rawText.replace(/[ \\t]+/g, ' ').replace(/\\n{3,}/g, '\\n\\n').trim().slice(0, maxText);
          return JSON.stringify({
            url: String(location.href || ''),
            title: String(document.title || ''),
            scope,
            moreBelow,
            elements,
            text
          });
        })()
        """
    }

    public static func click(target: String) -> String {
        let targetJSON = encodeJSString(target)
        return """
        (() => {
          \(resolverHelper)
          const el = __pdshResolve(\(targetJSON));
          if (!el) return JSON.stringify({ ok: false, error: '未找到目标元素（请先调用 browser_snapshot 刷新 @ref）。' });
          try { el.scrollIntoView({ behavior: 'instant', block: 'center', inline: 'center' }); } catch (_) {}
          try { el.focus(); } catch (_) {}
          el.click();
          const name = __pdshNameOf(el);
          return JSON.stringify({ ok: true, detail: '已点击 ' + \(targetJSON) + (name ? ' (' + name + ')' : '') });
        })()
        """
    }

    public static func fill(target: String?, text: String, clear: Bool, submit: Bool) -> String {
        let targetJSON = encodeJSString(target ?? "")
        let textJSON = encodeJSString(text)
        let pwdCodeJSON = encodeJSString(passwordBlockedErrorCode)
        let pwdMsgJSON = encodeJSString(passwordBlockedMessage)
        return """
        (() => {
          \(resolverHelper)
          let el = \(targetJSON) ? __pdshResolve(\(targetJSON)) : document.activeElement;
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
            return JSON.stringify({ ok: false, code: \(pwdCodeJSON), error: \(pwdMsgJSON) });
          }
          try { el.scrollIntoView({ behavior: 'instant', block: 'center' }); } catch (_) {}
          el.focus();
          const text = \(textJSON);
          const clear = \(clear ? "true" : "false");
          const submit = \(submit ? "true" : "false");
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
        """
    }

    public static func press(key: String, target: String?) -> String {
        let keyJSON = encodeJSString(key)
        let targetJSON = encodeJSString(target ?? "")
        return """
        (() => {
          \(resolverHelper)
          const el = (\(targetJSON) ? __pdshResolve(\(targetJSON)) : document.activeElement) || document.body;
          if (!el) return JSON.stringify({ ok: false, error: '未找到目标元素。' });
          try { el.focus(); } catch (_) {}
          const key = \(keyJSON);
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
        """
    }

    public static func selectOption(target: String, value: String?, label: String?, index: Int?) -> String {
        let targetJSON = encodeJSString(target)
        let valueJSON = value.map(encodeJSString) ?? "null"
        let labelJSON = label.map(encodeJSString) ?? "null"
        let indexJSON = index.map(String.init) ?? "null"
        return """
        (() => {
          \(resolverHelper)
          const el = __pdshResolve(\(targetJSON));
          if (!el || (el.tagName || '').toLowerCase() !== 'select') {
            return JSON.stringify({ ok: false, error: '目标不是 <select> 下拉框。' });
          }
          const wantVal = \(valueJSON);
          const wantLabel = \(labelJSON);
          const wantIdx = \(indexJSON);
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
        """
    }

    public static func scroll(direction: String, amount: Int, selector: String?) -> String {
        let dirJSON = encodeJSString(direction)
        let selJSON = encodeJSString(selector ?? "")
        return """
        (() => {
          \(resolverHelper)
          const dir = \(dirJSON);
          const amount = \(amount);
          const sel = \(selJSON);
          const target = sel ? __pdshResolve(sel) : null;
          if (sel && !target) return JSON.stringify({ ok: false, error: '未找到滚动容器：' + sel });
          const el = target || document.scrollingElement || document.documentElement || document.body;
          if (dir === 'top') el.scrollTop = 0;
          else if (dir === 'bottom') el.scrollTop = el.scrollHeight;
          else if (dir === 'up') el.scrollTop = Math.max(0, el.scrollTop - amount);
          else el.scrollTop = Math.min(el.scrollHeight, el.scrollTop + amount);
          return JSON.stringify({ ok: true, detail: 'scrollTop=' + Math.round(el.scrollTop) + '/' + Math.round(el.scrollHeight) });
        })()
        """
    }

    public static func waitCheck(selector: String?, urlContains: String?, expression: String?) -> String {
        let selJSON = encodeJSString(selector ?? "")
        let urlJSON = encodeJSString(urlContains ?? "")
        let exprJSON = encodeJSString(expression ?? "")
        return """
        (() => {
          \(resolverHelper)
          const sel = \(selJSON);
          const urlSub = \(urlJSON);
          const expr = \(exprJSON);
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
        """
    }

    /// Async IIFE returning a Promise resolving to a JSON string (works with WKWebView `callAsyncJavaScript`
    /// and Android WebView promise bridge).
    public static func pageFetchAsyncBody(url: String, method: String, headers: [String: String], body: String?, timeoutMs: Int) -> String {
        let urlJSON = encodeJSString(url)
        let methodJSON = encodeJSString(method)
        let headersData = (try? JSONSerialization.data(withJSONObject: headers, options: [])) ?? Data("{}".utf8)
        let headersJSON = String(decoding: headersData, as: UTF8.self)
        let bodyJSON = body.map(encodeJSString) ?? "undefined"
        return """
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), \(timeoutMs));
        try {
          const init = { method: \(methodJSON), headers: \(headersJSON), credentials: 'include', signal: controller.signal };
          const bodyVal = \(bodyJSON);
          if (bodyVal !== undefined && init.method !== 'GET' && init.method !== 'HEAD') init.body = bodyVal;
          const res = await window.fetch(\(urlJSON), init);
          const text = await res.text();
          const hdrs = {};
          res.headers.forEach((v, k) => { hdrs[k] = v; });
          return JSON.stringify({
            ok: res.ok,
            status: res.status,
            statusText: String(res.statusText || ''),
            url: String(res.url || ''),
            headers: hdrs,
            body: text.slice(0, 32000)
          });
        } catch (err) {
          return JSON.stringify({ error: String(err && err.message ? err.message : err) });
        } finally {
          clearTimeout(timer);
        }
        """
    }

    public static func evaluate(expression: String) -> String {
        let exprJSON = encodeJSString(expression)
        return """
        (() => {
          try {
            let raw = (0, eval)(\(exprJSON));
            if (typeof raw === 'function') raw = raw();
            if (raw === undefined) return JSON.stringify({ ok: true, value: 'undefined' });
            if (typeof raw === 'string') return JSON.stringify({ ok: true, value: raw.slice(0, 32000) });
            const serialized = JSON.stringify(raw);
            return JSON.stringify({ ok: true, value: (serialized === undefined ? String(raw) : serialized).slice(0, 32000) });
          } catch (err) {
            return JSON.stringify({ ok: false, error: String(err && err.message ? err.message : err) });
          }
        })()
        """
    }

    public static func encodeJSString(_ value: String) -> String {
        guard let data = try? JSONSerialization.data(withJSONObject: [value], options: []),
              var str = String(data: data, encoding: .utf8),
              str.count >= 2 else {
            return "\"\""
        }
        str.removeFirst()
        str.removeLast()
        return str
    }
}

// MARK: - Tool Catalog & Instructions

public enum BrowserToolCatalog {
    public static let instructions = """
        Built-in browser tools (`browser_*`) drive a persistent, hidden native WebView with shared cookies and tabs (modelled after ego-lite). \
        Workflow: use `browser_navigate`, inspect with `browser_snapshot` (default `scope: "viewport"`, or `full_page` when `moreBelow` is true), \
        act with `browser_click` / `browser_fill` / `browser_press` / `browser_select_option` using snapshot refs (`@1`, `@2`) or semantic targets \
        (`text=...`, `loc=role:button[name='...']`, `loc=href:...`, `xpath=...`, or CSS), and wait for transitions with `browser_wait_for`. \
        Use `browser_fetch` to call APIs in-page with the logged-in cookies, and `browser_screenshot` only when visual confirmation is needed. \
        `browser_fill` refuses `input[type=password]` fields; whenever a target site requires user login, password entry, 2FA, SMS verification, QR login, CAPTCHA/human verification, or manual confirmation, \
        DO NOT silently abandon the official page for an unverified mirror, DO NOT guess credentials, and DO NOT attempt to bypass CAPTCHAs: \
        prefer calling `browser_handoff` with a concise `reason` (and optional `url`) to pop an interactive card letting the user open the built-in browser and sign in \
        (cookies persist across turns), then continue seamlessly once it returns; for a simple phone + SMS-code login with no CAPTCHA, you may also ask the user for their phone number and SMS code to fill via `browser_fill` (never ask for passwords or bank cards).
        """

    private static func prop(_ type: String, _ description: String) -> JSONValue {
        .object(["type": .string(type), "description": .string(description)])
    }

    private static func tool(_ name: String, _ description: String, _ properties: [String: JSONValue] = [:], required: [String] = []) -> JSONValue {
        var schema: [String: JSONValue] = [
            "type": .string("object"),
            "properties": .object(properties),
            "additionalProperties": .bool(false),
        ]
        if !required.isEmpty {
            schema["required"] = .array(required.map { .string($0) })
        }
        return .object([
            "name": .string(name),
            "description": .string(description),
            "inputSchema": .object(schema),
        ])
    }

    public static let toolDescriptors: [JSONValue] = [
        tool("browser_navigate", "Open an http(s) URL in the built-in browser and wait for load.", [
            "url": prop("string", "Target http:// or https:// URL (loopback and local file URLs are blocked)."),
            "tabId": prop("string", "Optional target tab ID; defaults to active tab."),
            "timeoutMs": prop("integer", "Load timeout in milliseconds (1000-60000, default 25000)."),
        ], required: ["url"]),
        tool("browser_back", "Navigate back in the browser tab history.", [
            "tabId": prop("string", "Optional tab ID."),
        ]),
        tool("browser_forward", "Navigate forward in the browser tab history.", [
            "tabId": prop("string", "Optional tab ID."),
        ]),
        tool("browser_reload", "Reload the current page in the browser tab.", [
            "tabId": prop("string", "Optional tab ID."),
        ]),
        tool("browser_snapshot", "Read current page URL, title, visible text, `moreBelow` flag, and interactive elements tagged with `@1`, `@2`, ... refs.", [
            "tabId": prop("string", "Optional tab ID."),
            "scope": prop("string", "viewport (default) or full_page."),
            "maxTextChars": prop("integer", "Max text characters returned (default 8000, max 32000)."),
            "maxElements": prop("integer", "Max interactive elements returned (default 80, max 200)."),
        ]),
        tool("browser_click", "Click a visible element by target (`@3`, `text=Sign in`, `loc=role:button[name='Sign in']`, `loc=href:...`, `xpath=...`, or CSS selector).", [
            "target": prop("string", "Target selector or snapshot ref such as `@3`."),
            "ref": prop("string", "Alias for target when passing a snapshot ref."),
            "selector": prop("string", "Alias for target when passing a CSS selector."),
            "tabId": prop("string", "Optional tab ID."),
        ]),
        tool("browser_fill", "Fill text into a non-password input, textarea, or contenteditable element (React/Vue compatible), optionally submitting. Refuses `input[type=password]` fields (call `browser_handoff` instead).", [
            "text": prop("string", "Text to enter."),
            "target": prop("string", "Target selector or `@ref`; omits to use currently focused element."),
            "ref": prop("string", "Alias for target."),
            "selector": prop("string", "Alias for target."),
            "clear": prop("boolean", "Clear existing value before filling (default true)."),
            "submit": prop("boolean", "Press Enter / submit form after filling (default false)."),
            "tabId": prop("string", "Optional tab ID."),
        ], required: ["text"]),
        tool("browser_press", "Press a keyboard key (`Enter`, `Escape`, `Tab`, `ArrowDown`, `Backspace`, etc.) on the target or active element.", [
            "key": prop("string", "Key name such as Enter, Escape, Tab, ArrowDown."),
            "target": prop("string", "Optional target selector or `@ref` to focus first."),
            "ref": prop("string", "Alias for target."),
            "selector": prop("string", "Alias for target."),
            "tabId": prop("string", "Optional tab ID."),
        ], required: ["key"]),
        tool("browser_select_option", "Select an option inside a `<select>` element by value, visible label, or zero-based index.", [
            "target": prop("string", "Target `<select>` selector or `@ref`."),
            "ref": prop("string", "Alias for target."),
            "selector": prop("string", "Alias for target."),
            "value": prop("string", "Option value attribute to select."),
            "label": prop("string", "Option visible text to select."),
            "index": prop("integer", "Zero-based option index to select."),
            "tabId": prop("string", "Optional tab ID."),
        ]),
        tool("browser_scroll", "Scroll the page or a scrollable container.", [
            "direction": prop("string", "Scroll direction: up, down, top, or bottom (default down)."),
            "amount": prop("integer", "Pixels to scroll for up/down (default 600)."),
            "selector": prop("string", "Optional target selector of scroll container."),
            "tabId": prop("string", "Optional tab ID."),
        ]),
        tool("browser_wait_for", "Wait until a selector becomes visible, the URL contains a substring, or a JS expression evaluates truthy.", [
            "selector": prop("string", "Optional target selector to wait for visibility."),
            "urlContains": prop("string", "Optional substring expected in `location.href`."),
            "expression": prop("string", "Optional JS expression/predicate expected to evaluate truthy."),
            "timeoutMs": prop("integer", "Wait timeout in milliseconds (200-30000, default 10000)."),
            "tabId": prop("string", "Optional tab ID."),
        ]),
        tool("browser_fetch", "Run `window.fetch()` inside the current page so logged-in cookies and relative URLs apply.", [
            "url": prop("string", "Relative path (e.g. `/api/me`) or validated http(s) URL."),
            "method": prop("string", "HTTP method (default GET)."),
            "headers": .object(["type": .string("object"), "description": .string("Optional request headers object.")]),
            "body": prop("string", "Optional request body string."),
            "timeoutMs": prop("integer", "Request timeout in ms (1000-30000, default 15000)."),
            "tabId": prop("string", "Optional tab ID."),
        ], required: ["url"]),
        tool("browser_eval", "Evaluate a JavaScript expression or arrow function in the current page and return its JSON-serialized result.", [
            "expression": prop("string", "JavaScript expression or zero-arg function to evaluate."),
            "tabId": prop("string", "Optional tab ID."),
        ], required: ["expression"]),
        tool("browser_screenshot", "Capture a visual screenshot of the current browser viewport as an MCP image.", [
            "tabId": prop("string", "Optional tab ID."),
        ]),
        tool("browser_tabs", "List all open tabs in the built-in browser."),
        tool("browser_new_tab", "Create a new tab, optionally navigating to an http(s) URL.", [
            "url": prop("string", "Optional initial http(s) URL (defaults to about:blank)."),
            "activate": prop("boolean", "Switch to the new tab immediately (default true)."),
        ]),
        tool("browser_switch_tab", "Switch the active browser tab by `tabId`.", [
            "tabId": prop("string", "Tab ID from `browser_tabs`."),
        ], required: ["tabId"]),
        tool("browser_close_tab", "Close a browser tab by `tabId`.", [
            "tabId": prop("string", "Tab ID to close."),
        ], required: ["tabId"]),
        tool("browser_clear_data", "Clear cookies or all browsing data from the built-in browser.", [
            "scope": prop("string", "all or cookies (default all)."),
        ]),
        tool("browser_handoff", "Hand control to the user when manual action is required (login, 2FA, CAPTCHA, confirmation). Shows an interactive card in chat to open the built-in browser and waits until the user completes or cancels.", [
            "reason": prop("string", "Clear short explanation shown on the card telling the user what to do."),
            "url": prop("string", "Optional http(s) URL to open before presenting the card."),
            "tabId": prop("string", "Optional target tab ID."),
            "timeoutSeconds": prop("integer", "Max wait seconds (15-600, default 300)."),
        ], required: ["reason"]),
    ]

    public static let toolNames: Set<String> = Set(toolDescriptors.compactMap { $0["name"]?.stringValue })
}
