package app.lxmusic.core.source

/**
 * 注入用户脚本的最小洛雪运行时。
 *
 * 设计约束（大纲 2.1.1）：`globalThis.lx` 只暴露 request / on / send 与事件常量，
 * 宿主能力全部通过闭包内的 `__lxHost` 调用，脚本拿不到任何宿主对象引用；
 * `__lxHost` 在 bootstrap 执行结束时被删除，脚本无法再取到。
 */
internal object LxBootstrap {

    /**
     * @param rawScript 交给脚本的 `lx.currentScriptInfo.rawScript`。
     *   社区脚本会从这里解析头部注解（如 `@wy_cookie`），传空串会导致 Cookie 配置永远读不到。
     */
    fun script(env: LxEnv, name: String, rawScript: String = ""): String = TEMPLATE
        .replace("__LX_ENV__", env.value)
        .replace("__LX_NAME__", name.replace("'", " "))
        .replace("__LX_RAWSCRIPT__", rawScript)

    private val TEMPLATE: String = """
(function () {
  'use strict';

  var handlers = {};
  var callbacks = {};
  var seq = 0;

  function toJson(v) {
    try { return JSON.stringify(v === undefined ? null : v); } catch (e) { return 'null'; }
  }

  // ---- base64（QuickJS 无 btoa/atob） ----
  var B64CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';

  function bytesToBase64(bytes) {
    var out = '';
    var i;
    for (i = 0; i + 2 < bytes.length; i += 3) {
      var n = (bytes[i] << 16) | (bytes[i + 1] << 8) | bytes[i + 2];
      out += B64CHARS[(n >> 18) & 63] + B64CHARS[(n >> 12) & 63] + B64CHARS[(n >> 6) & 63] + B64CHARS[n & 63];
    }
    if (i < bytes.length) {
      var rem = bytes.length - i;
      var n2 = (bytes[i] << 16) | (rem === 2 ? bytes[i + 1] << 8 : 0);
      out += B64CHARS[(n2 >> 18) & 63] + B64CHARS[(n2 >> 12) & 63];
      out += rem === 2 ? B64CHARS[(n2 >> 6) & 63] : '=';
      out += '=';
    }
    return out;
  }

  function base64ToBytes(text) {
    var clean = String(text).replace(/[^A-Za-z0-9+/=]/g, '');
    var pad = 0;
    if (clean.length > 0 && clean.charAt(clean.length - 1) === '=') pad++;
    if (clean.length > 1 && clean.charAt(clean.length - 2) === '=') pad++;
    var len = (clean.length / 4) * 3 - pad;
    var bytes = new Uint8Array(len < 0 ? 0 : len);
    var p = 0;
    for (var i = 0; i < clean.length; i += 4) {
      var c0 = B64CHARS.indexOf(clean.charAt(i));
      var c1 = B64CHARS.indexOf(clean.charAt(i + 1));
      var c2 = B64CHARS.indexOf(clean.charAt(i + 2));
      var c3 = B64CHARS.indexOf(clean.charAt(i + 3));
      if (c0 < 0 || c1 < 0) break;
      var n = (c0 << 18) | (c1 << 12) | ((c2 < 0 ? 0 : c2) << 6) | (c3 < 0 ? 0 : c3);
      if (p < bytes.length) bytes[p++] = (n >> 16) & 255;
      if (p < bytes.length) bytes[p++] = (n >> 8) & 255;
      if (p < bytes.length) bytes[p++] = n & 255;
    }
    return bytes;
  }

  function utf8Encode(str) {
    var s = String(str);
    var bytes = [];
    for (var i = 0; i < s.length; i++) {
      var c = s.charCodeAt(i);
      if (c < 0x80) {
        bytes.push(c);
      } else if (c < 0x800) {
        bytes.push(0xc0 | (c >> 6), 0x80 | (c & 0x3f));
      } else if (c >= 0xd800 && c <= 0xdbff && i + 1 < s.length) {
        var c2 = s.charCodeAt(i + 1);
        var cp = 0x10000 + ((c - 0xd800) << 10) + (c2 - 0xdc00);
        i++;
        bytes.push(0xf0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3f), 0x80 | ((cp >> 6) & 0x3f), 0x80 | (cp & 0x3f));
      } else {
        bytes.push(0xe0 | (c >> 12), 0x80 | ((c >> 6) & 0x3f), 0x80 | (c & 0x3f));
      }
    }
    return new Uint8Array(bytes);
  }

  function utf8Decode(bytes) {
    var out = '';
    for (var i = 0; i < bytes.length; ) {
      var b = bytes[i++];
      if (b < 0x80) {
        out += String.fromCharCode(b);
      } else if (b >= 0xc0 && b < 0xe0 && i < bytes.length) {
        out += String.fromCharCode(((b & 0x1f) << 6) | (bytes[i++] & 0x3f));
      } else if (b >= 0xe0 && b < 0xf0 && i + 1 < bytes.length) {
        out += String.fromCharCode(((b & 0x0f) << 12) | ((bytes[i++] & 0x3f) << 6) | (bytes[i++] & 0x3f));
      } else if (b >= 0xf0 && i + 2 < bytes.length) {
        var cp = ((b & 0x07) << 18) | ((bytes[i++] & 0x3f) << 12) | ((bytes[i++] & 0x3f) << 6) | (bytes[i++] & 0x3f);
        cp -= 0x10000;
        out += String.fromCharCode(0xd800 + (cp >> 10), 0xdc00 + (cp & 0x3ff));
      }
    }
    return out;
  }

  function toBytes(data) {
    if (data === null || data === undefined) return new Uint8Array(0);
    if (data instanceof Uint8Array) return data;
    if (typeof ArrayBuffer !== 'undefined' && data instanceof ArrayBuffer) return new Uint8Array(data);
    if (data && data.buffer instanceof ArrayBuffer) return new Uint8Array(data.buffer, data.byteOffset || 0, data.byteLength);
    return utf8Encode(String(data));
  }

  var utils = {
    crypto: {
      md5: function (input) {
        return __lxHost.crypto('md5', JSON.stringify({ input: String(input) }));
      },
      randomBytes: function (size) {
        var json = __lxHost.crypto('randomBytes', JSON.stringify({ size: parseInt(size, 10) || 0 }));
        return base64ToBytes(json);
      },
      aesEncrypt: function (buffer, mode, key, iv) {
        var payload = {
          data: bytesToBase64(toBytes(buffer)),
          mode: String(mode || 'aes-128-ecb'),
          key: bytesToBase64(toBytes(key)),
          iv: iv === null || iv === undefined ? '' : bytesToBase64(toBytes(iv))
        };
        return __lxHost.crypto('aesEncrypt', JSON.stringify(payload));
      },
      rsaEncrypt: function (buffer, key) {
        var payload = { data: bytesToBase64(toBytes(buffer)), key: String(key) };
        return __lxHost.crypto('rsaEncrypt', JSON.stringify(payload));
      }
    },
    buffer: {
      from: function (data, encoding) {
        if (typeof data === 'string' && String(encoding || '').toLowerCase() === 'base64') return base64ToBytes(data);
        if (typeof data === 'string' && String(encoding || '').toLowerCase() === 'hex') {
          var out = new Uint8Array(Math.floor(data.length / 2));
          for (var i = 0; i < out.length; i++) out[i] = parseInt(data.substr(i * 2, 2), 16);
          return out;
        }
        return toBytes(data);
      },
      bufToString: function (buf, format) {
        var bytes = toBytes(buf);
        var f = String(format || 'utf8').toLowerCase();
        if (f === 'base64') return bytesToBase64(bytes);
        if (f === 'hex') {
          var hex = '';
          for (var i = 0; i < bytes.length; i++) {
            var h = bytes[i].toString(16);
            hex += h.length === 1 ? '0' + h : h;
          }
          return hex;
        }
        return utf8Decode(bytes);
      }
    },
    zlib: {
      inflate: function (buf) {
        var out = __lxHost.crypto('inflate', '{"data":"' + bytesToBase64(toBytes(buf)) + '"}');
        return base64ToBytes(out);
      },
      deflate: function (buf) {
        var out = __lxHost.crypto('deflate', '{"data":"' + bytesToBase64(toBytes(buf)) + '"}');
        return base64ToBytes(out);
      }
    }
  };

  // ---- console（社区脚本普遍依赖，缺失会直接 ReferenceError） ----
  function joinArgs(args) {
    var parts = [];
    for (var i = 0; i < args.length; i++) {
      var a = args[i];
      if (typeof a === 'string') {
        parts.push(a);
      } else {
        try { parts.push(JSON.stringify(a)); } catch (e) { parts.push(String(a)); }
      }
    }
    return parts.join(' ');
  }

  var lxConsole = {
    log: function () { __lxHost.log('log', joinArgs(arguments)); },
    info: function () { __lxHost.log('info', joinArgs(arguments)); },
    warn: function () { __lxHost.log('warn', joinArgs(arguments)); },
    error: function () { __lxHost.log('error', joinArgs(arguments)); },
    debug: function () { __lxHost.log('debug', joinArgs(arguments)); },
    trace: function () { __lxHost.log('trace', joinArgs(arguments)); }
  };
  globalThis.console = lxConsole;

  // ---- Buffer（Node 风格，脚本用它做 base64/字符串互转） ----
  function makeBuffer(u8) {
    u8.toString = function (encoding) {
      var e = String(encoding || 'utf8').toLowerCase().replace('-', '');
      if (e === 'base64') return bytesToBase64(u8);
      if (e === 'hex') {
        var hex = '';
        for (var i = 0; i < u8.length; i++) {
          var h = u8[i].toString(16);
          hex += h.length === 1 ? '0' + h : h;
        }
        return hex;
      }
      return utf8Decode(u8);
    };
    return u8;
  }

  var LxBuffer = {
    from: function (data, encoding) {
      if (typeof data === 'string') {
        var e = String(encoding || 'utf8').toLowerCase();
        if (e === 'base64') return makeBuffer(base64ToBytes(data));
        if (e === 'hex') {
          var out = new Uint8Array(Math.floor(data.length / 2));
          for (var i = 0; i < out.length; i++) out[i] = parseInt(data.substr(i * 2, 2), 16);
          return makeBuffer(out);
        }
        return makeBuffer(utf8Encode(data));
      }
      return makeBuffer(toBytes(data));
    },
    isBuffer: function (obj) {
      return obj instanceof Uint8Array;
    },
    alloc: function (size) {
      return makeBuffer(new Uint8Array(parseInt(size, 10) || 0));
    },
    concat: function (list) {
      var total = 0;
      for (var i = 0; i < list.length; i++) total += list[i].length;
      var out = new Uint8Array(total);
      var offset = 0;
      for (var j = 0; j < list.length; j++) {
        out.set(list[j], offset);
        offset += list[j].length;
      }
      return makeBuffer(out);
    },
    byteLength: function (str) {
      return utf8Encode(String(str)).length;
    }
  };
  globalThis.Buffer = LxBuffer;

  // ---- 定时器（QuickJS 无内建 timers，由宿主按需排程） ----
  var timers = {};

  function addTimer(kind, fn, ms, extraArgs) {
    var id = 'tm' + (++seq);
    timers[id] = { kind: kind, fn: fn, args: extraArgs || [] };
    __lxHost.setTimer(kind, parseInt(ms, 10) || 0, id);
    return id;
  }

  globalThis.setTimeout = function (fn, ms) {
    return addTimer('timeout', fn, ms, Array.prototype.slice.call(arguments, 2));
  };
  globalThis.setInterval = function (fn, ms) {
    return addTimer('interval', fn, ms, Array.prototype.slice.call(arguments, 2));
  };
  globalThis.clearTimeout = function (id) {
    if (id) { delete timers[id]; __lxHost.clearTimer(String(id)); }
  };
  globalThis.clearInterval = globalThis.clearTimeout;

  globalThis.__lxFireTimer = function (id) {
    var t = timers[id];
    if (!t) return;
    if (t.kind === 'timeout') delete timers[id];
    try {
      if (typeof t.fn === 'function') t.fn.apply(null, t.args);
    } catch (e) {
      __lxHost.log('timer error: ' + e);
    }
  };

  var lx = {
    EVENT_NAMES: { request: 'request', inited: 'inited', updateAlert: 'updateAlert' },
    env: '__LX_ENV__',
    version: '2.0.0',
    currentScriptInfo: {
      name: '__LX_NAME__', description: '', version: '', author: '', homepage: '', rawScript: __LX_RAWSCRIPT__
    },
    request: function (url, options, callback) {
      if (typeof options === 'function') { callback = options; options = {}; }
      var id = 'cb' + (++seq);
      callbacks[id] = function (errText, body, statusCode, headersJson) {
        delete callbacks[id];
        if (typeof callback !== 'function') return;
        try {
          if (errText) {
            var err = new Error(errText);
            err.message = errText;
            callback(err, null, null);
          } else {
            var headers = {};
            try { headers = JSON.parse(headersJson || '{}'); } catch (e) {}
            callback(null, { statusCode: statusCode, body: body, headers: headers }, null);
          }
        } catch (e) {
          __lxHost.log('lx.request callback threw: ' + e);
        }
      };
      try {
        __lxHost.request(String(url), JSON.stringify(options || {}), id);
      } catch (e) {
        delete callbacks[id];
        if (typeof callback === 'function') callback(e, null, null);
      }
    },
    on: function (event, handler) {
      handlers[String(event)] = handler;
    },
    send: function (event, data) {
      try { __lxHost.send(String(event), toJson(data)); }
      catch (e) { __lxHost.log('lx.send threw: ' + e); }
    },
    utils: utils
  };

  // 宿主回调入口（脚本可见，但不提供宿主对象引用）
  globalThis.__lxResolveCallback = function (id, errText, body, statusCode, headersJson) {
    var cb = callbacks[id];
    if (typeof cb === 'function') cb(errText, body, statusCode, headersJson);
  };

  // 返回 Promise<string>，宿主 await 后拿到响应 JSON；同时兼容脚本自行 lx.send('response')
  globalThis.__lxDispatch = function (payloadJson) {
    var payload;
    try { payload = JSON.parse(payloadJson); } catch (e) {
      return Promise.resolve(JSON.stringify({ error: { code: 400, message: 'bad payload' } }));
    }
    var handler = handlers['request'];
    if (typeof handler !== 'function') {
      return Promise.resolve(JSON.stringify({
        source: payload.source, action: payload.action,
        error: { code: 404, message: '脚本未注册 request 处理器' }
      }));
    }
    return Promise.resolve()
      .then(function () { return handler(payload); })
      .then(function (res) {
        var text = (res && typeof res === 'object') ? JSON.stringify(res) : JSON.stringify({
          source: payload.source, action: payload.action,
          error: { code: 500, message: '脚本未返回结果' }
        });
        __lxHost.send('response', text);
        return text;
      })
      .catch(function (e) {
        var text = JSON.stringify({
          source: payload.source, action: payload.action,
          error: { code: 500, message: String((e && e.message) || e) }
        });
        __lxHost.send('response', text);
        return text;
      });
  };

  Object.defineProperty(globalThis, 'lx', { value: lx, writable: false, enumerable: true, configurable: false });
})();
""".trimIndent()
}
