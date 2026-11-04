/**
 * ============================================================================
 *  Claudeflare 风格反代 —— Node.js 独立版 (cline2api egress proxy)
 * ============================================================================
 * 与 Cloudflare Worker 版 worker.js 同构：混合代理 + 流式 + 隐私头 + token。
 *
 * 差异（运行环境所致）：
 *  - Cloudflare 无真正 TCP Socket 直连任意 TLS 目标的稳定通道 → 自动 fetch 降级；
 *  - Node 拥有完整 TLS 能力 → 「Socket 模式」是真实、可用的（默认 socket 直连，
 *    仅对 OpenAI/Claude 等被 CF 保护的 host 强制 fetch）。两者行为一致地可降级。
 *
 * 支持三种入站形态：
 *   1) HTTP 绝对 URI（RFC7230 老代理）：curl -x http://127.0.0.1:8788 https://api...
 *   2) CONNECT 隧道：用于浏览器/system proxy 的 https。
 *   3) egress 中继（cline2api 绑定代理契约）：请求带 X-Forward-Target 完整上游 URL
 *      + X-Proxy-Token，服务转发到目标并在透传时剥掉 X-Proxy-Token/X-Forward-Target
 *      等内部头，保留真实上游凭据。
 *
 * 鉴权：X-Proxy-Token 头 或 Authorization: Bearer <token> 或 ?token=。
 * 启动：
 *   PROXY_TOKEN=xxx node node-server.js [--port 8788] [--mode auto|socket|fetch]
 * ============================================================================
 */
import http from 'node:http';
import https from 'node:https';
import net from 'node:net';
import tls from 'node:tls';
import { URL } from 'node:url';
const argv = process.argv.slice(2);
const argOf = (name, def) => {
  const i = argv.indexOf(name);
  return i >= 0 && argv[i + 1] ? argv[i + 1] : def;
};
const PORT = Number(process.env.PORT || argOf('--port', 8788));
const PROXY_TOKEN = process.env.PROXY_TOKEN || 'EhMKA2s8JzQegGBRDEZQEhsgGBRMKA2s8JzQeDEZQ';
const MODE = process.env.PROXY_MODE || argOf('--mode', 'auto');

const FAKE_UA =
  'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36';

const FORCE_FETCH_HOSTS = [
  'api.openai.com',
  'api.anthropic.com',
  '.anthropic.com',
  '.claude.ai',
  '.openai.com',
  'api.cline.bot',
  '.cline.bot',
  // opencode/zen 上游同样受 Cloudflare 保护：让它和 OpenAI/Claude 一致，走 fetch()
  // 透传，避免裸 TLS Socket 指纹被 CF 风控、保证 SSE 逐块稳定到达。
  'opencode.ai',
  '.opencode.ai',
];

function shouldForceFetch(host, mode) {
  if (mode === 'fetch') return true;
  if (!host) return false;
  const h = host.split(':')[0].toLowerCase();
  for (const d of FORCE_FETCH_HOSTS) {
    const dd = d.toLowerCase();
    if (dd.startsWith('.') ? h.endsWith(dd) : h === dd) return true;
  }
  return false;
}

const BLOCKED = new Set([
  'x-forwarded-for', 'x-forwarded-proto', 'x-forwarded-host', 'x-real-ip',
  'true-client-ip', 'forwarded', 'via', 'proxy-authorization',
  'x-proxy-token', 'x-forward-target', 'x-upstream-auth', 'x-upstream-user-agent',
  'x-jump-proxy', // 出口代理控制头：只用于选择上游代理，不透传给上游
]);

// 下游响应需要剥掉的 hop-by-hop / 危险头（避免分帧冲突与头注入）。
const RESP_HOP = new Set([
  'connection', 'keep-alive', 'transfer-encoding', 'upgrade', 'trailer',
  'trailers', 'te', 'expect',
]);

// 过滤上游响应头：剥 hop-by-hop 与 Connection 声明的头，以及 proxy-* / via。
// srcHeaders 为普通对象（socket 的 incoming.headers）或 Headers（fetch）。
function filterResponseHeaders(srcHeaders) {
  const out = {};
  const conn = new Set();
  const connVal = srcHeaders && srcHeaders.connection;
  if (connVal) {
    String(connVal).split(',').forEach((c) => {
      const t = c.trim().toLowerCase();
      if (t) conn.add(t);
    });
  }
  const add = (k, v) => {
    const lk = String(k).toLowerCase();
    if (RESP_HOP.has(lk) || conn.has(lk) || lk.startsWith('proxy-') || lk === 'via') return;
    out[k] = v;
  };
  if (srcHeaders instanceof Headers) {
    srcHeaders.forEach((v, k) => add(k, v));
    // Headers.forEach 只给每个 key 一个值；set-cookie 多值时用 getSetCookie 补齐
    if (typeof srcHeaders.getSetCookie === 'function') {
      const sc = srcHeaders.getSetCookie();
      if (sc && sc.length) out['set-cookie'] = sc;
    }
  } else {
    for (const [k, v] of Object.entries(srcHeaders || {})) add(k, v);
  }
  return out;
}

function buildForwardHeaders(headers, ctx) {
  const out = {};
  for (const [k, v] of Object.entries(headers || {})) {
    const lk = k.toLowerCase();
    if (BLOCKED.has(lk)) continue;
    if (lk.startsWith('cf-') || lk.startsWith('cf_')) continue;
    out[k] = v;
  }
  if (ctx && ctx.upstreamAuth && !Object.keys(out).some((k) => k.toLowerCase() === 'authorization')) {
    out.Authorization = ctx.upstreamAuth;
  }
  // 客户端 UA 需穿透到上游（opencode 免费层门禁要求 UA 含 opencode/<ver>），
  // 由宿主 X-Upstream-User-Agent 承载，这里还原为真正的 User-Agent。
  const upUA = (ctx && ctx.upstreamUserAgent) || '';
  if (upUA && !Object.keys(out).some((k) => k.toLowerCase() === 'user-agent')) {
    out['User-Agent'] = upUA;
  }
  //if (!Object.keys(out).some((k) => k.toLowerCase() === 'user-agent')) {
    //out['User-Agent'] = FAKE_UA;
  //}
  return out;
}

function timedEq(a, b) {
  if (a.length !== b.length) return false;
  let d = 0;
  for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return d === 0;
}

function requestToken(headers, url) {
  if (headers['x-proxy-token']) return headers['x-proxy-token'];
  const a = headers['authorization'] || '';
  if (a.startsWith('Bearer ')) return a.slice(7);
  if (url) return new URL(url, 'http://x').searchParams.get('token') || '';
  return '';
}

function authOk(headers, url) {
  if (!PROXY_TOKEN) return process.env.PROXY_ALLOW_OPEN === '1'; // 默认禁裸奔
  return timedEq(requestToken(headers, url) || '', PROXY_TOKEN);
}

/**
 * 校验单个代理是否可达。
 * socks5: 完成握手 + CONNECT 到一个测试目标（如 httpbin.org:80），成功即视为可达。
 * http: 发送 CONNECT 请求建立隧道，成功即视为可达。
 * 返回 { proxy, ok: true/false, latencyMs, error? }
 */
async function checkProxyReachable(proxyUrl, timeoutMs = 5000) {
  const start = Date.now();
  const parsed = parseJumpProxy(proxyUrl);
  if (!parsed) {
    return { proxy: proxyUrl, ok: false, latencyMs: 0, error: 'invalid proxy format' };
  }
  // 用一个稳定的测试目标（HTTP 端口，无需 TLS 即可验证代理连通性）
  const testHost = 'httpbin.org';
  const testPort = 80;

  let timer;
  const timeoutP = new Promise((_, rej) => {
    timer = setTimeout(() => rej(new Error('timeout')), timeoutMs);
  });

  let connectP;
  if (parsed.scheme === 'http' || parsed.scheme === 'https') {
    connectP = connectViaHttpProxy(parsed.host, parsed.port, testHost, testPort);
  } else if (parsed.scheme === 'socks5' || parsed.scheme === 'socks5h') {
    connectP = connectViaSocks5Proxy(parsed.host, parsed.port, testHost, testPort);
  } else {
    return { proxy: proxyUrl, ok: false, latencyMs: 0, error: 'unsupported scheme: ' + parsed.scheme };
  }

  try {
    const socket = await Promise.race([connectP, timeoutP]);
    clearTimeout(timer);
    const latency = Date.now() - start;
    try { socket.destroy(); } catch {}
    return { proxy: proxyUrl, ok: true, latencyMs: latency };
  } catch (e) {
    clearTimeout(timer);
    const latency = Date.now() - start;
    return { proxy: proxyUrl, ok: false, latencyMs: latency, error: String(e.message || e) };
  }
}

function bad(res, status, msg) {
  if (res.headersSent) { res.end(); return; }
  res.writeHead(status, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
  res.end(JSON.stringify({ error: { message: msg, type: 'proxy_error' } }));
}

// 浏览器跨域（CORS）放行：仅当请求带 Origin 头（真实浏览器跨域场景）才回
// CORS 头，回声该 Origin 并允许携带凭据；服务端到服务端（无 Origin）保持透传干净。
function corsFor(req) {
  const origin = req.headers['origin'];
  if (!origin) return {};
  const h = {
    'Access-Control-Allow-Origin': origin,
    'Vary': 'Origin',
    'Access-Control-Allow-Credentials': 'true',
    'Access-Control-Allow-Methods': 'GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS',
    'Access-Control-Allow-Headers': req.headers['access-control-request-headers'] || 'Content-Type,Authorization,X-Proxy-Token,X-Forward-Target,X-Proxy-Mode,Range',
    'Access-Control-Max-Age': '86400',
  };
  return h;
}

/* ---------------- fetch 模式（原生流式透传） ---------------- */
async function streamBody(res, body) {
  if (!body) { res.end(); return; }
  const reader = body.getReader();
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    res.write(Buffer.from(value));
  }
  res.end();
}
async function forwardViaFetch(target, method, fwdHeaders, bodyBuffer, res, corsObj) {
  const init = { method, headers: fwdHeaders, redirect: 'manual' };
  if (bodyBuffer !== null && bodyBuffer !== undefined) init.body = bodyBuffer;
  // 优先 compress:false —— 关闭 undici 自动解压，让上游 Content-Encoding 头原样透传；
  // 老环境不支持该选项时退化为默认（自动解压）。
  let upstream;
  try {
    upstream = await fetch(target.toString(), { ...init, compress: false });
  } catch {
    upstream = await fetch(target.toString(), init);
  }
  res.writeHead(upstream.status || 502, { ...filterResponseHeaders(upstream.headers), ...corsObj });
  await streamBody(res, upstream.body);
}

// 顶层 import 已在文件头部统一声明。

/* ---------------- 出口代理（x-jump-proxy）支持 ----------------
 * 支持 socks5://host:port 和 http://host:port 两种格式。
 * 通过代理建立 TCP 连接后，交由调用方决定是否升级 TLS。
 */

/**
 * 解析 x-jump-proxy 头，返回 { scheme, host, port } 或 null。
 */
function parseJumpProxy(headerVal) {
  if (!headerVal) return null;
  try {
    const u = new URL(headerVal.trim());
    const scheme = u.protocol.replace(':', '').toLowerCase();
    if ((scheme === 'socks5' || scheme === 'socks5h' || scheme === 'http' || scheme === 'https') && u.hostname && u.port) {
      return { scheme, host: u.hostname, port: Number(u.port) };
    }
  } catch { /* 忽略非法 URL */ }
  return null;
}

/**
 * 通过 HTTP 代理的 CONNECT 方法建立 TCP 隧道。
 * 返回一个已连接的 net.Socket（可直接读写原始字节）。
 */
function connectViaHttpProxy(proxyHost, proxyPort, targetHost, targetPort) {
  return new Promise((resolve, reject) => {
    const socket = net.connect(proxyPort, proxyHost, () => {
      socket.write(
        `CONNECT ${targetHost}:${targetPort} HTTP/1.1\r\n` +
        `Host: ${targetHost}:${targetPort}\r\n` +
        `Proxy-Connection: Keep-Alive\r\n` +
        `\r\n`
      );
    });
    let buf = Buffer.alloc(0);
    let resolved = false;
    const onData = (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      // 等待完整响应头（以 \r\n\r\n 结束）
      const idx = buf.indexOf('\r\n\r\n');
      if (idx < 0) return;
      const headerStr = buf.slice(0, idx).toString('ascii');
      const lines = headerStr.split('\r\n');
      const statusLine = lines[0] || '';
      const match = statusLine.match(/^HTTP\/\d+\.\d+\s+(\d+)/i);
      if (!match) {
        socket.destroy();
        resolved = true;
        reject(new Error('invalid HTTP proxy response: ' + statusLine));
        return;
      }
      const status = Number(match[1]);
      if (status < 200 || status >= 300) {
        socket.destroy();
        resolved = true;
        reject(new Error(`HTTP proxy CONNECT failed: ${status}`));
        return;
      }
      // 隧道建立成功：把剩余数据（如果有）留作后续读，socket 变为透明通道
      socket.removeListener('data', onData);
      // 响应头之后的字节是隧道数据的开头，塞回去
      const leftover = buf.slice(idx + 4);
      resolved = true;
      if (leftover.length > 0) {
        // 用 unshift 把剩余数据塞回 socket 读缓冲区前
        socket.unshift(leftover);
      }
      resolve(socket);
    };
    socket.on('data', onData);
    socket.on('error', (e) => { if (!resolved) { resolved = true; reject(e); } });
    socket.on('close', () => { if (!resolved) { resolved = true; reject(new Error('HTTP proxy connection closed')); } });
  });
}

/**
 * 通过 SOCKS5 代理建立 TCP 连接（SOCKS5 CMD=CONNECT，地址类型=域名）。
 * 返回一个已连接的 net.Socket。
 */
function connectViaSocks5Proxy(proxyHost, proxyPort, targetHost, targetPort) {
  return new Promise((resolve, reject) => {
    const socket = net.connect(proxyPort, proxyHost);
    let buf = Buffer.alloc(0);
    let step = 0; // 0=等方法选择响应, 1=等CONNECT响应
    let resolved = false;

    const fail = (msg) => {
      if (resolved) return;
      resolved = true;
      socket.destroy();
      reject(new Error('SOCKS5 error: ' + msg));
    };

    socket.on('connect', () => {
      // 客户端问候：VER=5, NMETHODS=1, METHODS=[0] (无认证)
      socket.write(Buffer.from([0x05, 0x01, 0x00]));
    });

    socket.on('data', (chunk) => {
      buf = Buffer.concat([buf, chunk]);

      if (step === 0) {
        // 方法选择响应：2 字节 VER, METHOD
        if (buf.length < 2) return;
        if (buf[0] !== 0x05) { fail('invalid version in method selection'); return; }
        if (buf[1] === 0xFF) { fail('no acceptable auth methods'); return; }
        // 发 CONNECT 请求
        const hostBuf = Buffer.from(targetHost, 'utf8');
        const req = Buffer.alloc(5 + 1 + hostBuf.length + 2);
        let pos = 0;
        req[pos++] = 0x05; // VER
        req[pos++] = 0x01; // CMD = CONNECT
        req[pos++] = 0x00; // RSV
        req[pos++] = 0x03; // ATYP = 域名
        req[pos++] = hostBuf.length;
        hostBuf.copy(req, pos); pos += hostBuf.length;
        req.writeUInt16BE(targetPort, pos);
        buf = buf.slice(2); // 消耗掉方法选择响应
        step = 1;
        socket.write(req);
        // 可能 buf 里已经有后续响应数据，继续处理
        if (buf.length > 0) {
          // 手动触发处理
          process.nextTick(() => socket.emit('data', Buffer.alloc(0)));
        }
        return;
      }

      if (step === 1) {
        // 读取响应头：VER+REP+RSV+ATYP (4 字节)，然后根据 ATYP 读地址，最后 2 字节端口
        if (buf.length < 4) return;
        if (buf[0] !== 0x05) { fail('invalid version in connect response'); return; }
        const rep = buf[1];
        if (rep !== 0x00) {
          const msgs = {
            1: 'general SOCKS server failure',
            2: 'connection not allowed by ruleset',
            3: 'Network unreachable',
            4: 'Host unreachable',
            5: 'Connection refused',
            6: 'TTL expired',
            7: 'Command not supported',
            8: 'Address type not supported',
          };
          fail(msgs[rep] || ('rep=' + rep));
          return;
        }
        const atyp = buf[3];
        let addrLen = 0;
        let addrOffset = 4;
        if (atyp === 0x01) addrLen = 4; // IPv4
        else if (atyp === 0x04) addrLen = 16; // IPv6
        else if (atyp === 0x03) {
          if (buf.length < 5) return;
          addrLen = buf[4] + 1; // +1 因为长度字节本身
          addrOffset = 4;
        } else { fail('unknown ATYP ' + atyp); return; }

        const totalHeader = addrOffset + addrLen + 2;
        if (buf.length < totalHeader) return;

        // 隧道建立成功
        const leftover = buf.slice(totalHeader);
        resolved = true;
        if (leftover.length > 0) socket.unshift(leftover);
        resolve(socket);
      }
    });

    socket.on('error', (e) => { if (!resolved) { resolved = true; reject(e); } });
    socket.on('close', () => { if (!resolved) { resolved = true; reject(new Error('SOCKS5 connection closed')); } });
  });
}

/**
 * 根据 jumpProxy 配置，建立到目标的 TCP 连接。
 * 无代理时走原生 net.connect；有代理时走对应代理协议。
 */
function createUpstreamSocket(proxy, targetHost, targetPort) {
  if (!proxy) {
    return new Promise((resolve, reject) => {
      const s = net.connect(targetPort, targetHost, () => resolve(s));
      s.on('error', reject);
    });
  }
  if (proxy.scheme === 'http' || proxy.scheme === 'https') {
    return connectViaHttpProxy(proxy.host, proxy.port, targetHost, targetPort);
  }
  if (proxy.scheme === 'socks5' || proxy.scheme === 'socks5h') {
    return connectViaSocks5Proxy(proxy.host, proxy.port, targetHost, targetPort);
  }
  return Promise.reject(new Error('unsupported proxy scheme: ' + proxy.scheme));
}

/* ---------------- Socket 模式：真实 TCP/TLS 直连 + 双工泵送 ----------------
 * 用上游 http.IncomingMessage 语义需要手写解析头，这里用 node 的 http 客户端能力
 * 简化：不手写，直接复用 node:http.request/https.request 建立「原始」连接流式回传。
 */
function forwardViaSocket(target, method, fwdHeaders, bodyBuffer, res, corsObj, jumpProxy) {
  return new Promise((resolve, reject) => {
    const isHttps = target.protocol === 'https:';
    const port = target.port || (isHttps ? 443 : 80);
    const host = target.hostname;

    // 1. 先建立底层 TCP 连接（可能经过代理）
    createUpstreamSocket(jumpProxy, host, Number(port))
      .then((rawSocket) => {
        // 2. 如果是 HTTPS，在代理 TCP 隧道之上升级 TLS
        let transport;
        if (isHttps) {
          transport = tls.connect({
            socket: rawSocket,
            servername: host,
            rejectUnauthorized: true,
          });
          transport.on('error', (e) => { try { rawSocket.destroy(); } catch {} reject(e); });
        } else {
          transport = rawSocket;
        }

        // 3. 用 node:http 客户端在 transport 上发送 HTTP 请求
        const req = http.request({
          method,
          path: target.pathname + target.search,
          headers: { ...fwdHeaders, Host: target.host },
          createConnection: () => transport, // 复用已建立的连接
        }, (upstream) => {
          res.writeHead(upstream.statusCode || 502, { ...filterResponseHeaders(upstream.headers), ...corsObj });
          upstream.pipe(res);
          upstream.on('end', () => { res.end(); resolve(); });
        });
        req.on('error', (e) => reject(e));
        if (bodyBuffer !== null && bodyBuffer !== undefined) req.write(bodyBuffer);
        req.end();
      })
      .catch(reject);
  });
}

/* ---------------- CONNECT 隧道 ---------------- */
function handleConnect(req, clientSocket) {
  if (!authOk(req.headers)) {
    clientSocket.write('HTTP/1.1 407 Proxy Authentication Required\r\n\r\n');
    clientSocket.end();
    return;
  }
  const hp = req.url.split(':');
  const host = hp[0];
  const port = Number(hp[1]) || 443;
  const jumpProxy = parseJumpProxy(req.headers['x-jump-proxy']);

  const onConnected = (upstream) => {
    clientSocket.write('HTTP/1.1 200 Connection Established\r\n\r\n');
    upstream.pipe(clientSocket);
    clientSocket.pipe(upstream);
  };
  const onError = () => { try { clientSocket.write('HTTP/1.1 502 Bad Gateway\r\n\r\n'); } catch {} clientSocket.end(); };

  if (jumpProxy) {
    createUpstreamSocket(jumpProxy, host, port)
      .then(onConnected)
      .catch(onError);
    clientSocket.on('error', () => {});
  } else {
    const upstream = net.connect(port, host, () => {
      onConnected(upstream);
    });
    upstream.on('error', onError);
    clientSocket.on('error', () => upstream.destroy());
  }
}

/* ---------------- 主服务 ---------------- */
const server = http.createServer((req, res) => {
  // 预检（OPTIONS）：跨域浏览器会先发它；带 Origin 时回 CORS，否则 204。
  if (req.method === 'OPTIONS') { res.writeHead(204, corsFor(req)); res.end(); return; }
  if (req.method === 'CONNECT') { handleConnect(req, req.socket); return; }

  // token 校验失败（未配置 token 禁裸奔 / 没传 token / token 不匹配）一律 302 重定向到百度
  if (!authOk(req.headers, req.url)) {
    res.writeHead(302, { Location: 'https://www.baidu.com' });
    res.end();
    return;
  }

  // ========== 代理校验接口（与转发逻辑完全独立） ==========
  // GET /?proxys=socks5://ip:port,http://ip:port&token=xxx
  const reqUrl = new URL(req.url, 'http://x');
  if (req.method === 'GET' && reqUrl.pathname === '/' && reqUrl.searchParams.has('proxys')) {
    const proxysRaw = reqUrl.searchParams.get('proxys') || '';
    const proxys = proxysRaw.split(',').map((s) => s.trim()).filter(Boolean);
    if (proxys.length === 0) {
      bad(res, 400, 'empty proxys parameter');
      return;
    }
    // 并发校验所有代理
    Promise.all(proxys.map((p) => checkProxyReachable(p)))
      .then((results) => {
        res.writeHead(200, {
          'Content-Type': 'application/json; charset=utf-8',
          'Access-Control-Allow-Origin': '*',
        });
        res.end(JSON.stringify({
          total: results.length,
          reachable: results.filter((r) => r.ok).length,
          results,
        }));
      })
      .catch((e) => bad(res, 500, 'check failed: ' + String(e.message || e)));
    return;
  }

  const corsObj = corsFor(req);

  // 目标
  const fwd = req.headers['x-forward-target'];
  let target;
  try {
    if (fwd) target = new URL(fwd);
    else if (/^https?:\/\//.test(req.url)) target = new URL(req.url);
    else target = new URL(req.url, 'http://' + (req.headers.host || 'localhost'));
  } catch { bad(res, 400, 'invalid target url'); return; }
  if (target.protocol !== 'http:' && target.protocol !== 'https:') { bad(res, 400, 'unsupported target protocol'); return; }

  const chunks = [];
  req.on('data', (c) => chunks.push(c));
  req.on('error', () => {});
  req.on('end', async () => {
    const bodyBuffer = ['POST', 'PUT', 'PATCH'].includes(req.method) ? Buffer.concat(chunks) : null;
    const fwdHeaders = buildForwardHeaders(req.headers, {
      upstreamAuth: req.headers['x-upstream-auth'] || '',
      upstreamUserAgent: req.headers['x-upstream-user-agent'] || '',
    });
    const mode = req.headers['x-proxy-mode'] || MODE;
    const jumpProxy = parseJumpProxy(req.headers['x-jump-proxy']);
    try {
      // 有 x-jump-proxy 时统一走 socket 模式（通过代理建立 TCP 隧道），
      // 因为原生 fetch 的代理支持需要 undici ProxyAgent，这里统一用 socket 层代理更干净。
      if (jumpProxy) {
        await forwardViaSocket(target, req.method, fwdHeaders, bodyBuffer, res, corsObj, jumpProxy);
        return;
      }
      if (!shouldForceFetch(target.host, mode)) {
        try { await forwardViaSocket(target, req.method, fwdHeaders, bodyBuffer, res, corsObj, null); return; }
        catch (socketErr) { await forwardViaFetch(target, req.method, fwdHeaders, bodyBuffer, res, corsObj); return; }
      }
      await forwardViaFetch(target, req.method, fwdHeaders, bodyBuffer, res, corsObj);
    } catch (e) {
      bad(res, 502, 'upstream failed: ' + String(e && e.message || e));
    }
  });
});

server.listen(PORT, () => {
  console.log(`[cline2api egress] Node proxy listening :${PORT}  mode=${MODE}`);
  console.log(`[cline2api egress] token: ${PROXY_TOKEN ? 'configured' : 'EMPTY (open mode disabled by default)'}`);
});
