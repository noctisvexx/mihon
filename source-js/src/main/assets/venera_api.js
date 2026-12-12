// Venera-compatible JavaScript API, implemented for Mihon's JS source runtime.
//
// Comic sources written for Venera/VeneraX expect the globals defined here
// (ComicSource, Network, HtmlDocument, Convert, ...). Everything is bridged to
// the host through __hostSync / __hostAsync: calls that Venera sources use
// synchronously (Convert, HtmlDocument, loadData, ...) go through the sync
// channel and return plain values, while network and timer calls return
// Promises from the async channel.
(function () {
    'use strict';

    function isArrayBuffer(value) {
        return value instanceof ArrayBuffer ||
            (value !== null && typeof value === 'object' &&
                typeof value.byteLength === 'number' &&
                typeof value.slice === 'function' &&
                !ArrayBuffer.isView(value));
    }

    function normalize(value) {
        if (value === null || value === undefined) return value;
        if (isArrayBuffer(value)) return new Uint8Array(value);
        if (ArrayBuffer.isView(value)) {
            return new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
        }
        if (Array.isArray(value)) return value.map(normalize);
        if (typeof value === 'object') {
            const out = {};
            for (const key of Object.keys(value)) {
                const v = value[key];
                if (typeof v !== 'function') out[key] = normalize(v);
            }
            return out;
        }
        return value;
    }

    function isAsyncMessage(msg) {
        if (msg.method === 'http' || msg.method === 'delay') return true;
        if (msg.method === 'cookie' && msg.function === 'get') return true;
        if (msg.method === 'UI' && (
            msg.function === 'showDialog' ||
            msg.function === 'showInputDialog' ||
            msg.function === 'showSelectDialog')) return true;
        if (msg.method === 'setClipboard' || msg.method === 'getClipboard') return true;
        return false;
    }

    function sendMessage(msg) {
        const normalized = normalize(msg);
        return isAsyncMessage(msg) ? __hostAsync(normalized) : __hostSync(normalized);
    }
    globalThis.sendMessage = sendMessage;

    function toArrayBuffer(bytes) {
        if (isArrayBuffer(bytes)) return bytes;
        if (ArrayBuffer.isView(bytes)) {
            return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
        }
        return new Uint8Array(bytes || []).buffer;
    }

    function convertCall(type, value, extra) {
        const msg = Object.assign({ method: 'convert', type: type, value: value }, extra || {});
        return sendMessage(msg);
    }

    globalThis.Convert = {
        encodeUtf8: (str) => toArrayBuffer(convertCall('utf8', str, { isEncode: true })),
        decodeUtf8: (value) => convertCall('utf8', value, { isEncode: false }),
        encodeGbk: (str) => toArrayBuffer(convertCall('gbk', str, { isEncode: true })),
        decodeGbk: (value) => convertCall('gbk', value, { isEncode: false }),
        encodeBase64: (value) => convertCall('base64', value, { isEncode: true }),
        decodeBase64: (value) => toArrayBuffer(convertCall('base64', value, { isEncode: false })),
        md5: (value) => toArrayBuffer(convertCall('md5', value, { isEncode: true })),
        sha1: (value) => toArrayBuffer(convertCall('sha1', value, { isEncode: true })),
        sha256: (value) => toArrayBuffer(convertCall('sha256', value, { isEncode: true })),
        sha512: (value) => toArrayBuffer(convertCall('sha512', value, { isEncode: true })),
        hmac: (key, value, hash) =>
            toArrayBuffer(convertCall('hmac', value, { key: key, hash: hash, isEncode: true })),
        hmacString: (key, value, hash) =>
            convertCall('hmac', value, { key: key, hash: hash, isEncode: true, isString: true }),
        decryptAesEcb: (value, key) =>
            toArrayBuffer(convertCall('aes-ecb', value, { key: key, isEncode: false })),
        decryptAesCbc: (value, key, iv) =>
            toArrayBuffer(convertCall('aes-cbc', value, { key: key, iv: iv, isEncode: false })),
        decryptAesCfb: (value, key, blockSize) =>
            toArrayBuffer(convertCall('aes-cfb', value, { key: key, blockSize: blockSize, isEncode: false })),
        decryptAesOfb: (value, key, blockSize) =>
            toArrayBuffer(convertCall('aes-ofb', value, { key: key, blockSize: blockSize, isEncode: false })),
        decryptRsa: (value, key) =>
            toArrayBuffer(convertCall('rsa', value, { key: key, isEncode: false })),
        hexEncode: (bytes) => {
            const view = new Uint8Array(toArrayBuffer(bytes));
            let out = '';
            for (let i = 0; i < view.length; i++) {
                out += view[i].toString(16).padStart(2, '0');
            }
            return out;
        },
    };

    globalThis.createUuid = () => sendMessage({ method: 'uuid' });
    globalThis.randomInt = (min, max) => Math.floor(Math.random() * (max - min + 1)) + min;
    globalThis.randomDouble = (min, max) => Math.random() * (max - min) + min;

    let timerId = 0;
    const cancelledTimers = new Set();
    globalThis.setTimeout = (callback, delay, ...args) => {
        const id = ++timerId;
        sendMessage({ method: 'delay', time: delay || 0 }).then(() => {
            if (!cancelledTimers.has(id)) callback(...args);
            cancelledTimers.delete(id);
        });
        return id;
    };
    globalThis.clearTimeout = (id) => { cancelledTimers.add(id); };
    globalThis.setInterval = (callback, delay, ...args) => {
        const id = ++timerId;
        const run = () => {
            if (cancelledTimers.has(id)) { cancelledTimers.delete(id); return; }
            callback(...args);
            sendMessage({ method: 'delay', time: delay || 0 }).then(run);
        };
        sendMessage({ method: 'delay', time: delay || 0 }).then(run);
        return id;
    };
    globalThis.clearInterval = (id) => { cancelledTimers.add(id); };

    globalThis.Cookie = function ({ name, value, domain }) {
        this.name = name;
        this.value = value;
        this.domain = domain;
    };

    async function httpRequest(method, url, headers, data, bytes) {
        const result = await sendMessage({
            method: 'http',
            http_method: method,
            url: url,
            headers: headers || {},
            data: data === undefined ? null : data,
            bytes: !!bytes,
        });
        if (result && result.error) throw result.error;
        if (bytes && result) result.body = toArrayBuffer(result.body);
        return result;
    }

    globalThis.Network = {
        fetchBytes: (method, url, headers, data) => httpRequest(method, url, headers, data, true),
        sendRequest: (method, url, headers, data) => httpRequest(method, url, headers, data, false),
        get: (url, headers) => httpRequest('GET', url, headers, null, false),
        post: (url, headers, data) => httpRequest('POST', url, headers, data, false),
        put: (url, headers, data) => httpRequest('PUT', url, headers, data, false),
        patch: (url, headers, data) => httpRequest('PATCH', url, headers, data, false),
        delete: (url, headers) => httpRequest('DELETE', url, headers, null, false),
        setCookies: (url, cookies) => {
            sendMessage({ method: 'cookie', function: 'set', url: url, cookies: cookies });
        },
        getCookies: (url) => sendMessage({ method: 'cookie', function: 'get', url: url }),
        deleteCookies: (url) => {
            sendMessage({ method: 'cookie', function: 'delete', url: url });
        },
    };

    globalThis.fetch = async (url, options) => {
        let method = 'GET';
        let headers = {};
        let data = null;
        if (options) {
            method = options.method || method;
            headers = options.headers || headers;
            data = options.body === undefined ? null : options.body;
        }
        const result = await httpRequest(method, url, headers, data, true);
        return {
            ok: result.status >= 200 && result.status < 300,
            status: result.status,
            statusText: '',
            headers: result.headers,
            arrayBuffer: async () => result.body,
            text: async () => Convert.decodeUtf8(result.body),
            json: async () => JSON.parse(Convert.decodeUtf8(result.body)),
        };
    };

    function htmlCall(fn, extra) {
        return sendMessage(Object.assign({ method: 'html', function: fn }, extra || {}));
    }

    class HtmlNode {
        constructor(key, doc) { this.key = key; this.doc = doc; }
        get text() { return htmlCall('node_text', { key: this.key, doc: this.doc }); }
        get type() { return htmlCall('node_type', { key: this.key, doc: this.doc }); }
        toElement() {
            const k = htmlCall('node_toElement', { key: this.key, doc: this.doc });
            return k === null || k === undefined ? null : new HtmlElement(k, this.doc);
        }
    }

    class HtmlElement {
        constructor(key, doc) { this.key = key; this.doc = doc; }
        get text() { return htmlCall('getText', { key: this.key, doc: this.doc }); }
        get attributes() { return htmlCall('getAttributes', { key: this.key, doc: this.doc }); }
        querySelector(query) {
            const k = htmlCall('dom_querySelector', { key: this.key, doc: this.doc, query: query });
            return k === null || k === undefined ? null : new HtmlElement(k, this.doc);
        }
        querySelectorAll(query) {
            const ks = htmlCall('dom_querySelectorAll', { key: this.key, doc: this.doc, query: query });
            return (ks || []).map((k) => new HtmlElement(k, this.doc));
        }
        get children() {
            const ks = htmlCall('getChildren', { key: this.key, doc: this.doc });
            return (ks || []).map((k) => new HtmlElement(k, this.doc));
        }
        get nodes() {
            const ks = htmlCall('getNodes', { key: this.key, doc: this.doc });
            return (ks || []).map((k) => new HtmlNode(k, this.doc));
        }
        get innerHTML() { return htmlCall('getInnerHTML', { key: this.key, doc: this.doc }); }
        get parent() {
            const k = htmlCall('getParent', { key: this.key, doc: this.doc });
            return k === null || k === undefined ? null : new HtmlElement(k, this.doc);
        }
        get classNames() { return htmlCall('getClassNames', { key: this.key, doc: this.doc }); }
        get id() { return htmlCall('getId', { key: this.key, doc: this.doc }); }
        get localName() { return htmlCall('getLocalName', { key: this.key, doc: this.doc }); }
        get previousElementSibling() {
            const k = htmlCall('getPreviousSibling', { key: this.key, doc: this.doc });
            return k === null || k === undefined ? null : new HtmlElement(k, this.doc);
        }
        get nextElementSibling() {
            const k = htmlCall('getNextSibling', { key: this.key, doc: this.doc });
            return k === null || k === undefined ? null : new HtmlElement(k, this.doc);
        }
    }

    class HtmlDocument {
        constructor(html) {
            this.key = HtmlDocument._key++;
            htmlCall('parse', { key: this.key, data: html });
        }
        querySelector(query) {
            const k = htmlCall('querySelector', { key: this.key, query: query });
            return k === null || k === undefined ? null : new HtmlElement(k, this.key);
        }
        querySelectorAll(query) {
            const ks = htmlCall('querySelectorAll', { key: this.key, query: query });
            return (ks || []).map((k) => new HtmlElement(k, this.key));
        }
        getElementById(id) {
            const k = htmlCall('getElementById', { key: this.key, id: id });
            return k === null || k === undefined ? null : new HtmlElement(k, this.key);
        }
        dispose() { htmlCall('dispose', { key: this.key }); }
    }
    HtmlDocument._key = 0;
    globalThis.HtmlDocument = HtmlDocument;
    globalThis.HtmlElement = HtmlElement;
    globalThis.HtmlNode = HtmlNode;

    function log(level, title, content) {
        sendMessage({
            method: 'log',
            level: level,
            title: title,
            content: typeof content === 'string' ? content : JSON.stringify(content),
        });
    }
    globalThis.console = {
        log: (...args) => log('info', 'JS Console', args.map(String).join(' ')),
        warn: (...args) => log('warning', 'JS Console', args.map(String).join(' ')),
        error: (...args) => log('error', 'JS Console', args.map(String).join(' ')),
        info: (...args) => log('info', 'JS Console', args.map(String).join(' ')),
        debug: (...args) => log('info', 'JS Console', args.map(String).join(' ')),
    };

    globalThis.Comic = function (o) { Object.assign(this, o); };
    globalThis.ComicDetails = function (o) {
        Object.assign(this, o);
        if (this.subtitle === undefined) this.subtitle = this.subTitle;
    };
    globalThis.Comment = function (o) { Object.assign(this, o); };
    globalThis.ImageLoadingConfig = function (o) { Object.assign(this, o); };

    class ComicSource {
        name = '';
        key = '';
        version = '';
        minAppVersion = '';
        url = '';
        translation = {};

        loadData(dataKey) {
            return sendMessage({ method: 'load_data', key: this.key, data_key: dataKey });
        }
        saveData(dataKey, data) {
            return sendMessage({ method: 'save_data', key: this.key, data_key: dataKey, data: data });
        }
        deleteData(dataKey) {
            return sendMessage({ method: 'delete_data', key: this.key, data_key: dataKey });
        }
        loadSetting(key) {
            return sendMessage({ method: 'load_setting', key: this.key, setting_key: key });
        }
        get isLogged() {
            return sendMessage({ method: 'isLogged', key: this.key });
        }
        translate(key) {
            const locale = APP.locale;
            const table = this.translation ? this.translation[locale] : null;
            return (table && table[key]) || key;
        }
        init() {}
        static sources = {};
    }
    globalThis.ComicSource = ComicSource;

    // Image manipulation (modifyImage) is not supported yet; sources that need
    // it will fail loudly instead of silently returning scrambled pages.
    globalThis.Image = class Image {
        constructor() { throw 'Image manipulation is not supported in this app yet'; }
        static empty() { throw 'Image manipulation is not supported in this app yet'; }
    };

    globalThis.UI = {
        showMessage: (message) => {
            sendMessage({ method: 'UI', function: 'showMessage', message: String(message) });
        },
        showDialog: (title, content, actions) => {
            return sendMessage({
                method: 'UI', function: 'showDialog',
                title: String(title), content: String(content),
            });
        },
        launchUrl: (url) => {
            sendMessage({ method: 'UI', function: 'launchUrl', url: String(url) });
        },
        showLoading: () => sendMessage({ method: 'UI', function: 'showLoading' }),
        cancelLoading: (id) => {
            sendMessage({ method: 'UI', function: 'cancelLoading', id: id });
        },
        showInputDialog: (title) => {
            return sendMessage({ method: 'UI', function: 'showInputDialog', title: String(title) });
        },
        showSelectDialog: (title, options, initialIndex) => {
            return sendMessage({
                method: 'UI', function: 'showSelectDialog',
                title: String(title), options: options, initialIndex: initialIndex,
            });
        },
    };

    globalThis.APP = {
        get version() { return '1.6.0'; },
        get locale() { return sendMessage({ method: 'getLocale' }); },
        get platform() { return 'android'; },
    };

    globalThis.setClipboard = (text) => sendMessage({ method: 'setClipboard', text: String(text) });
    globalThis.getClipboard = () => sendMessage({ method: 'getClipboard' });

    globalThis.compute = async (func, ...args) => {
        const fn = eval(func);
        return await fn(...args);
    };

    if (typeof globalThis.atob === 'undefined') {
        globalThis.atob = (str) => Convert.decodeUtf8(Convert.decodeBase64(str));
    }
    if (typeof globalThis.btoa === 'undefined') {
        globalThis.btoa = (str) => Convert.encodeBase64(Convert.encodeUtf8(str));
    }
    if (typeof globalThis.TextEncoder === 'undefined') {
        globalThis.TextEncoder = class {
            encode(str) { return new Uint8Array(Convert.encodeUtf8(str)); }
        };
    }
    if (typeof globalThis.TextDecoder === 'undefined') {
        globalThis.TextDecoder = class {
            decode(bytes) { return Convert.decodeUtf8(bytes); }
        };
    }
})();
