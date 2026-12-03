//! The accept loop's limits (`http::serve` with `http::ServeLimits`): header read time, idle
//! keep-alive time, the connection cap and shutdown. No database: a small router built here,
//! spoken to over raw TCP. "Cut" means the server closed the connection (a read returns 0 or
//! fails).

use axum::Router;
use axum::extract::Request;
use axum::routing::get;
use netis_usage_rs::http::{self, ServeLimits};
use std::io;
use std::net::SocketAddr;
use std::sync::Arc;
use std::time::{Duration, Instant};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWriteExt};
use tokio::net::{TcpListener, TcpSocket, TcpStream};
use tokio::sync::{Notify, oneshot};
use tokio::task::JoinHandle;
use tokio::time::timeout;

/// `GET /ping` → 200 `pong`; `GET /slow?ms=N` → signals `started` (the request is running),
/// sleeps N ms, then 200 `slept`.
fn app(started: Arc<Notify>) -> Router {
    Router::new()
        .route("/ping", get(|| async { "pong" }))
        .route(
            "/slow",
            get(move |req: Request| slow(req, Arc::clone(&started))),
        )
}

async fn slow(req: Request, started: Arc<Notify>) -> &'static str {
    let ms = req
        .uri()
        .query()
        .and_then(|q| q.strip_prefix("ms="))
        .and_then(|v| v.parse().ok())
        .unwrap_or(0);
    started.notify_one();
    tokio::time::sleep(Duration::from_millis(ms)).await;
    "slept"
}

fn limits(header_read_ms: u64, idle_ms: u64, max_connections: usize, grace_ms: u64) -> ServeLimits {
    ServeLimits {
        header_read: Duration::from_millis(header_read_ms),
        idle: Duration::from_millis(idle_ms),
        max_connections,
        grace: Duration::from_millis(grace_ms),
    }
}

struct Server {
    addr: SocketAddr,
    stop: Option<oneshot::Sender<()>>,
    task: JoinHandle<io::Result<()>>,
    slow_started: Arc<Notify>,
}

async fn start(limits: ServeLimits) -> Server {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr = listener.local_addr().unwrap();
    let (stop, stopped) = oneshot::channel::<()>();
    let slow_started = Arc::new(Notify::new());
    let task = tokio::spawn(http::serve(
        listener,
        app(Arc::clone(&slow_started)),
        async move {
            let _ = stopped.await;
        },
        limits,
    ));
    Server {
        addr,
        stop: Some(stop),
        task,
        slow_started,
    }
}

impl Server {
    async fn connect(&self) -> TcpStream {
        TcpStream::connect(self.addr).await.expect("connect")
    }

    /// Waits until a `/slow` request has reached its handler: the connection was accepted and
    /// the request is running (no guess at how long that takes on a slow runner).
    async fn slow_started(&self) {
        timeout(Duration::from_secs(30), self.slow_started.notified())
            .await
            .expect("the /slow request reached its handler");
    }

    fn signal_stop(&mut self) {
        if let Some(stop) = self.stop.take() {
            let _ = stop.send(());
        }
    }

    /// Signals the stop and waits for `serve` to end with `Ok` within `within`.
    async fn stop_within(&mut self, within: Duration) {
        self.signal_stop();
        timeout(within, &mut self.task)
            .await
            .unwrap_or_else(|_| panic!("serve did not end within {within:?}"))
            .expect("serve task")
            .expect("serve ends with Ok");
    }
}

struct Response {
    status: u16,
    head: String,
    body: Vec<u8>,
}

impl Response {
    fn text(&self) -> String {
        String::from_utf8_lossy(&self.body).into_owned()
    }

    fn closes(&self) -> bool {
        self.head
            .lines()
            .any(|l| l.eq_ignore_ascii_case("connection: close"))
    }
}

async fn send_get(stream: &mut TcpStream, path: &str) {
    stream
        .write_all(format!("GET {path} HTTP/1.1\r\nHost: t\r\n\r\n").as_bytes())
        .await
        .expect("write request");
}

/// Reads one response with a `Content-Length` body (the router's bodies are all sized).
async fn read_response(stream: &mut TcpStream) -> io::Result<Response> {
    let mut buf = Vec::new();
    let mut chunk = [0u8; 1024];
    let head_end = loop {
        if let Some(i) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
            break i + 4;
        }
        let n = stream.read(&mut chunk).await?;
        if n == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        buf.extend_from_slice(&chunk[..n]);
    };
    let head = String::from_utf8_lossy(&buf[..head_end]).into_owned();
    let status = head
        .split(' ')
        .nth(1)
        .and_then(|s| s.parse().ok())
        .expect("status line");
    let len: usize = head
        .lines()
        .find_map(|l| {
            let (k, v) = l.split_once(':')?;
            k.eq_ignore_ascii_case("content-length")
                .then(|| v.trim().parse().ok())?
        })
        .unwrap_or(0);
    let mut body = buf[head_end..].to_vec();
    while body.len() < len {
        let n = stream.read(&mut chunk).await?;
        if n == 0 {
            return Err(io::ErrorKind::UnexpectedEof.into());
        }
        body.extend_from_slice(&chunk[..n]);
    }
    Ok(Response { status, head, body })
}

async fn fetch(stream: &mut TcpStream, path: &str) -> Response {
    send_get(stream, path).await;
    timeout(Duration::from_secs(5), read_response(stream))
        .await
        .expect("response within 5 s")
        .expect("response")
}

/// True when the server closes the connection within `within`. Bytes that arrive meanwhile are
/// ignored (none are expected).
async fn closed_within(stream: &mut (impl AsyncRead + Unpin), within: Duration) -> bool {
    let mut buf = [0u8; 256];
    timeout(within, async {
        loop {
            match stream.read(&mut buf).await {
                Ok(0) | Err(_) => return,
                Ok(_) => {}
            }
        }
    })
    .await
    .is_ok()
}

/// No timer fires early, so a cut sooner than this was not the limit under test. `t0` is taken
/// before the connection (or the request) that starts the server's timer, so the bound holds
/// however late the test task runs.
const NOT_BEFORE: Duration = Duration::from_millis(250);

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn silent_connection_is_cut_at_header_read_limit() {
    let mut srv = start(limits(300, 5000, 8, 2000)).await;
    let t0 = Instant::now();
    let mut s = srv.connect().await;
    assert!(
        closed_within(&mut s, Duration::from_secs(2)).await,
        "a connection that sends nothing must be cut"
    );
    assert!(t0.elapsed() >= NOT_BEFORE, "cut after {:?}", t0.elapsed());
    srv.stop_within(Duration::from_secs(2)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn partial_header_is_cut_at_header_read_limit() {
    let mut srv = start(limits(300, 5000, 8, 2000)).await;
    let t0 = Instant::now();
    let mut s = srv.connect().await;
    s.write_all(b"GET /ping HTTP/1.1\r\nHost: t\r\n")
        .await
        .unwrap();
    assert!(
        closed_within(&mut s, Duration::from_secs(2)).await,
        "a header that never ends must be cut"
    );
    assert!(t0.elapsed() >= NOT_BEFORE, "cut after {:?}", t0.elapsed());
    srv.stop_within(Duration::from_secs(2)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn trickled_header_is_cut_at_header_read_limit() {
    let mut srv = start(limits(300, 5000, 8, 2000)).await;
    let t0 = Instant::now();
    let (mut rd, mut wr) = srv.connect().await.into_split();
    // 46 bytes at one per 100 ms would take 4.6 s: each byte arrives well inside the limit, so
    // only a limit on the whole header can cut this in time.
    let trickle = tokio::spawn(async move {
        for b in b"GET /ping HTTP/1.1\r\nHost: t\r\nX-Slow: abcdefgh\r\n\r\n" {
            if wr.write_all(&[*b]).await.is_err() {
                return;
            }
            tokio::time::sleep(Duration::from_millis(100)).await;
        }
    });
    assert!(
        closed_within(&mut rd, Duration::from_secs(2)).await,
        "a header sent one byte at a time must be cut"
    );
    assert!(t0.elapsed() >= NOT_BEFORE, "cut after {:?}", t0.elapsed());
    trickle.abort();
    srv.stop_within(Duration::from_secs(2)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn idle_keep_alive_connection_is_cut_at_idle_limit() {
    // idle 600 ms: room for a slow runner between accept and the request, still well under 2 s
    let mut srv = start(limits(5000, 600, 8, 2000)).await;
    let mut s = srv.connect().await;
    let t0 = Instant::now();
    let r = fetch(&mut s, "/ping").await;
    assert_eq!((r.status, r.text().as_str()), (200, "pong"));
    assert!(
        !r.closes(),
        "the connection must stay open after the response"
    );
    // The header limit is 5 s, so only the idle limit can cut within 2 s.
    assert!(
        closed_within(&mut s, Duration::from_secs(2)).await,
        "an idle keep-alive connection must be cut"
    );
    assert!(t0.elapsed() >= NOT_BEFORE, "cut after {:?}", t0.elapsed());
    srv.stop_within(Duration::from_secs(2)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn keep_alive_second_request_still_works() {
    // the idle limit is on (this test does not measure it), with room for a slow runner
    let mut srv = start(limits(5000, 1000, 8, 2000)).await;
    let mut s = srv.connect().await;
    let first = fetch(&mut s, "/ping").await;
    assert_eq!((first.status, first.text().as_str()), (200, "pong"));
    tokio::time::sleep(Duration::from_millis(100)).await;
    let second = fetch(&mut s, "/ping").await;
    assert_eq!((second.status, second.text().as_str()), (200, "pong"));
    srv.stop_within(Duration::from_secs(2)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn long_request_is_not_cut_by_idle_limit() {
    // the request (1.5 s) runs longer than the idle limit (1 s)
    let mut srv = start(limits(5000, 1000, 8, 2000)).await;
    let mut s = srv.connect().await;
    let r = fetch(&mut s, "/slow?ms=1500").await;
    assert_eq!((r.status, r.text().as_str()), (200, "slept"));
    // A running request is not idle: the idle limit must not even end keep-alive under it.
    assert!(!r.closes(), "keep-alive was ended during the request");
    srv.stop_within(Duration::from_secs(2)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn connection_cap_queues_extra_connections() {
    let mut srv = start(limits(5000, 5000, 2, 2000)).await;
    let first = srv.connect().await;
    let _second = srv.connect().await;
    tokio::time::sleep(Duration::from_millis(200)).await;
    let mut third = srv.connect().await;
    send_get(&mut third, "/ping").await;
    assert!(
        timeout(Duration::from_millis(300), read_response(&mut third))
            .await
            .is_err(),
        "a third connection was served while two held both slots"
    );
    drop(first);
    let r = timeout(Duration::from_secs(2), read_response(&mut third))
        .await
        .expect("the third connection is served once a slot is free")
        .expect("response");
    assert_eq!((r.status, r.text().as_str()), (200, "pong"));
    srv.stop_within(Duration::from_secs(2)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn unread_pipelined_client_does_not_hold_a_slot() {
    let mut srv = start(limits(300, 300, 1, 2000)).await;
    // A small receive window and requests pipelined without ever reading: once the responses fill
    // both sides' buffers the server's writes stop mid-response and it reads no further.
    let socket = TcpSocket::new_v4().unwrap();
    socket.set_recv_buffer_size(4096).unwrap();
    let (_unread, mut wr) = socket.connect(srv.addr).await.unwrap().into_split();
    let writer = tokio::spawn(async move {
        let chunk = b"GET /ping HTTP/1.1\r\nHost: t\r\n\r\n".repeat(64);
        while wr.write_all(&chunk).await.is_ok() {}
    });
    // That connection holds the only slot; this one waits in the OS queue until it is dropped.
    let mut second = srv.connect().await;
    send_get(&mut second, "/ping").await;
    // ~0.6 s here; a Linux runner's larger send buffers take longer to fill (generous bound)
    let r = timeout(Duration::from_secs(30), read_response(&mut second))
        .await
        .expect("the stalled connection must give up its slot")
        .expect("response");
    assert_eq!((r.status, r.text().as_str()), (200, "pong"));
    timeout(Duration::from_secs(5), writer)
        .await
        .expect("the server closed the stalled connection")
        .unwrap();
    // nothing left that could make shutdown wait out the 2 s grace
    srv.stop_within(Duration::from_secs(1)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn shutdown_waits_for_running_request() {
    let mut srv = start(limits(5000, 5000, 8, 5000)).await;
    let mut s = srv.connect().await;
    send_get(&mut s, "/slow?ms=2000").await;
    srv.slow_started().await;
    srv.signal_stop();
    tokio::time::sleep(Duration::from_millis(300)).await;
    assert!(
        !srv.task.is_finished(),
        "serve must wait for the running request"
    );
    let r = timeout(Duration::from_secs(10), read_response(&mut s))
        .await
        .expect("the running request is answered")
        .expect("response");
    assert_eq!((r.status, r.text().as_str()), (200, "slept"));
    srv.stop_within(Duration::from_secs(2)).await;
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn shutdown_cuts_off_after_grace() {
    let mut srv = start(limits(5000, 5000, 8, 300)).await;
    let mut s = srv.connect().await;
    send_get(&mut s, "/slow?ms=10000").await;
    srv.slow_started().await;
    srv.stop_within(Duration::from_secs(2)).await;
    assert!(
        closed_within(&mut s, Duration::from_secs(1)).await,
        "the request still running after the grace period must be cut"
    );
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn idle_connections_do_not_hold_shutdown() {
    let mut srv = start(limits(5000, 5000, 8, 5000)).await;
    let mut kept = srv.connect().await;
    let r = fetch(&mut kept, "/ping").await;
    assert_eq!(r.status, 200);
    let mut fresh = srv.connect().await;
    tokio::time::sleep(Duration::from_millis(100)).await;
    srv.stop_within(Duration::from_secs(1)).await;
    assert!(closed_within(&mut kept, Duration::from_secs(1)).await);
    assert!(closed_within(&mut fresh, Duration::from_secs(1)).await);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 2)]
async fn no_new_connections_after_shutdown() {
    let mut srv = start(limits(5000, 5000, 8, 5000)).await;
    // a running request keeps serve alive after the stop signal
    let mut running = srv.connect().await;
    send_get(&mut running, "/slow?ms=3000").await;
    srv.slow_started().await;
    srv.signal_stop();
    // time for the accept loop to see the signal and close the listener
    tokio::time::sleep(Duration::from_millis(500)).await;
    assert!(!srv.task.is_finished());
    // Refused (Windows takes about 2 s to say so), or accepted by nobody and closed unanswered.
    if let Ok(Ok(mut late)) = timeout(Duration::from_secs(5), TcpStream::connect(srv.addr)).await {
        let _ = late
            .write_all(b"GET /ping HTTP/1.1\r\nHost: t\r\n\r\n")
            .await;
        let mut buf = [0u8; 64];
        match timeout(Duration::from_secs(3), late.read(&mut buf)).await {
            Ok(Ok(0)) | Ok(Err(_)) => {}
            Ok(Ok(n)) => panic!(
                "a new connection was served after the stop signal: {:?}",
                String::from_utf8_lossy(&buf[..n])
            ),
            Err(_) => panic!("a new connection was left open after the stop signal"),
        }
    }
    let r = timeout(Duration::from_secs(10), read_response(&mut running))
        .await
        .expect("the running request is answered")
        .expect("response");
    assert_eq!((r.status, r.text().as_str()), (200, "slept"));
    srv.stop_within(Duration::from_secs(2)).await;
}
