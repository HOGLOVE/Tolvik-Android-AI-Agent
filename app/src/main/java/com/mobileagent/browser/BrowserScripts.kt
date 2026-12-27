package com.mobileagent.browser

/**
 * 内置浏览器手里的 6 段 JS（1.21.24）。
 *
 * 全部是 `(function(){ ... })()` 形式的立即执行表达式，返回值必须可被
 * `WebView.evaluateJavascript` 序列化：要么 `JSON.stringify({...})`，要么裸字符串。
 *
 * 约束：这些串最终会被拼进 `evaluateJavascript`，所以不能包含 Kotlin 的 `$`
 * 模板（原生串里 `$` 也不参与插值，但为避免与 `${'$'}` 混淆，统一不用 `$`）。
 */
internal object BrowserScripts {

    /**
     * 快照：给可见的可交互元素打 `data-tolvik-ref`，返回语义树。
     *
     * 为什么不用 `document.body.innerText`：模型要的是「能点什么」，纯文本里没有
     * 元素边界，也没法把「点第 3 个提交按钮」落成可执行动作。ref 用 DOM 顺序递增，
     * 同一页面内稳定；页面一跳转就重新编号（引擎侧在 onPageStarted 清表）。
     */
    val SNAPSHOT: String = """
        (function () {
          var out = [];
          var idx = 0;
          var max = 140;
          var sel = 'a,button,input,textarea,select,summary,[role=button],[role=link],[role=textbox],[role=checkbox],[role=radio],[role=switch],[role=tab],[role=menuitem],[role=searchbox],[onclick],[contenteditable=true]';
          var nodes = document.querySelectorAll(sel);
          function visible(el) {
            if (!el || !el.getBoundingClientRect) return false;
            var r = el.getBoundingClientRect();
            if (r.width <= 1 || r.height <= 1) return false;
            var st = window.getComputedStyle ? window.getComputedStyle(el) : null;
            if (st) {
              if (st.display === 'none' || st.visibility === 'hidden') return false;
              if (st.opacity === '0') return false;
            }
            return true;
          }
          function roleOf(el) {
            var explicit = el.getAttribute('role');
            if (explicit) return explicit;
            var tag = el.tagName.toLowerCase();
            if (tag === 'a') return 'link';
            if (tag === 'button') return 'button';
            if (tag === 'textarea') return 'textbox';
            if (tag === 'select') return 'select';
            if (tag === 'input') {
              var t = (el.getAttribute('type') || 'text').toLowerCase();
              if (t === 'checkbox' || t === 'radio') return t;
              if (t === 'submit' || t === 'button' || t === 'reset') return 'button';
              if (t === 'search') return 'searchbox';
              return 'textbox';
            }
            return tag;
          }
          function nameOf(el) {
            var v = el.getAttribute('aria-label') || el.getAttribute('placeholder') || el.getAttribute('title') || el.getAttribute('name') || '';
            if (!v) v = el.innerText || '';
            v = String(v).replace(/\s+/g, ' ').trim();
            if (!v && el.value !== undefined && el.value !== null) v = String(el.value);
            return v.slice(0, 120);
          }
          for (var i = 0; i < nodes.length && out.length < max; i++) {
            var el = nodes[i];
            if (!visible(el)) continue;
            idx++;
            var ref = 'e' + idx;
            try { el.setAttribute('data-tolvik-ref', ref); } catch (e) {}
            var item = { ref: ref, role: roleOf(el), name: nameOf(el), tag: el.tagName.toLowerCase() };
            if (el.value !== undefined && el.value !== null && String(el.value).length > 0) {
              item.value = String(el.value).slice(0, 120);
            }
            if (el.getAttribute('href')) item.href = String(el.getAttribute('href')).slice(0, 200);
            out.push(item);
          }
          return JSON.stringify({
            url: location.href,
            title: document.title || '',
            truncated: nodes.length > max,
            total: out.length,
            elements: out
          });
        })()
    """.trimIndent()

    /** 是否已经可以取快照：readyState 完成且 body 存在。 */
    val READY: String = """
        (function () {
          return JSON.stringify({
            ready: document.readyState === 'complete',
            body: !!document.body,
            url: location.href,
            title: document.title || ''
          });
        })()
    """.trimIndent()

    /**
     * 清空上轮 ref 标记。页面跳转/重载后由引擎调用，保证 ref 不跨页残留
     * （残留会导致模型拿着旧 ref 去点新页面的同名属性，点到错元素）。
     */
    val CLEAR_REFS: String = """
        (function () {
          var nodes = document.querySelectorAll('[data-tolvik-ref]');
          for (var i = 0; i < nodes.length; i++) {
            try { nodes[i].removeAttribute('data-tolvik-ref'); } catch (e) {}
          }
          return 'ok';
        })()
    """.trimIndent()

    /** 页面高度与滚动位置，给「页面很长，先滚动再取快照」这类判断用。 */
    val SCROLL: String = """
        (function () {
          var de = document.documentElement;
          return JSON.stringify({
            scrollY: Math.round(window.scrollY || (de ? de.scrollTop : 0)),
            height: de ? de.scrollHeight : 0,
            viewport: window.innerHeight || 0
          });
        })()
    """.trimIndent()

    // ---- 写操作脚本（1.21.25，供 browser_act 用） ----
    //
    // 与上面的只读脚本相比多了两条硬要求：
    // 1. 先判「点得到」再动手——视口外/尺寸 0/被别的元素压住，一律结构化返回，不盲点；
    // 2. 输入框走原生 value setter + input/change 事件，否则 React 受控组件读回值不会变。

    /** 把任意 Kotlin 字符串变成安全的 JS 字面量（含 `<`、U+2028/2029，避免脚本串被截断）。 */
    fun jsLiteral(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '<' -> append("\\u003c")
                '>' -> append("\\u003e")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> if (ch.code < 0x20) {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    /** 取元素的可读描述（给「点到了什么 / 被什么挡住」用）。 */
    private const val DESCRIBE_FN = """
        function __am_desc(el) {
          if (!el) return '';
          var tag = (el.tagName || '').toLowerCase();
          var id = el.id ? ('#' + el.id) : '';
          var txt = (el.innerText || el.value || el.getAttribute('aria-label') || el.title || '');
          txt = String(txt).replace(/\s+/g, ' ').trim().slice(0, 60);
          return tag + id + (txt ? ('(' + txt + ')') : '');
        }
    """

    /** 点按快照里的某个 ref。返回 JSON：ok/code/message/target/blocker/href/navigated。 */
    fun click(ref: String): String = """
        (function () {
          var ref = ${jsLiteral(ref)};
          $DESCRIBE_FN
          var el = document.querySelector('[data-tolvik-ref="' + String(ref).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"]');
          if (!el) {
            return JSON.stringify({ ok: false, code: 'not_found', message: '页面已变化，找不到 ref=' + ref + ' 的元素，请重新取快照' });
          }
          try { el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) { try { el.scrollIntoView(); } catch (e2) {} }
          var r = el.getBoundingClientRect();
          if (r.width <= 1 || r.height <= 1) {
            return JSON.stringify({ ok: false, code: 'not_visible', message: '元素不可见（尺寸为 0，可能被折叠）', target: __am_desc(el) });
          }
          var cx = r.left + r.width / 2;
          var cy = r.top + r.height / 2;
          var vw = window.innerWidth || 0;
          var vh = window.innerHeight || 0;
          if (cx < 0 || cy < 0 || cx > vw || cy > vh) {
            return JSON.stringify({
              ok: false, code: 'out_of_viewport', message: '元素滚动后仍在视口外',
              target: __am_desc(el), at: { x: Math.round(cx), y: Math.round(cy) }
            });
          }
          var hit = document.elementFromPoint(cx, cy);
          if (!hit || !(hit === el || el.contains(hit))) {
            return JSON.stringify({
              ok: false, code: 'obstructed', message: '点击位置被其他元素遮挡',
              target: __am_desc(el), blocker: __am_desc(hit),
              at: { x: Math.round(cx), y: Math.round(cy) }
            });
          }
          if (el.disabled === true || el.getAttribute('aria-disabled') === 'true') {
            return JSON.stringify({ ok: false, code: 'disabled', message: '元素处于禁用状态', target: __am_desc(el) });
          }
          var before = location.href;
          try { if (el.focus) el.focus(); } catch (e) {}
          try {
            if (typeof Touch === 'function') {
              var t = new Touch({ identifier: 1, target: el, clientX: cx, clientY: cy });
              el.dispatchEvent(new TouchEvent('touchstart', { bubbles: true, cancelable: true, touches: [t] }));
              el.dispatchEvent(new TouchEvent('touchend', { bubbles: true, cancelable: true, touches: [] }));
            }
          } catch (e) {}
          var types = ['pointerdown', 'mousedown', 'pointerup', 'mouseup'];
          for (var i = 0; i < types.length; i++) {
            try {
              var isPointer = types[i].indexOf('pointer') === 0 && typeof PointerEvent === 'function';
              var Ctor = isPointer ? PointerEvent : MouseEvent;
              el.dispatchEvent(new Ctor(types[i], { bubbles: true, cancelable: true, clientX: cx, clientY: cy, button: 0 }));
            } catch (e) {}
          }
          var clicked = true;
          try { el.click(); } catch (e) { clicked = false; }
          return JSON.stringify({
            ok: clicked, code: clicked ? 'clicked' : 'click_failed',
            message: clicked ? '已点击' : 'click() 调用失败',
            target: __am_desc(el), href: el.href || '', navigated: location.href !== before
          });
        })()
    """.trimIndent()

    /** 向 ref 对应的输入框写入文本，可选按 Enter 提交。 */
    fun typeText(ref: String, text: String, submit: Boolean): String = """
        (function () {
          var ref = ${jsLiteral(ref)};
          var text = ${jsLiteral(text)};
          var submit = ${if (submit) "true" else "false"};
          $DESCRIBE_FN
          var el = document.querySelector('[data-tolvik-ref="' + String(ref).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"]');
          if (!el) {
            return JSON.stringify({ ok: false, code: 'not_found', message: '页面已变化，找不到 ref=' + ref + ' 的元素，请重新取快照' });
          }
          var editable = el.isContentEditable === true ||
            el.tagName === 'INPUT' || el.tagName === 'TEXTAREA' || el.tagName === 'SELECT';
          if (!editable) {
            return JSON.stringify({ ok: false, code: 'not_editable', message: '该元素不是输入框', target: __am_desc(el) });
          }
          try { el.scrollIntoView({ block: 'center' }); } catch (e) {}
          var r = el.getBoundingClientRect();
          var cx = r.left + r.width / 2;
          var cy = r.top + r.height / 2;
          var hit = document.elementFromPoint(cx, cy);
          if (hit && !(hit === el || el.contains(hit))) {
            return JSON.stringify({
              ok: false, code: 'obstructed', message: '输入框被其他元素遮挡',
              target: __am_desc(el), blocker: __am_desc(hit)
            });
          }
          try { el.focus(); } catch (e) {}
          var applied = false;
          try {
            if (el.isContentEditable === true) {
              el.textContent = text;
              applied = true;
              el.dispatchEvent(new InputEvent('input', { bubbles: true, data: text }));
            } else {
              var proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype
                : (el.tagName === 'SELECT' ? HTMLSelectElement.prototype : HTMLInputElement.prototype);
              var desc = Object.getOwnPropertyDescriptor(proto, 'value');
              if (desc && desc.set) desc.set.call(el, text); else el.value = text;
              applied = true;
              el.dispatchEvent(new Event('input', { bubbles: true }));
              el.dispatchEvent(new Event('change', { bubbles: true }));
            }
          } catch (e) { applied = false; }
          var actual = el.value !== undefined && el.value !== null ? String(el.value) : String(el.textContent || '');
          var valueOk = actual === text;
          var submitted = false;
          if (submit && applied) {
            var keys = ['keydown', 'keypress', 'keyup'];
            for (var i = 0; i < keys.length; i++) {
              try {
                el.dispatchEvent(new KeyboardEvent(keys[i], {
                  bubbles: true, cancelable: true, key: 'Enter', code: 'Enter', keyCode: 13, which: 13
                }));
              } catch (e) {}
            }
            var form = el.form || (el.closest ? el.closest('form') : null);
            if (form) {
              try {
                if (form.requestSubmit) form.requestSubmit(); else form.submit();
                submitted = true;
              } catch (e) {}
            }
          }
          return JSON.stringify({
            ok: applied && valueOk,
            code: applied ? (valueOk ? 'typed' : 'value_mismatch') : 'type_failed',
            message: applied
              ? (valueOk ? '已输入' : '写入后读回不一致（可能被站点脚本改写）')
              : '写入失败（元素可能只读）',
            target: __am_desc(el), value: actual.slice(0, 120),
            submitted: submitted, valueMatches: valueOk
          });
        })()
    """.trimIndent()

    /** 滚动页面：direction=down/up/top/bottom，pixels>0 时优先用它当步长。 */
    fun scrollPage(direction: String, pixels: Int): String = """
        (function () {
          var dir = ${jsLiteral(direction)};
          var px = $pixels;
          var viewport = window.innerHeight || 0;
          var step = px > 0 ? px : Math.max(200, Math.round(viewport * 0.85));
          var de = document.documentElement;
          var scroller = document.scrollingElement || de;
          var before = Math.round(window.scrollY || (scroller ? scroller.scrollTop : 0));
          var dy = 0;
          if (dir === 'down') dy = step;
          else if (dir === 'up') dy = -step;
          else if (dir === 'top') dy = -10000000;
          else if (dir === 'bottom') dy = 10000000;
          window.scrollBy(0, dy);
          var after = Math.round(window.scrollY || (scroller ? scroller.scrollTop : 0));
          if (after === before && dy !== 0) {
            var best = null;
            var nodes = document.querySelectorAll('*');
            for (var i = 0; i < nodes.length; i++) {
              var n = nodes[i];
              if (n.scrollHeight > n.clientHeight + 20 && n.clientHeight > 160) {
                if (!best || n.clientHeight > best.clientHeight) best = n;
              }
            }
            if (best) {
              before = Math.round(best.scrollTop);
              best.scrollTop = best.scrollTop + dy;
              after = Math.round(best.scrollTop);
            }
          }
          return JSON.stringify({
            ok: after !== before,
            code: after !== before ? 'scrolled' : 'no_scroll',
            message: after !== before ? '已滚动' : '页面没有可滚动内容（或已到边界）',
            before: before, after: after,
            scrollHeight: scroller ? Math.round(scroller.scrollHeight) : 0,
            viewport: Math.round(viewport)
          });
        })()
    """.trimIndent()

    // ---- P3 表单与键盘（1.21.27）----

    /**
     * 批量填表（1.21.27）。
     *
     * 不能只写 `el.value = x`：React / Vue 的受控组件把值存在框架自己的状态里，
     * 直接赋值会被下一次渲染覆盖，且框架收不到变更。这里取原型上的 native setter
     * 再手发 input / change 事件，框架的 onChange 才会触发。
     */
    fun fill(fields: List<Pair<String, String>>): String {
        val array = fields.joinToString(prefix = "[", postfix = "]") { (ref, value) ->
            "{ref: ${jsLiteral(ref)}, value: ${jsLiteral(value)}}"
        }
        return """
        (function () {
          var fields = $array;
          var filled = [];
          var failed = [];
          $DESCRIBE_FN
          function nset(el, value) {
            var tag = (el.tagName || '').toUpperCase();
            if (el.isContentEditable === true) {
              try { el.focus(); } catch (e) {}
              el.textContent = value;
              try {
                el.dispatchEvent(new InputEvent('input', { bubbles: true, cancelable: false, data: value }));
              } catch (e) {
                el.dispatchEvent(new Event('input', { bubbles: true }));
              }
              return true;
            }
            var proto = tag === 'TEXTAREA' ? window.HTMLTextAreaElement.prototype
              : (tag === 'SELECT' ? window.HTMLSelectElement.prototype : window.HTMLInputElement.prototype);
            var desc = null;
            try { desc = Object.getOwnPropertyDescriptor(proto, 'value'); } catch (e) {}
            try { el.focus(); } catch (e) {}
            if (desc && desc.set) { desc.set.call(el, value); } else { el.value = value; }
            el.dispatchEvent(new Event('input', { bubbles: true }));
            el.dispatchEvent(new Event('change', { bubbles: true }));
            return true;
          }
          for (var i = 0; i < fields.length; i++) {
            var ref = String(fields[i].ref || '');
            var value = String(fields[i].value === null || fields[i].value === undefined ? '' : fields[i].value);
            var el = document.querySelector('[data-tolvik-ref="' + String(ref).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"]');
            if (!el) { failed.push({ ref: ref, code: 'not_found' }); continue; }
            var tag = (el.tagName || '').toUpperCase();
            if (tag !== 'INPUT' && tag !== 'TEXTAREA' && tag !== 'SELECT' && el.isContentEditable !== true) {
              failed.push({ ref: ref, code: 'not_editable', target: __am_desc(el) });
              continue;
            }
            if (el.disabled === true || el.readOnly === true) {
              failed.push({ ref: ref, code: 'disabled', target: __am_desc(el) });
              continue;
            }
            var r = el.getBoundingClientRect();
            if (r.width <= 0 || r.height <= 0) {
              failed.push({ ref: ref, code: 'not_visible', target: __am_desc(el) });
              continue;
            }
            try { el.scrollIntoView({ block: 'center' }); } catch (e) {}
            try { nset(el, value); } catch (e) {
              failed.push({ ref: ref, code: 'exception', message: String(e && e.message || e) });
              continue;
            }
            var actual = (el.value === undefined || el.value === null) ? String(el.textContent || '') : String(el.value);
            if (actual !== value && !(tag === 'SELECT')) {
              failed.push({ ref: ref, code: 'value_mismatch', value: actual.slice(0, 120) });
            } else {
              filled.push(ref);
            }
          }
          var total = filled.length + failed.length;
          return JSON.stringify({
            ok: failed.length === 0,
            code: failed.length === 0 ? 'filled' : (filled.length === 0 ? 'fill_failed' : 'partially_filled'),
            message: '已填 ' + filled.length + '/' + total + ' 个字段',
            filled: filled,
            failed: failed,
            value: String(total)
          });
        })()
        """.trimIndent()
    }

    /**
     * 派发按键（1.21.27）：只支持 Enter / Tab / Esc（Esc 归一为 Escape）。
     *
     * 合成 KeyboardEvent 不会触发浏览器默认行为，所以 Tab 由脚本自己找下一个可聚焦元素并聚焦；
     * Enter 只派发事件、不代提交表单——要提交请用 type(submit=true) 或 click 提交按钮。
     */
    fun pressKey(ref: String, key: String): String = """
        (function () {
          var ref = ${jsLiteral(ref)};
          var name = ${jsLiteral(key)};
          $DESCRIBE_FN
          var el = ref ? document.querySelector('[data-tolvik-ref="' + String(ref).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"]') : document.activeElement;
          if (!el) {
            return JSON.stringify({ ok: false, code: 'not_found', message: '页面已变化，找不到 ref=' + ref + ' 的元素，请重新取快照' });
          }
          if (name === 'Esc') { name = 'Escape'; }
          var keyCode = name === 'Enter' ? 13 : (name === 'Tab' ? 9 : (name === 'Escape' ? 27 : 0));
          if (keyCode === 0) {
            return JSON.stringify({ ok: false, code: 'bad_key', message: '不支持的按键：' + name + '（可用 Enter/Tab/Esc）' });
          }
          try { el.focus(); } catch (e) {}
          // KeyboardEvent.code 是物理键码字符串（"Enter" / "Tab" / "Escape"），不是数字；
          // keyCode / which 在现代浏览器里是只读派生值，必须 defineProperty 才能伪造。
          var codeName = name;
          function synth(type) {
            var ev = new KeyboardEvent(type, {
              key: name,
              code: codeName,
              bubbles: true, cancelable: true
            });
            try { Object.defineProperty(ev, 'keyCode', { get: function () { return keyCode; } }); } catch (e) {}
            try { Object.defineProperty(ev, 'which', { get: function () { return keyCode; } }); } catch (e) {}
            return ev;
          }
          el.dispatchEvent(synth('keydown'));
          el.dispatchEvent(synth('keypress'));
          el.dispatchEvent(synth('keyup'));
          if (name === 'Tab') {
            var nodes = document.querySelectorAll('a[href],button:not([disabled]),input:not([disabled]),textarea:not([disabled]),select:not([disabled]),[tabindex]:not([tabindex="-1"]),[contenteditable="true"]');
            var list = Array.prototype.slice.call(nodes);
            var idx = list.indexOf(el);
            var next = idx >= 0 ? list[idx + 1] : null;
            if (next) {
              try { next.focus(); } catch (e) {}
              return JSON.stringify({ ok: true, code: 'focused', message: '已按 Tab，焦点移到下一个元素', target: __am_desc(next) });
            }
            return JSON.stringify({ ok: true, code: 'pressed', message: '已按 Tab（后面没有可聚焦元素）', target: __am_desc(el) });
          }
          return JSON.stringify({ ok: true, code: 'pressed', message: '已按 ' + name, target: __am_desc(el) });
        })()
    """.trimIndent()

    /** 选中下拉项（1.21.27）：按 value 或可见文本精确匹配，退化到包含匹配，并手发 change。 */
    fun selectOption(ref: String, want: String): String = """
        (function () {
          var ref = ${jsLiteral(ref)};
          var want = ${jsLiteral(want)};
          $DESCRIBE_FN
          var el = document.querySelector('[data-tolvik-ref="' + String(ref).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"]');
          if (!el) {
            return JSON.stringify({ ok: false, code: 'not_found', message: '页面已变化，找不到 ref=' + ref + ' 的元素，请重新取快照' });
          }
          var sel = (el.tagName || '').toUpperCase() === 'SELECT' ? el : (el.closest ? el.closest('select') : null);
          if (!sel) {
            return JSON.stringify({ ok: false, code: 'not_select', message: 'ref=' + ref + ' 不是下拉框（select）', target: __am_desc(el) });
          }
          var opts = sel.options || [];
          var exact = -1;
          var fuzzy = -1;
          for (var i = 0; i < opts.length; i++) {
            var ov = String(opts[i].value === null || opts[i].value === undefined ? '' : opts[i].value);
            var ot = String(opts[i].text || '').trim();
            if (ov === want || ot === want) { exact = i; break; }
            if (fuzzy < 0 && (ot.indexOf(want) >= 0 || ov.indexOf(want) >= 0)) { fuzzy = i; }
          }
          var hit = exact >= 0 ? exact : fuzzy;
          if (hit < 0) {
            var sample = [];
            for (var j = 0; j < opts.length && j < 8; j++) {
              sample.push(String(opts[j].text || opts[j].value || '').trim());
            }
            return JSON.stringify({
              ok: false, code: 'option_not_found', target: __am_desc(el),
              message: '没有匹配「' + want + '」的选项，现有前 ' + sample.length + ' 项：' + sample.join(' / ')
            });
          }
          try { sel.focus(); } catch (e) {}
          sel.selectedIndex = hit;
          sel.dispatchEvent(new Event('input', { bubbles: true }));
          sel.dispatchEvent(new Event('change', { bubbles: true }));
          var picked = opts[hit];
          return JSON.stringify({
            ok: true,
            code: 'selected',
            message: '已选中「' + String(picked.text || '').trim() + '」',
            target: __am_desc(sel),
            value: String(picked.value === null || picked.value === undefined ? '' : picked.value)
          });
        })()
    """.trimIndent()

    /**
     * wait_for 的单次探测（1.21.27）。
     *
     * 引擎在调用方线程循环调用它，直到 ok=true 或超时；这里只做一次同步判定，不含等待。
     * 三个条件可同时给（任一命中即算出现），都为空时按「页面加载完成」算命中。
     */
    /**
     * 通用脚本（1.21.28，P5）：跑任意表达式/语句，把结果 JSON 化后截断。
     *
     * 返回值会被 toString 兜底，避免模型拿到 `[object Object]`；
     * 报错只回 message，不把整段栈抛给模型。
     */
    fun evalScript(code: String, maxChars: Int): String = """
        (function(){
          try {
            var v = eval(${jsLiteral(code)});
            var s;
            if (typeof v === 'string') s = v;
            else if (v === undefined) s = 'undefined';
            else { try { s = JSON.stringify(v); } catch (e) { s = String(v); } }
            if (s === undefined) s = 'undefined';
            return JSON.stringify({ ok: true, code: 'eval', target: 'script', value: String(s).slice(0, $maxChars) });
          } catch (e) {
            return JSON.stringify({ ok: false, code: 'eval_error', message: '脚本报错：' + (e && e.message ? e.message : String(e)) });
          }
        })()
    """.trimIndent()

    fun waitProbe(text: String, ref: String, selector: String): String = """
        (function () {
          var text = ${jsLiteral(text)};
          var ref = ${jsLiteral(ref)};
          var selector = ${jsLiteral(selector)};
          $DESCRIBE_FN
          if (!text && !ref && !selector) {
            var ready = document.readyState;
            var done = ready === 'complete' || ready === 'interactive';
            return JSON.stringify({
              ok: done, code: done ? 'ready' : 'waiting',
              message: '页面状态：' + ready, target: 'readyState'
            });
          }
          if (ref) {
            var byRef = document.querySelector('[data-tolvik-ref="' + String(ref).replace(/\\/g, '\\\\').replace(/"/g, '\\"') + '"]');
            if (byRef) {
              return JSON.stringify({ ok: true, code: 'matched', message: 'ref=' + ref + ' 已出现', target: __am_desc(byRef) });
            }
          }
          if (selector) {
            var bySel = null;
            try { bySel = document.querySelector(selector); } catch (e) {}
            if (bySel) {
              return JSON.stringify({ ok: true, code: 'matched', message: '选择器 ' + selector + ' 已命中', target: __am_desc(bySel) });
            }
          }
          if (text) {
            var body = (document.body && (document.body.innerText || document.body.textContent)) || '';
            if (body.indexOf(text) >= 0) {
              return JSON.stringify({ ok: true, code: 'matched', message: '页面已出现文本「' + text + '」', target: 'text' });
            }
          }
          return JSON.stringify({ ok: false, code: 'waiting', message: '还没出现，继续等' });
        })()
    """.trimIndent()
}
