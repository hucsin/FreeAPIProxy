/*!
 * ============================================================================
 *  Buddyflare 风格反代 —— Rust 独立版 (cline2api egress proxy)
 * ============================================================================
 * 与 Node.js 版 server.js 同构：混合代理 + 流式 + 隐私头 + token。
 */

use bytes::Bytes;
use clap::Parser;
use futures_util::{StreamExt, TryStreamExt};
use http_body_util::{BodyExt, Full, StreamBody};
use hyper::body::Frame;
use hyper::service::service_fn;
use hyper::{Request, Response, StatusCode};
use hyper_util::rt::TokioIo;
use std::collections::HashSet;
use std::convert::Infallible;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpStream};
use tokio_rustls::rustls::{ClientConfig, RootCertStore};
use tokio_rustls::rustls::pki_types::ServerName;
use tokio_rustls::TlsConnector;
use url::Url;

type Body = hyper::body::Incoming;
type BoxBody = http_body_util::combinators::UnsyncBoxBody<Bytes, Box<dyn std::error::Error + Send + Sync>>;

fn box_body<B>(body: B) -> BoxBody
where
    B: hyper::body::Body<Data = Bytes> + Send + 'static,
    B::Error: Into<Box<dyn std::error::Error + Send + Sync>>,
{
    use futures_util::TryStreamExt;
    let stream = body.into_data_stream().map_err(|e| e.into());
    let body = StreamBody::new(stream.map_ok(Frame::data));
    BoxBody::new(body)
}

fn full_body(bytes: Bytes) -> BoxBody {
    let body = Full::new(bytes).map_err(|never| match never {});
    BoxBody::new(body)
}

#[derive(Parser, Debug, Clone)]
#[command(name = "freeapi-proxy", version, about = "cline2api egress proxy (Rust)")]
struct Cli {
    #[arg(long, default_value_t = 8788, env = "PORT")]
    port: u16,

    #[arg(long, default_value = "auto", env = "PROXY_MODE")]
    mode: String,

    #[arg(long, env = "PROXY_TOKEN")]
    proxy_token: Option<String>,

    #[arg(long, default_value_t = false, env = "PROXY_ALLOW_OPEN")]
    allow_open: bool,
}

struct AppState {
    cli: Cli,
    tls_config: Arc<ClientConfig>,
    reqwest_client: reqwest::Client,
}

const FORCE_FETCH_HOSTS: &[&str] = &[
    "api.openai.com",
    "api.anthropic.com",
    ".anthropic.com",
    ".claude.ai",
    ".openai.com",
    "api.cline.bot",
    ".cline.bot",
    "opencode.ai",
    ".opencode.ai",
];

const BLOCKED_HEADERS: &[&str] = &[
    "x-forwarded-for", "x-forwarded-proto", "x-forwarded-host", "x-real-ip",
    "true-client-ip", "forwarded", "via", "proxy-authorization",
    "x-proxy-token", "x-forward-target", "x-upstream-auth", "x-upstream-user-agent",
    "x-jump-proxy", "x-proxy-mode",
];

const RESP_HOP_HEADERS: &[&str] = &[
    "connection", "keep-alive", "transfer-encoding", "upgrade",
    "trailer", "trailers", "te", "expect",
];

fn should_force_fetch(host: &str, mode: &str) -> bool {
    if mode == "fetch" { return true; }
    let h = host.split(':').next().unwrap_or("").to_lowercase();
    for d in FORCE_FETCH_HOSTS {
        let dd = d.to_lowercase();
        if dd.starts_with('.') {
            if h.ends_with(&dd) { return true; }
        } else if h == dd { return true; }
    }
    false
}

fn timed_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() { return false; }
    let mut d: u8 = 0;
    for i in 0..a.len() { d |= a[i] ^ b[i]; }
    d == 0
}

fn request_token(req: &Request<Body>) -> String {
    if let Some(v) = req.headers().get("x-proxy-token") {
        if let Ok(s) = v.to_str() { return s.to_string(); }
    }
    if let Some(v) = req.headers().get("authorization") {
        if let Ok(s) = v.to_str() {
            if let Some(rest) = s.strip_prefix("Bearer ") { return rest.to_string(); }
        }
    }
    let uri = req.uri().to_string();
    if let Ok(u) = Url::parse(&format!("http://x{}", uri)) {
        if let Some(t) = u.query_pairs().find(|(k, _)| k == "token") {
            return t.1.to_string();
        }
    }
    String::new()
}

fn auth_ok(req: &Request<Body>, state: &AppState) -> bool {
    let token = request_token(req);
    match &state.cli.proxy_token {
        Some(expected) => timed_eq(token.as_bytes(), expected.as_bytes()),
        None => state.cli.allow_open,
    }
}

fn build_forward_headers(req: &Request<Body>) -> http::HeaderMap {
    let mut out = http::HeaderMap::new();
    let upstream_auth = req.headers().get("x-upstream-auth")
        .and_then(|v| v.to_str().ok()).unwrap_or("").to_string();
    let upstream_ua = req.headers().get("x-upstream-user-agent")
        .and_then(|v| v.to_str().ok()).unwrap_or("").to_string();
    let blocked: HashSet<&str> = BLOCKED_HEADERS.iter().copied().collect();
    for (k, v) in req.headers() {
        let lk = k.as_str().to_lowercase();
        if blocked.contains(lk.as_str()) { continue; }
        if lk.starts_with("cf-") || lk.starts_with("cf_") { continue; }
        out.append(k.clone(), v.clone());
    }
    if !upstream_auth.is_empty() && !out.contains_key(http::header::AUTHORIZATION) {
        if let Ok(v) = http::HeaderValue::from_str(&upstream_auth) {
            out.insert(http::header::AUTHORIZATION, v);
        }
    }
    if !upstream_ua.is_empty() && !out.contains_key(http::header::USER_AGENT) {
        if let Ok(v) = http::HeaderValue::from_str(&upstream_ua) {
            out.insert(http::header::USER_AGENT, v);
        }
    }
    out
}

fn filter_response_headers(src: &http::HeaderMap) -> http::HeaderMap {
    let mut out = http::HeaderMap::new();
    let hop: HashSet<&str> = RESP_HOP_HEADERS.iter().copied().collect();
    let conn_set: HashSet<String> = src.get("connection")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.split(',').map(|c| c.trim().to_lowercase())
            .filter(|c| !c.is_empty()).collect())
        .unwrap_or_default();
    for (k, v) in src {
        let lk = k.as_str().to_lowercase();
        if hop.contains(lk.as_str()) { continue; }
        if conn_set.contains(&lk) { continue; }
        if lk.starts_with("proxy-") || lk == "via" { continue; }
        out.append(k.clone(), v.clone());
    }
    out
}

fn cors_headers(req: &Request<Body>) -> http::HeaderMap {
    let mut out = http::HeaderMap::new();
    let origin = match req.headers().get("origin") {
        Some(v) => v.clone(),
        None => return out,
    };
    out.insert("Access-Control-Allow-Origin", origin);
    out.insert("Vary", http::HeaderValue::from_static("Origin"));
    out.insert("Access-Control-Allow-Credentials", http::HeaderValue::from_static("true"));
    out.insert("Access-Control-Allow-Methods",
        http::HeaderValue::from_static("GET,HEAD,POST,PUT,PATCH,DELETE,OPTIONS"));
    let req_headers = req.headers().get("access-control-request-headers").cloned()
        .unwrap_or_else(|| http::HeaderValue::from_static(
            "Content-Type,Authorization,X-Proxy-Token,X-Forward-Target,X-Proxy-Mode,Range"));
    out.insert("Access-Control-Allow-Headers", req_headers);
    out.insert("Access-Control-Max-Age", http::HeaderValue::from_static("86400"));
    out
}

fn json_error(status: StatusCode, msg: &str, cors: &http::HeaderMap) -> Response<BoxBody> {
    let escaped = msg.replace('"', "\\u0022");
    let body = format!(
        r#"{{"error":{{"message":"{}","type":"proxy_error"}}}}"#,
        escaped
    );
    let mut builder = Response::builder().status(status);
    builder = builder.header("Content-Type", "application/json");
    for (k, v) in cors {
        builder = builder.header(k.clone(), v.clone());
    }
    builder.body(full_body(Bytes::from(body))).unwrap()
}

#[derive(Debug, Clone)]
struct JumpProxy {
    scheme: String,
    host: String,
    port: u16,
}

fn parse_jump_proxy(header_val: Option<&http::HeaderValue>) -> Option<JumpProxy> {
    let v = header_val?.to_str().ok()?.trim();
    parse_jump_proxy_str(v)
}

fn parse_jump_proxy_str(s: &str) -> Option<JumpProxy> {
    let u = Url::parse(s.trim()).ok()?;
    let scheme = u.scheme().to_lowercase();
    let host = u.host_str()?.to_string();
    let port = u.port()?;
    if matches!(scheme.as_str(), "socks5" | "socks5h" | "http" | "https") {
        Some(JumpProxy { scheme, host, port })
    } else { None }
}

async fn connect_via_http_proxy(
    proxy_host: &str, proxy_port: u16,
    target_host: &str, target_port: u16,
) -> std::io::Result<TcpStream> {
    let mut sock = TcpStream::connect((proxy_host, proxy_port)).await?;
    let req = format!(
        "CONNECT {}:{} HTTP/1.1
Host: {}:{}
Proxy-Connection: Keep-Alive

",
        target_host, target_port, target_host, target_port
    );
    sock.write_all(req.as_bytes()).await?;
    let mut buf = Vec::with_capacity(1024);
    let mut tmp = [0u8; 4096];
    loop {
        let n = sock.read(&mut tmp).await?;
        if n == 0 {
            return Err(std::io::Error::new(std::io::ErrorKind::UnexpectedEof,
                "HTTP proxy closed before CONNECT response"));
        }
        buf.extend_from_slice(&tmp[..n]);
        if buf.windows(4).any(|w| w == b"

") { break; }
        if buf.len() > 65536 {
            return Err(std::io::Error::new(std::io::ErrorKind::InvalidData,
                "HTTP proxy CONNECT response too large"));
        }
    }
    let header_end = buf.windows(4).position(|w| w == b"

").unwrap();
    let header_str = String::from_utf8_lossy(&buf[..header_end]);
    let first_line = header_str.lines().next().unwrap_or("");
    let parts: Vec<&str> = first_line.split_whitespace().collect();
    if parts.len() < 2 || !parts[0].starts_with("HTTP/") {
        return Err(std::io::Error::new(std::io::ErrorKind::InvalidData,
            format!("invalid HTTP proxy response: {}", first_line)));
    }
    let status: u16 = parts[1].parse().unwrap_or(0);
    if !(200..300).contains(&status) {
        return Err(std::io::Error::new(std::io::ErrorKind::ConnectionRefused,
            format!("HTTP proxy CONNECT failed: {}", status)));
    }
    Ok(sock)
}

async fn forward_via_fetch(
    target: &Url, method: &http::Method,
    fwd_headers: &http::HeaderMap, body_bytes: Option<Bytes>,
    cors: &http::HeaderMap, client: &reqwest::Client,
) -> Result<Response<BoxBody>, String> {
    let req_method = reqwest::Method::from_bytes(method.as_str().as_bytes())
        .map_err(|e| format!("invalid method: {}", e))?;
    let mut req = client.request(req_method, target.as_str());
    for (k, v) in fwd_headers.iter() {
        if let Ok(s) = v.to_str() { req = req.header(k.as_str(), s); }
    }
    if let Some(b) = body_bytes { req = req.body(b); }
    let resp = req.send().await.map_err(|e| format!("upstream failed: {}", e))?;
    let mut builder = Response::builder().status(resp.status().as_u16());
    let filtered = filter_response_headers(resp.headers());
    for (k, v) in filtered.iter() {
        builder = builder.header(k.clone(), v.clone());
    }
    for (k, v) in cors {
        builder = builder.header(k.clone(), v.clone());
    }
    let stream = resp.bytes_stream().map(|r| match r {
        Ok(b) => Ok::<_, Box<dyn std::error::Error + Send + Sync>>(b),
        Err(e) => Err(e.to_string().into()),
    });
    let body = StreamBody::new(stream.map_ok(Frame::data));
    let boxed = BoxBody::new(body);
    builder.body(boxed).map_err(|e| e.to_string())
}

fn create_tls_config() -> Arc<ClientConfig> {
    let mut root_store = RootCertStore::empty();
    let native_certs = rustls_native_certs::load_native_certs();
    for cert in native_certs.certs {
        let _ = root_store.add(cert);
    }
    root_store.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let config = ClientConfig::builder()
        .with_root_certificates(root_store)
        .with_no_client_auth();
    Arc::new(config)
}

trait AsyncReadWrite: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send {}
impl<T: tokio::io::AsyncRead + tokio::io::AsyncWrite + Unpin + Send> AsyncReadWrite for T {}

async fn forward_via_socket(
    target: &Url, method: &http::Method,
    fwd_headers: &http::HeaderMap, body_bytes: Option<Bytes>,
    cors: &http::HeaderMap, tls_config: &Arc<ClientConfig>,
    jump: Option<&JumpProxy>,
) -> Result<Response<BoxBody>, String> {
    let is_https = target.scheme() == "https";
    let host = target.host_str().ok_or("invalid target host")?.to_string();
    let port = target.port_or_known_default().unwrap_or(if is_https { 443 } else { 80 });

    let io: Box<dyn AsyncReadWrite> = match jump {
        Some(jp) if jp.scheme == "http" || jp.scheme == "https" => {
            let tcp = connect_via_http_proxy(&jp.host, jp.port, &host, port)
                .await.map_err(|e| format!("HTTP proxy connect failed: {}", e))?;
            if is_https {
                let connector = TlsConnector::from(tls_config.clone());
                let dns_name = tokio_rustls::rustls::pki_types::DnsName::try_from(host.as_str())
                    .map_err(|e| format!("invalid dns name: {}", e))?
                    .to_owned();
                let dns = ServerName::DnsName(dns_name);
                let tls = connector.connect(dns, tcp).await
                    .map_err(|e| format!("TLS handshake failed: {}", e))?;
                Box::new(tls)
            } else { Box::new(tcp) }
        }
        Some(jp) if jp.scheme == "socks5" || jp.scheme == "socks5h" => {
            use tokio_socks::tcp::Socks5Stream;
            let socks = Socks5Stream::connect(
                (&jp.host as &str, jp.port), (&host as &str, port),
            ).await.map_err(|e| format!("SOCKS5 connect failed: {}", e))?;
            if is_https {
                let connector = TlsConnector::from(tls_config.clone());
                let dns_name = tokio_rustls::rustls::pki_types::DnsName::try_from(host.as_str())
                    .map_err(|e| format!("invalid dns name: {}", e))?
                    .to_owned();
                let dns = ServerName::DnsName(dns_name);
                let tls = connector.connect(dns, socks).await
                    .map_err(|e| format!("TLS handshake failed: {}", e))?;
                Box::new(tls)
            } else { Box::new(socks) }
        }
        Some(jp) => return Err(format!("unsupported jump proxy scheme: {}", jp.scheme)),
        None => {
            let tcp = TcpStream::connect((host.as_str(), port)).await
                .map_err(|e| format!("connect failed: {}", e))?;
            if is_https {
                let connector = TlsConnector::from(tls_config.clone());
                let dns_name = tokio_rustls::rustls::pki_types::DnsName::try_from(host.as_str())
                    .map_err(|e| format!("invalid dns name: {}", e))?
                    .to_owned();
                let dns = ServerName::DnsName(dns_name);
                let tls = connector.connect(dns, tcp).await
                    .map_err(|e| format!("TLS handshake failed: {}", e))?;
                Box::new(tls)
            } else { Box::new(tcp) }
        }
    };

    do_forward_hyper(io, target, method.clone(), fwd_headers.clone(), body_bytes, cors).await
}

async fn do_forward_hyper(
    io: Box<dyn AsyncReadWrite>, target: &Url,
    method: http::Method, fwd_headers: http::HeaderMap,
    body_bytes: Option<Bytes>, cors: &http::HeaderMap,
) -> Result<Response<BoxBody>, String> {
    let io = TokioIo::new(io);
    let (mut sender, conn) = hyper::client::conn::http1::handshake(io)
        .await.map_err(|e| format!("hyper handshake failed: {}", e))?;
    tokio::spawn(async move { let _ = conn.await; });

    let path = format!("{}{}",
        target.path(),
        target.query().map(|q| format!("?{}", q)).unwrap_or_default()
    );
    let mut req = Request::builder()
        .method(method).uri(path)
        .body(Full::<Bytes>::new(Bytes::new())).map_err(|e| e.to_string())?;
    *req.headers_mut() = fwd_headers;
    if let Some(host_str) = target.host_str() {
        if let Ok(v) = http::HeaderValue::from_str(host_str) {
            req.headers_mut().insert(http::header::HOST, v);
        }
    }
    if let Some(b) = body_bytes {
        *req.body_mut() = Full::new(b);
    }

    let resp = sender.send_request(req).await
        .map_err(|e| format!("upstream request failed: {}", e))?;
    let mut builder = Response::builder().status(resp.status());
    let filtered = filter_response_headers(resp.headers());
    for (k, v) in filtered.iter() {
        builder = builder.header(k.clone(), v.clone());
    }
    for (k, v) in cors {
        builder = builder.header(k.clone(), v.clone());
    }
    let body = resp.into_body();
    builder.body(box_body(body)).map_err(|e| e.to_string())
}

use serde::Serialize;

#[derive(Serialize)]
struct ProxyCheckResult {
    proxy: String,
    ok: bool,
    latency_ms: u64,
    #[serde(skip_serializing_if = "Option::is_none")]
    error: Option<String>,
}

#[derive(Serialize)]
struct ProxyCheckResponse {
    total: usize,
    reachable: usize,
    results: Vec<ProxyCheckResult>,
}

async fn check_proxy_reachable(proxy_url: &str, timeout_ms: u64) -> ProxyCheckResult {
    let start = std::time::Instant::now();
    let parsed = parse_jump_proxy_str(proxy_url);
    let test_host = "httpbin.org";
    let test_port = 80;

    let result: Result<(), String> = match parsed {
        None => Err("invalid proxy format".to_string()),
        Some(p) if p.scheme == "http" || p.scheme == "https" => {
            let fut = connect_via_http_proxy(&p.host, p.port, test_host, test_port);
            match tokio::time::timeout(Duration::from_millis(timeout_ms), fut).await {
                Ok(Ok(_)) => Ok(()),
                Ok(Err(e)) => Err(e.to_string()),
                Err(_) => Err("timeout".to_string()),
            }
        }
        Some(p) if p.scheme == "socks5" || p.scheme == "socks5h" => {
            use tokio_socks::tcp::Socks5Stream;
            let fut = Socks5Stream::connect(
                (&p.host as &str, p.port), (test_host.to_string(), test_port),
            );
            match tokio::time::timeout(Duration::from_millis(timeout_ms), fut).await {
                Ok(Ok(_)) => Ok(()),
                Ok(Err(e)) => Err(e.to_string()),
                Err(_) => Err("timeout".to_string()),
            }
        }
        Some(p) => Err(format!("unsupported scheme: {}", p.scheme)),
    };

    let latency_ms = start.elapsed().as_millis() as u64;
    let ok = result.is_ok();
    let error = result.err();
    ProxyCheckResult { proxy: proxy_url.to_string(), ok, latency_ms, error }
}

async fn handle_request(
    req: Request<Body>, state: Arc<AppState>,
) -> Result<Response<BoxBody>, Infallible> {
    let cors = cors_headers(&req);

    if req.method() == http::Method::OPTIONS {
        let mut resp = Response::new(full_body(Bytes::new()));
        *resp.status_mut() = StatusCode::NO_CONTENT;
        for (k, v) in &cors { resp.headers_mut().append(k.clone(), v.clone()); }
        return Ok(resp);
    }

    if !auth_ok(&req, &state) {
        let mut resp = Response::new(full_body(Bytes::new()));
        *resp.status_mut() = StatusCode::FOUND;
        resp.headers_mut().insert(
            http::header::LOCATION,
            http::HeaderValue::from_static("https://www.baidu.com"),
        );
        return Ok(resp);
    }

    let uri_str = req.uri().to_string();
    if req.method() == http::Method::GET {
        if let Ok(u) = Url::parse(&format!("http://x{}", uri_str)) {
            if u.path() == "/" && u.query_pairs().any(|(k, _)| k == "proxys") {
                let proxys_raw = u.query_pairs()
                    .find(|(k, _)| k == "proxys")
                    .map(|(_, v)| v.to_string()).unwrap_or_default();
                let proxys: Vec<String> = proxys_raw.split(',')
                    .map(|s| s.trim().to_string())
                    .filter(|s| !s.is_empty()).collect();
                if proxys.is_empty() {
                    return Ok(json_error(StatusCode::BAD_REQUEST,
                        "empty proxys parameter", &cors));
                }
                let mut tasks = Vec::new();
                for p in proxys {
                    tasks.push(tokio::spawn(async move {
                        check_proxy_reachable(&p, 5000).await
                    }));
                }
                let mut results = Vec::new();
                for t in tasks {
                    match t.await {
                        Ok(r) => results.push(r),
                        Err(_) => results.push(ProxyCheckResult {
                            proxy: "?".to_string(), ok: false,
                            latency_ms: 0, error: Some("task panicked".to_string()),
                        }),
                    }
                }
                let reachable = results.iter().filter(|r| r.ok).count();
                let body = ProxyCheckResponse { total: results.len(), reachable, results };
                let json = serde_json::to_string(&body).unwrap_or_default();
                let mut resp = Response::new(full_body(Bytes::from(json)));
                *resp.status_mut() = StatusCode::OK;
                resp.headers_mut().insert(http::header::CONTENT_TYPE,
                    http::HeaderValue::from_static("application/json; charset=utf-8"));
                resp.headers_mut().insert("Access-Control-Allow-Origin",
                    http::HeaderValue::from_static("*"));
                return Ok(resp);
            }
        }
    }

    let fwd_target = req.headers().get("x-forward-target")
        .and_then(|v| v.to_str().ok());
    let target = if let Some(fwd) = fwd_target {
        Url::parse(fwd)
    } else if uri_str.starts_with("http://") || uri_str.starts_with("https://") {
        Url::parse(&uri_str)
    } else {
        let host = req.headers().get("host")
            .and_then(|v| v.to_str().ok()).unwrap_or("localhost");
        Url::parse(&format!("http://{}{}", host, uri_str))
    };

    let target = match target {
        Ok(u) => u,
        Err(_) => return Ok(json_error(StatusCode::BAD_REQUEST,
            "invalid target url", &cors)),
    };
    if target.scheme() != "http" && target.scheme() != "https" {
        return Ok(json_error(StatusCode::BAD_REQUEST,
            "unsupported target protocol", &cors));
    }

    let method = req.method().clone();
    let fwd_headers = build_forward_headers(&req);
    let mode_hdr = req.headers().get("x-proxy-mode")
        .and_then(|v| v.to_str().ok())
        .unwrap_or(&state.cli.mode).to_string();
    let jump = parse_jump_proxy(req.headers().get("x-jump-proxy"));

    let body_bytes = if method == http::Method::POST
        || method == http::Method::PUT
        || method == http::Method::PATCH
    {
        match req.into_body().collect().await {
            Ok(c) => Some(c.to_bytes()),
            Err(e) => return Ok(json_error(StatusCode::BAD_REQUEST,
                &format!("failed to read body: {}", e), &cors)),
        }
    } else { None };

    let result = if jump.is_some() {
        forward_via_socket(&target, &method, &fwd_headers,
            body_bytes.clone(), &cors, &state.tls_config, jump.as_ref()).await
    } else if !should_force_fetch(target.host_str().unwrap_or(""), &mode_hdr) {
        match forward_via_socket(&target, &method, &fwd_headers,
            body_bytes.clone(), &cors, &state.tls_config, None).await
        {
            Ok(r) => Ok(r),
            Err(_) => forward_via_fetch(&target, &method, &fwd_headers,
                body_bytes, &cors, &state.reqwest_client).await,
        }
    } else {
        forward_via_fetch(&target, &method, &fwd_headers,
            body_bytes, &cors, &state.reqwest_client).await
    };

    match result {
        Ok(resp) => Ok(resp),
        Err(e) => Ok(json_error(StatusCode::BAD_GATEWAY,
            &format!("upstream failed: {}", e), &cors)),
    }
}

async fn handle_connect_tunnel(
    mut sock: TcpStream, first_line: &str, state: Arc<AppState>,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let parts: Vec<&str> = first_line.split_whitespace().collect();
    if parts.len() < 3 {
        let _ = sock.write_all(b"HTTP/1.1 400 Bad Request

").await;
        return Ok(());
    }
    let target = parts[1];
    let hp: Vec<&str> = target.split(':').collect();
    if hp.len() < 2 {
        let _ = sock.write_all(b"HTTP/1.1 400 Bad Request

").await;
        return Ok(());
    }
    let host = hp[0].to_string();
    let port: u16 = hp[1].parse().unwrap_or(443);

    let mut header_buf = Vec::new();
    let mut tmp = [0u8; 4096];
    loop {
        let n = sock.read(&mut tmp).await?;
        if n == 0 { return Ok(()); }
        header_buf.extend_from_slice(&tmp[..n]);
        if header_buf.windows(4).any(|w| w == b"

") { break; }
        if header_buf.len() > 65536 {
            let _ = sock.write_all(
                b"HTTP/1.1 431 Request Header Fields Too Large

").await;
            return Ok(());
        }
    }

    let header_str = String::from_utf8_lossy(&header_buf);
    let mut token_val = String::new();
    let mut jump_val: Option<String> = None;
    for line in header_str.lines() {
        let lower = line.to_lowercase();
        if lower.starts_with("x-proxy-token:") {
            token_val = line["x-proxy-token:".len()..].trim().to_string();
        } else if lower.starts_with("authorization:") {
            let val = line["authorization:".len()..].trim();
            if let Some(rest) = val.strip_prefix("Bearer ") {
                token_val = rest.to_string();
            }
        } else if lower.starts_with("x-jump-proxy:") {
            jump_val = Some(line["x-jump-proxy:".len()..].trim().to_string());
        }
    }

    let auth_pass = match &state.cli.proxy_token {
        Some(expected) => timed_eq(token_val.as_bytes(), expected.as_bytes()),
        None => state.cli.allow_open,
    };
    if !auth_pass {
        let _ = sock.write_all(
            b"HTTP/1.1 407 Proxy Authentication Required

").await;
        return Ok(());
    }

    let jump = jump_val.as_deref().and_then(parse_jump_proxy_str);

    let upstream: Box<dyn AsyncReadWrite> = match &jump {
        Some(jp) if jp.scheme == "http" || jp.scheme == "https" => {
            match connect_via_http_proxy(&jp.host, jp.port, &host, port).await {
                Ok(s) => Box::new(s),
                Err(_) => {
                    let _ = sock.write_all(b"HTTP/1.1 502 Bad Gateway

").await;
                    return Ok(());
                }
            }
        }
        Some(jp) if jp.scheme == "socks5" || jp.scheme == "socks5h" => {
            use tokio_socks::tcp::Socks5Stream;
            match Socks5Stream::connect(
                (&jp.host as &str, jp.port), (&host as &str, port)).await
            {
                Ok(s) => Box::new(s),
                Err(_) => {
                    let _ = sock.write_all(b"HTTP/1.1 502 Bad Gateway

").await;
                    return Ok(());
                }
            }
        }
        Some(jp) => {
            let _ = sock.write_all(b"HTTP/1.1 502 Bad Gateway

").await;
            return Err(format!("unsupported proxy scheme: {}", jp.scheme).into());
        }
        None => match TcpStream::connect((host.as_str(), port)).await {
            Ok(s) => Box::new(s),
            Err(_) => {
                let _ = sock.write_all(b"HTTP/1.1 502 Bad Gateway

").await;
                return Ok(());
            }
        },
    };

    if sock.write_all(b"HTTP/1.1 200 Connection Established

").await.is_err() {
        return Ok(());
    }

    let (mut cr, mut cw) = tokio::io::split(sock);
    let (mut ur, mut uw) = tokio::io::split(upstream);
    let c2u = tokio::io::copy(&mut cr, &mut uw);
    let u2c = tokio::io::copy(&mut ur, &mut cw);
    let _ = tokio::try_join!(c2u, u2c);
    Ok(())
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    // 安装 rustls 的默认加密 provider (ring)，否则运行时会 panic
    let _ = tokio_rustls::rustls::crypto::ring::default_provider().install_default();

    let _ = dotenvy::from_filename(".env.local");
    let _ = dotenvy::dotenv();

    let cli = Cli::parse();
    let tls_config = create_tls_config();

    let reqwest_client = reqwest::Client::builder()
        .connect_timeout(Duration::from_secs(30))
        .pool_idle_timeout(Duration::from_secs(90))
        .http1_title_case_headers()
        .build()?;

    let state = Arc::new(AppState { cli: cli.clone(), tls_config, reqwest_client });
    let addr: SocketAddr = format!("0.0.0.0:{}", cli.port).parse()?;
    let listener = TcpListener::bind(addr).await?;

    println!("[cline2api egress] Rust proxy listening :{}  mode={}", cli.port, cli.mode);
    println!("[cline2api egress] token: {}",
        if cli.proxy_token.is_some() { "configured" }
        else { "EMPTY (open mode disabled by default)" });

    loop {
        let (mut stream, _peer) = listener.accept().await?;
        let state = state.clone();
        tokio::spawn(async move {
            let mut buf = [0u8; 1024];
            let n = match stream.peek(&mut buf).await {
                Ok(n) => n, Err(_) => return,
            };
            if n == 0 { return; }

            let req_line_end = match buf[..n].windows(2).position(|w| w == b"
") {
                Some(p) => p, None => n,
            };
            let first_line = match std::str::from_utf8(&buf[..req_line_end]) {
                Ok(s) => s, Err(_) => return,
            };

            if first_line.starts_with("CONNECT ") {
                let mut discard = vec![0u8; req_line_end + 2];
                let _ = stream.read_exact(&mut discard).await;
                let _ = handle_connect_tunnel(stream, first_line, state).await;
            } else {
                let io = TokioIo::new(stream);
                let svc = service_fn(move |req: Request<Body>| {
                    let state = state.clone();
                    async move { handle_request(req, state).await }
                });
                let _ = hyper::server::conn::http1::Builder::new()
                    .serve_connection(io, svc)
                    .await;
            }
        });
    }
}
