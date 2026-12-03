/**
 * ============================================================================
 *  Claudeflare 风格反代 —— Bun 独立版 (cline2api egress proxy)
 * ============================================================================
 * 使用 node:https 模块替代 Bun fetch 的 TLS 路径，规避 Bun fetch 在特定
 * 网络环境下将 TLS 握手失败误报为证书错误的已知问题。
 *
 * ⚠️ 安全提示：此版本关闭了 TLS 证书验证（rejectUnauthorized: false），
 *    仅建议在受信网络环境中使用。
 *
 * 启动：
 *   PROXY_TOKEN=xxx bun run bun-server.js [--port 8788] [--mode auto|socket|fetch]
 * ============================================================================
 */

const argv = Bun.argv.slice(2);
const argOf = (name, def) => {
  const i = argv.indexOf(name);
  return i >= 0 && argv[i + 1] ? argv[i + 1] : def;
};

const PORT = Number(process.env.PORT || argOf('--port', 8788));
const PROXY_TOKEN = process.env.PROXY_TOKEN || 'ZpeNpa9oS80zt4HmiAltZDhzC38jSjbt1';
const MODE = process.env.PROXY_MODE || argOf('--mode', 'auto');

const FORCE_FETCH_HOSTS = [
  'api.openai.com',
  'api.anthropic.com',
  '.anthropic.com',
  '.claude.ai',
  '.openai.com',
  'api.cline.bot',
  '.cline.bot',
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
]);

const RESP_HOP = new Set([
  'connection', 'keep-alive', 'transfer-encoding', 'upgrade', 'trailer',
  'trailers', 'te', 'expect',
]);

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
  const upUA = (ctx && ctx.upstreamUserAgent) || '';
  if (upUA && !Object.keys(out).some((k) => k.toLowerCase() === 'user-agent')) {
    out['User-Agent'] = upUA;
  }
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
  if (!PROXY_TOKEN) return process.env.PROXY_ALLOW_OPEN === '1';
  return timedEq(requestToken(headers, url) || '', PROXY_TOKEN);
}

function bad(status, msg, extraHeaders = {}) {
  return new Response(
    JSON.stringify({ error: { message: msg, type: 'proxy_error' } }),
    {
      status,
      headers: { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*', ...extraHeaders },
    }
  );
}

function corsFor(req) {
  const origin = req.headers.get('origin');
  if (!origin) return {};
  return {
    'Access-Control-Allow-Origin': origin,
    'Vary': 'Origin',
    'Access-Control-Allow-Credentials': 'true',
    'Access-Control-Allow-Methods': 'GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS',
    'Access-Control-Allow-Headers': req.headers.get('access-control-request-headers') || 'Content-Type,Authorization,X-Proxy-Token,X-Forward-Target,X-Proxy-Mode,Range',
    'Access-Control-Max-Age': '86400',
  };
}

/* ---------------- 使用 node:https 转发（核心改动） ---------------- */
import https from 'node:https';
import http from 'node:http';

function forwardViaNodeHttps(target, method, fwdHeaders, bodyBuffer) {
  return new Promise((resolve, reject) => {
    const isHttps = target.protocol === 'https:';
    const mod = isHttps ? https : http;
    const port = Number(target.port) || (isHttps ? 443 : 80);

    const req = mod.request({
      hostname: target.hostname,
      port,
      path: target.pathname + target.search,
      method,
      headers: { ...fwdHeaders, Host: target.host },
      rejectUnauthorized: false,
      servername: isHttps ? target.hostname : undefined,
    }, (upstream) => {
      const respHeaders = filterResponseHeaders(upstream.headers);
      // 将 Node IncomingMessage 转换为 Web ReadableStream
      const body = new ReadableStream({
        start(controller) {
          upstream.on('data', (chunk) => controller.enqueue(chunk));
          upstream.on('end', () => controller.close());
          upstream.on('error', (err) => controller.error(err));
        },
      });
      resolve(new Response(body, {
        status: upstream.statusCode || 502,
        headers: respHeaders,
      }));
    });

    req.on('error', reject);
    if (bodyBuffer !== null && bodyBuffer !== undefined) req.write(bodyBuffer);
    req.end();
  });
}

/* ---------------- 主服务 ---------------- */
const server = Bun.serve({
  port: PORT,
  idleTimeout: 0,
  async fetch(req) {
    // 预检
    if (req.method === 'OPTIONS') {
      return new Response(null, { status: 204, headers: corsFor(req) });
    }

    // 鉴权
    const headersObj = Object.fromEntries(req.headers.entries());
    if (!authOk(headersObj, req.url)) {
      return bad(401, 'invalid or missing proxy token', corsFor(req));
    }

    const corsObj = corsFor(req);

    // 目标解析
    const fwd = req.headers.get('x-forward-target');
    let target;
    try {
      if (fwd) target = new URL(fwd);
      else if (/^https?:\/\//.test(req.url)) target = new URL(req.url);
      else target = new URL(req.url, 'http://' + (req.headers.get('host') || 'localhost'));
    } catch {
      return bad(400, 'invalid target url', corsObj);
    }
    if (target.protocol !== 'http:' && target.protocol !== 'https:') {
      return bad(400, 'unsupported target protocol', corsObj);
    }

    // 请求体
    let bodyBuffer = null;
    if (['POST', 'PUT', 'PATCH'].includes(req.method)) {
      bodyBuffer = Buffer.from(await req.arrayBuffer());
    }

    const fwdHeaders = buildForwardHeaders(headersObj, {
      upstreamAuth: req.headers.get('x-upstream-auth') || '',
      upstreamUserAgent: req.headers.get('x-upstream-user-agent') || '',
    });

    const mode = req.headers.get('x-proxy-mode') || MODE;

    try {
      // 统一走 node:https（已验证在 Bun 中可用）[citation:2][citation:18]
      const resp = await forwardViaNodeHttps(target, req.method, fwdHeaders, bodyBuffer);
      const respHeaders = { ...Object.fromEntries(resp.headers.entries()), ...corsObj };
      return new Response(resp.body, {
        status: resp.status,
        headers: respHeaders,
      });
    } catch (e) {
      console.error('[proxy error]', e.code, e.message);
      return bad(502, 'upstream failed: ' + String(e?.message || e), corsObj);
    }
  },
});

console.log(`[cline2api egress] Bun proxy listening :${PORT}  mode=${MODE}`);
console.log(`[cline2api egress] token: ${PROXY_TOKEN ? 'configured' : 'EMPTY'}`);
console.log(`[cline2api egress] ⚠️  TLS certificate verification is DISABLED`);
console.log(`[cline2api egress] Using node:https for upstream requests`);