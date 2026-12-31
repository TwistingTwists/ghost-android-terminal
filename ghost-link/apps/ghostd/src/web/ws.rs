//! Authenticated WebSocket bridge onto the framed Ghost Link terminal protocol.
//!
//! WebSocket message boundaries are not frame boundaries: binary messages are
//! concatenated into the same byte stream `handle` reads, and outbound frames
//! are chopped into bounded binary messages the browser reassembles.
use super::{AppState, auth, origin, text};
use axum::{
    body::Bytes,
    extract::{
        FromRequestParts, Request, State,
        ws::{Message, WebSocket, WebSocketUpgrade},
    },
    http::StatusCode,
    response::{IntoResponse, Response},
};
use futures_util::{
    SinkExt, StreamExt,
    stream::{SplitSink, SplitStream},
};
use std::time::Duration;
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt, DuplexStream},
    time::timeout,
};

pub(crate) const MAX_WS_INBOUND: usize = 128 * 1024;
const IO_CAPACITY: usize = 64 * 1024;
const OUTBOUND_CHUNK: usize = 32 * 1024;
const SEND_TIMEOUT: Duration = Duration::from_secs(15);
const CLOSE_TIMEOUT: Duration = Duration::from_secs(1);
const DRAIN_TIMEOUT: Duration = Duration::from_secs(2);

pub(crate) async fn upgrade(State(app): State<AppState>, request: Request) -> Response {
    let (mut parts, _body) = request.into_parts();
    if let Err(failure) = origin::check_cross_origin(&parts.headers, &app.hosts) {
        return text(StatusCode::FORBIDDEN, failure.message());
    }
    let Some(peer) = auth::authenticate(&parts.headers) else {
        return text(StatusCode::UNAUTHORIZED, "Browser is not paired");
    };
    // Trust check and revocation watch must be captured under one lock so a
    // revoke racing the upgrade cannot leave the socket without a watch.
    let Some(revoke) = app
        .state
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
        .trusted_watch(&peer)
    else {
        return text(StatusCode::FORBIDDEN, "Device not authorized");
    };
    let Ok(permit) = app.ws_slots.clone().try_acquire_owned() else {
        return text(StatusCode::SERVICE_UNAVAILABLE, "Too many web connections");
    };
    let upgrade: WebSocketUpgrade =
        match WebSocketUpgrade::from_request_parts(&mut parts, &app).await {
            Ok(upgrade) => upgrade,
            Err(rejection) => return rejection.into_response(),
        };
    let state = app.state.clone();
    upgrade
        .max_message_size(MAX_WS_INBOUND)
        .max_frame_size(MAX_WS_INBOUND)
        .on_upgrade(move |socket| async move {
            let _permit = permit;
            serve_socket(socket, state, peer, revoke).await;
        })
}

async fn serve_socket(
    socket: WebSocket,
    state: crate::State,
    peer: String,
    mut revoke: tokio::sync::watch::Receiver<bool>,
) {
    let (sink, stream) = socket.split();
    let (in_tx, in_rx) = tokio::io::duplex(IO_CAPACITY);
    let (out_tx, out_rx) = tokio::io::duplex(IO_CAPACITY);
    let reader = tokio::spawn(read_side(stream, in_tx));
    let mut writer = tokio::spawn(write_side(sink, out_rx));
    let mut run = Box::pin(crate::run(
        state,
        peer,
        String::new(),
        Box::new(in_rx),
        Box::new(out_tx),
    ));
    tokio::select! {
        biased;
        _ = revoke.changed() => {}
        _ = run.as_mut() => {}
    }
    drop(run);
    if timeout(DRAIN_TIMEOUT, &mut writer).await.is_err() {
        writer.abort();
        let _ = writer.await;
    }
    reader.abort();
    let _ = reader.await;
}

async fn read_side(mut stream: SplitStream<WebSocket>, mut input: DuplexStream) {
    while let Some(message) = stream.next().await {
        match message {
            Ok(Message::Binary(bytes)) => {
                if bytes.is_empty() {
                    continue;
                }
                if bytes.len() > MAX_WS_INBOUND || input.write_all(&bytes).await.is_err() {
                    break;
                }
            }
            // Tungstenite queues the matching Pong and flushes it on the next
            // read poll; polling again immediately below sends it promptly.
            Ok(Message::Ping(_) | Message::Pong(_)) => {}
            Ok(Message::Text(_) | Message::Close(_)) | Err(_) => break,
        }
    }
    let _ = input.shutdown().await;
}

async fn write_side(mut sink: SplitSink<WebSocket, Message>, mut output: DuplexStream) {
    let mut buffer = vec![0u8; OUTBOUND_CHUNK];
    loop {
        match output.read(&mut buffer).await {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                let message = Message::Binary(Bytes::copy_from_slice(&buffer[..n]));
                if !matches!(timeout(SEND_TIMEOUT, sink.send(message)).await, Ok(Ok(()))) {
                    break;
                }
            }
        }
    }
    let _ = timeout(CLOSE_TIMEOUT, sink.send(Message::Close(None))).await;
    let _ = timeout(CLOSE_TIMEOUT, sink.close()).await;
}
