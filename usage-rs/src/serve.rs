//! The accept loop behind [`crate::http::serve`]. `axum::serve` builds its hyper connections
//! without a timer, which silently turns hyper's header read limit off, and it has neither an idle
//! limit nor a connection cap, so a client on the LAN could hold connections for as long as it
//! liked. This loop builds every connection itself; the router (routes, layers, responses) is the
//! same.
//!
//! - Header read: hyper's `header_read_timeout` on a tokio timer. It runs from the connection's
//!   start, and again from the end of each response, until a whole request head has arrived;
//!   bytes that trickle in do not restart it.
//! - Idle: a connection with no request running whose socket has moved no bytes for `idle` gets
//!   hyper's graceful shutdown, which closes a connection between requests at once and never cuts
//!   a request. A connection that graceful shutdown cannot close — stuck mid-response because the
//!   client stopped reading — is dropped (socket closed) once it stays silent for another `idle`.
//!   A running request is never cut: it ends within the router's 60-second limit, and writing its
//!   response moves bytes.
//! - Cap: at most `max_connections` connections at once. A slot is taken before `accept`, so when
//!   all are in use new connections wait in the operating system's queue; the first wait logs one
//!   warning, repeated only after a slot was found free again.
//! - Shutdown: stop accepting (the listener is closed), ask every connection to finish
//!   gracefully, wait at most `grace`, then cut whatever still runs.

use crate::log;
use axum::Router;
use hyper::body::Incoming;
use hyper::server::conn::http1;
use hyper::service::Service as _;
use hyper_util::rt::{TokioIo, TokioTimer};
use hyper_util::service::TowerToHyperService;
use std::future::Future;
use std::io;
use std::pin::{Pin, pin};
use std::sync::Arc;
use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::task::{Context, Poll};
use std::time::Duration;
use tokio::io::{AsyncRead, AsyncWrite, ReadBuf};
use tokio::net::{TcpListener, TcpStream};
use tokio::sync::{OwnedSemaphorePermit, Semaphore, watch};
use tokio::task::JoinSet;
use tokio::time::Instant;

/// The connection limits of [`serve`].
#[derive(Clone, Copy, Debug)]
pub struct ServeLimits {
    /// Time allowed for a whole request head, counted from the connection's start or from the end
    /// of the previous response.
    pub header_read: Duration,
    /// A connection with no request running and no bytes moved for this long is asked to close
    /// (graceful shutdown), and dropped if it is still silent after another `idle`.
    pub idle: Duration,
    /// Connections served at once; further ones wait until one ends.
    pub max_connections: usize,
    /// After the stop signal, how long running requests may take to finish.
    pub grace: Duration,
}

impl ServeLimits {
    /// The limits the service runs with.
    pub const PRODUCTION: ServeLimits = ServeLimits {
        header_read: Duration::from_secs(30),
        idle: Duration::from_secs(60),
        max_connections: 64,
        grace: Duration::from_secs(10),
    };
}

/// The pause after a failed `accept` (e.g. out of file handles) before the next try.
const ACCEPT_RETRY: Duration = Duration::from_millis(100);

/// Serves until `shutdown` completes, then stops accepting and lets running requests finish for
/// at most `limits.grace`. Always ends with `Ok`; an `accept` error is logged and retried.
pub async fn serve(
    listener: TcpListener,
    app: Router,
    shutdown: impl Future<Output = ()> + Send + 'static,
    limits: ServeLimits,
) -> io::Result<()> {
    let mut shutdown = pin!(shutdown);
    let (stop_tx, stop_rx) = watch::channel(false);
    let slots = Arc::new(Semaphore::new(limits.max_connections));
    let mut connections = JoinSet::new();
    let mut at_limit = false;
    loop {
        // Ended connections gave their slot back already; this only empties the set.
        while connections.try_join_next().is_some() {}
        let slot = match Arc::clone(&slots).try_acquire_owned() {
            Ok(slot) => {
                at_limit = false;
                slot
            }
            Err(_) => {
                if !at_limit {
                    at_limit = true;
                    log::warn(&format!(
                        "connection limit reached ({}) — new connections wait",
                        limits.max_connections
                    ));
                }
                tokio::select! {
                    slot = Arc::clone(&slots).acquire_owned() => match slot {
                        Ok(slot) => slot,
                        Err(_) => break, // the semaphore is never closed
                    },
                    () = &mut shutdown => break,
                }
            }
        };
        let stream = tokio::select! {
            accepted = listener.accept() => match accepted {
                Ok((stream, _)) => stream,
                Err(e) => {
                    log::warn(&format!("accept failed ({}) — retrying", e.kind()));
                    tokio::select! {
                        () = tokio::time::sleep(ACCEPT_RETRY) => continue,
                        () = &mut shutdown => break,
                    }
                }
            },
            () = &mut shutdown => break,
        };
        connections.spawn(serve_connection(
            stream,
            app.clone(),
            limits,
            stop_rx.clone(),
            slot,
        ));
    }
    drop(listener);
    let _ = stop_tx.send(true);
    let drained = tokio::time::timeout(limits.grace, async {
        while connections.join_next().await.is_some() {}
    })
    .await;
    if drained.is_err() {
        connections.shutdown().await;
        log::warn("shutdown: requests still running after the grace period were cut off");
    }
    Ok(())
}

/// One connection, from accept to close. `_slot` is given back when this ends (or is aborted).
async fn serve_connection(
    stream: TcpStream,
    app: Router,
    limits: ServeLimits,
    mut stop: watch::Receiver<bool>,
    _slot: OwnedSemaphorePermit,
) {
    let activity = Arc::new(Activity::new());
    let io = TokioIo::new(Tracked {
        inner: stream,
        activity: Arc::clone(&activity),
    });
    let router = TowerToHyperService::new(app);
    let requests = Arc::clone(&activity);
    let service = hyper::service::service_fn(move |req: hyper::Request<Incoming>| {
        let response = router.call(req);
        let requests = Arc::clone(&requests);
        async move {
            // Counted from the first poll, not from the service call: hyper drives the returned
            // future only while it may write a response, so a request it has handed over but does
            // not drive can never make a stalled connection look busy.
            let running = Running::start(&requests);
            let response = response.await;
            drop(running);
            response
        }
    });
    let mut builder = http1::Builder::new();
    builder
        .timer(TokioTimer::new())
        .header_read_timeout(limits.header_read)
        .keep_alive(true);
    let mut conn = pin!(builder.serve_connection(io, service));
    let mut idle_check = pin!(tokio::time::sleep(limits.idle));
    // graceful shutdown asked for (stop signal or idle limit)
    let mut closing = false;
    // the idle limit already asked once; the next quiet `idle` drops the connection
    let mut idle_asked = false;
    loop {
        tokio::select! {
            // The connection first: a request whose bytes are already in the socket is read and
            // counted as running before the idle check looks.
            biased;
            // An error (header read limit, reset by the client, ...) only ends this connection.
            _ = conn.as_mut() => return,
            _ = stop.wait_for(|stopped| *stopped), if !closing => {
                closing = true;
                conn.as_mut().graceful_shutdown();
            }
            () = idle_check.as_mut() => match activity.quiet_since() {
                Some(since) if since + limits.idle <= Instant::now() => {
                    if idle_asked {
                        // Graceful shutdown closes a connection between requests at once, so this
                        // one is stuck (a response the client stopped reading, or a first request
                        // head that never ends): drop it, which closes the socket.
                        return;
                    }
                    idle_asked = true;
                    if !closing {
                        closing = true;
                        conn.as_mut().graceful_shutdown();
                    }
                    idle_check.as_mut().reset(Instant::now() + limits.idle);
                }
                Some(since) => idle_check.as_mut().reset(since + limits.idle),
                // a request is running: look again a full `idle` from now
                None => idle_check.as_mut().reset(Instant::now() + limits.idle),
            },
        }
    }
}

/// What the idle check of one connection needs: when bytes last moved on the socket (or a request
/// last ended) and how many requests are running.
struct Activity {
    origin: Instant,
    /// Nanoseconds after `origin`.
    last: AtomicU64,
    running: AtomicUsize,
}

impl Activity {
    fn new() -> Activity {
        Activity {
            origin: Instant::now(),
            last: AtomicU64::new(0),
            running: AtomicUsize::new(0),
        }
    }

    fn touch(&self) {
        let nanos = u64::try_from(self.origin.elapsed().as_nanos()).unwrap_or(u64::MAX);
        self.last.store(nanos, Ordering::SeqCst);
    }

    /// Since when the connection has been quiet; `None` while a request is running.
    fn quiet_since(&self) -> Option<Instant> {
        if self.running.load(Ordering::SeqCst) > 0 {
            return None;
        }
        Some(self.origin + Duration::from_nanos(self.last.load(Ordering::SeqCst)))
    }
}

/// Counts a request as running from the first poll of its response future until the response is
/// ready (the response is then written to the socket, which counts as activity).
struct Running(Arc<Activity>);

impl Running {
    fn start(activity: &Arc<Activity>) -> Running {
        activity.running.fetch_add(1, Ordering::SeqCst);
        Running(Arc::clone(activity))
    }
}

impl Drop for Running {
    fn drop(&mut self) {
        self.0.touch();
        self.0.running.fetch_sub(1, Ordering::SeqCst);
    }
}

/// The socket, noting every read or write that moved bytes.
struct Tracked {
    inner: TcpStream,
    activity: Arc<Activity>,
}

impl AsyncRead for Tracked {
    fn poll_read(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let this = self.get_mut();
        let before = buf.filled().len();
        let polled = Pin::new(&mut this.inner).poll_read(cx, buf);
        if buf.filled().len() > before {
            this.activity.touch();
        }
        polled
    }
}

impl AsyncWrite for Tracked {
    fn poll_write(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        data: &[u8],
    ) -> Poll<io::Result<usize>> {
        let this = self.get_mut();
        let polled = Pin::new(&mut this.inner).poll_write(cx, data);
        if matches!(polled, Poll::Ready(Ok(n)) if n > 0) {
            this.activity.touch();
        }
        polled
    }

    fn poll_write_vectored(
        self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        bufs: &[io::IoSlice<'_>],
    ) -> Poll<io::Result<usize>> {
        let this = self.get_mut();
        let polled = Pin::new(&mut this.inner).poll_write_vectored(cx, bufs);
        if matches!(polled, Poll::Ready(Ok(n)) if n > 0) {
            this.activity.touch();
        }
        polled
    }

    fn is_write_vectored(&self) -> bool {
        self.inner.is_write_vectored()
    }

    fn poll_flush(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.get_mut().inner).poll_flush(cx)
    }

    fn poll_shutdown(self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut self.get_mut().inner).poll_shutdown(cx)
    }
}
