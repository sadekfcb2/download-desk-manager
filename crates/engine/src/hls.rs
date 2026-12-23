//! HLS (.m3u8) video streams: download every part with adaptive concurrency,
//! lock-free live chunk progress, header fallbacks, disguised-segment cleanup,
//! AES-128 decryption, optional separate audio track merge, and buffered assembly.
//!
//! DRM protected streams (SAMPLE-AES, Widevine, FairPlay...) are refused on
//! purpose. Live streams (no #EXT-X-ENDLIST / #EXT-X-PLAYLIST-TYPE:VOD) are refused too.

use crate::http::{http_status_of, is_network_error, origin_of, request, ConnGuard, HttpStatus, NetDrop, Progress, SendOrdered, Shared};
use crate::http_download::Cancelled;
use crate::m3u8::{best_master, is_m3u8_text, parse_media, MediaPlaylist};
use crate::model::{RequestHeaders, Step};
use anyhow::{anyhow, bail, Context};
use std::collections::HashMap;
use std::io::Write;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, AtomicU8, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::Semaphore;
use tokio::task::JoinSet;
use tokio_util::sync::CancellationToken;

/// Maximum time to wait for response headers from a streaming CDN.
const CONNECT_TIMEOUT: Duration = Duration::from_secs(20);
/// Maximum time to wait between body chunks on a single segment.
const CHUNK_TIMEOUT: Duration = Duration::from_secs(20);

#[derive(Clone)]
pub struct HlsJob {
    pub url: String,
    pub headers: RequestHeaders,
    pub user_agent: String,
    /// final output file (written as .sgpart first by the caller)
    pub output: PathBuf,
    pub temp_dir: PathBuf,
    pub connections: u32,
    pub retries: u32,
    pub limiter: Arc<crate::limiter::SpeedLimiter>,
    /// only the parts that play between these seconds ("Download a part")
    pub clip: Option<(f64, f64)>,
}

/// Subtract `n` saturating at 0 without deprecated `fetch_update`.
fn atomic_sub_sat(a: &AtomicU64, n: u64) {
    if n == 0 {
        return;
    }
    let mut cur = a.load(Ordering::Relaxed);
    loop {
        let next = cur.saturating_sub(n);
        match a.compare_exchange_weak(cur, next, Ordering::Relaxed, Ordering::Relaxed) {
            Ok(_) => break,
            Err(actual) => cur = actual,
        }
    }
}

/// Tracks in-flight bytes for one streaming segment attempt; rolls back
/// `progress.bytes` and `in_flight` automatically if the attempt fails or cancels.
struct InFlightGuard<'a> {
    progress: &'a Progress,
    in_flight: &'a AtomicU64,
    added: u64,
    committed: bool,
}

impl<'a> InFlightGuard<'a> {
    fn new(progress: &'a Progress, in_flight: &'a AtomicU64) -> Self {
        Self { progress, in_flight, added: 0, committed: false }
    }
    fn add(&mut self, n: u64) {
        if n == 0 {
            return;
        }
        self.added += n;
        self.progress.bytes.fetch_add(n, Ordering::Relaxed);
        self.in_flight.fetch_add(n, Ordering::Relaxed);
        self.progress.online();
    }
    fn commit(mut self) -> u64 {
        self.committed = true;
        atomic_sub_sat(self.in_flight, self.added);
        self.added
    }
}

impl Drop for InFlightGuard<'_> {
    fn drop(&mut self) {
        if !self.committed && self.added > 0 {
            atomic_sub_sat(&self.progress.bytes, self.added);
            atomic_sub_sat(self.in_flight, self.added);
        }
    }
}

/// Live lock-free progress estimator for HLS streams.
struct StreamTracker {
    total_parts: u32,
    done_bytes: AtomicU64,
    in_flight: AtomicU64,
}

impl StreamTracker {
    fn new(total_parts: u32, initial_done_bytes: u64) -> Self {
        Self {
            total_parts: total_parts.max(1),
            done_bytes: AtomicU64::new(initial_done_bytes),
            in_flight: AtomicU64::new(0),
        }
    }
    fn update(&self, progress: &Progress) {
        let done_parts = progress.parts_done.load(Ordering::Relaxed);
        let done_b = self.done_bytes.load(Ordering::Relaxed);
        let inflight = self.in_flight.load(Ordering::Relaxed);
        let total = self.total_parts as u64;
        if done_parts >= self.total_parts {
            progress.progress_pm.store(10_000, Ordering::Relaxed);
            if done_b > 0 {
                progress.estimated_total.store(done_b, Ordering::Relaxed);
            }
            return;
        }
        if done_parts > 0 && done_b > 0 {
            let avg = (done_b / done_parts as u64).max(1);
            let est = (avg.saturating_mul(total)).max(done_b.saturating_add(inflight));
            let pm = (((done_b.saturating_add(inflight) as f64) / (est as f64)).clamp(0.0, 0.999) * 10_000.0) as u32;
            progress.estimated_total.store(est, Ordering::Relaxed);
            progress.progress_pm.store(pm, Ordering::Relaxed);
        } else if inflight > 0 {
            // Smooth initial movement before the first part finishes
            let cap = (9_000 / total.max(1)).clamp(50, 4500) as u32;
            let bump = ((inflight / 65_536).min(cap as u64)) as u32;
            progress.progress_pm.store(bump.max(10), Ordering::Relaxed);
        }
    }
}

fn decrypt(key: &[u8], iv: &[u8; 16], data: &mut Vec<u8>) -> anyhow::Result<()> {
    use aes::Aes128;
    use cbc::cipher::{block_padding::Pkcs7, BlockDecryptMut, KeyIvInit};
    let dec = cbc::Decryptor::<Aes128>::new_from_slices(key, iv)
        .map_err(|_| anyhow!("invalid AES key length"))?;
    let len = dec
        .decrypt_padded_mut::<Pkcs7>(data)
        .map_err(|_| anyhow!("could not decrypt stream part"))?
        .len();
    data.truncate(len);
    Ok(())
}

/// Find the byte offset of an MPEG-TS packet cadence (`0x47` repeated every 188 bytes).
fn find_mpegts_offset(buf: &[u8], max_scan: usize) -> Option<usize> {
    let stride = 188usize;
    let hops = if buf.len() >= stride * 3 + 1 {
        3
    } else if buf.len() >= stride * 2 + 1 {
        2
    } else {
        return None;
    };
    let limit = buf.len().saturating_sub(stride * hops).min(max_scan);
    for i in 0..=limit {
        if buf[i] == 0x47 && (1..=hops).all(|k| buf[i + k * stride] == 0x47) {
            return Some(i);
        }
    }
    None
}

/// Strips fake image / junk prefixes prepended to MPEG-TS segments by obfuscated
/// streaming hosts (e.g., PNG, GIF, JPEG, BMP, WebP, or small random padding
/// before the `0x47` sync byte). Leaves clean TS and fMP4 (`ftyp`/`styp`/`moof`) untouched.
pub fn strip_disguised_header(data: &mut Vec<u8>) {
    // Note: "GIF89a" starts with 'G' == 0x47, so verify true 188-byte TS cadence at offset 0!
    if data.len() < 377 || (data[0] == 0x47 && data[188] == 0x47 && data[376] == 0x47) {
        return;
    }
    // Preserve ISO BMFF / fragmented MP4 segments intact
    if data.len() >= 8 && matches!(&data[4..8], b"ftyp" | b"styp" | b"moof" | b"sidx" | b"free" | b"mdat") {
        return;
    }
    const PNG_SIG: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
    if data.starts_with(PNG_SIG) {
        if let Some(iend) = data.windows(4).position(|w| w == b"IEND") {
            let after = iend + 8;
            if after < data.len() {
                if let Some(rel) = find_mpegts_offset(&data[after..], 2048) {
                    data.drain(..after + rel);
                    return;
                }
            }
        }
    }
    let is_image_wrapper = data.starts_with(b"GIF8")
        || data.starts_with(&[0xFF, 0xD8, 0xFF])
        || data.starts_with(b"BM")
        || (data.len() >= 12 && &data[..4] == b"RIFF" && &data[8..12] == b"WEBP");
    let scan_limit = if is_image_wrapper { 65_536 } else { 512 };
    if let Some(off) = find_mpegts_offset(data, scan_limit) {
        if off > 0 {
            data.drain(..off);
        }
    }
}

/// Build the request headers variant for fallback mode `0..=4`.
fn headers_for_mode(base: &RequestHeaders, mode: u8) -> Option<RequestHeaders> {
    match mode {
        0 => Some(base.clone()),
        1 => {
            // Add Origin derived from Referer when not already present
            let has_origin = base.extra.iter().any(|(k, _)| k.eq_ignore_ascii_case("origin"));
            if has_origin {
                return None;
            }
            let orig = base.referer.as_deref().and_then(origin_of)?;
            let mut h = base.clone();
            h.extra.push(("Origin".into(), orig));
            Some(h)
        }
        2 => {
            // Drop cookies (common when segments live on a separate CDN host)
            base.cookies.as_deref().filter(|c| !c.is_empty())?;
            let mut h = base.clone();
            h.cookies = None;
            Some(h)
        }
        3 => {
            // Keep only Referer + User-Agent (drop strict browser Sec-Fetch-* / cookies)
            if base.cookies.is_none() && base.extra.is_empty() {
                return None;
            }
            let mut h = base.clone();
            h.cookies = None;
            h.extra.clear();
            Some(h)
        }
        4 => {
            // Plain request (no referer, no cookies, no extra headers)
            if base.cookies.is_none() && base.referer.is_none() && base.user_agent.is_none() && base.extra.is_empty() {
                return None;
            }
            Some(RequestHeaders { auth: base.auth.clone(), ..Default::default() })
        }
        _ => None,
    }
}

/// Ordered modes to try, starting with the last mode that succeeded.
fn mode_order(preferred: u8) -> [u8; 5] {
    let mut order = [0, 1, 2, 3, 4];
    if let Some(pos) = order.iter().position(|&m| m == preferred) {
        order.swap(0, pos);
    }
    order
}

/// Send one request with connect timeout and smart header fallbacks on 403/406/416.
async fn send_with_fallback(
    shared: &Shared,
    job: &HlsJob,
    url: &str,
    range: Option<(u64, u64)>,
    mode_cache: &AtomicU8,
) -> anyhow::Result<reqwest::Response> {
    let preferred = mode_cache.load(Ordering::Relaxed);
    let mut last_status: Option<u16> = None;
    for mode in mode_order(preferred) {
        let Some(hdrs) = headers_for_mode(&job.headers, mode) else { continue };
        let client = crate::http::client_for(&shared.client(), url);
        let mut rb = request(&client, url, &hdrs, &job.user_agent);
        if let Some((off, len)) = range {
            rb = rb.header(reqwest::header::RANGE, format!("bytes={}-{}", off, off + len.max(1) - 1));
        }
        let resp = match tokio::time::timeout(CONNECT_TIMEOUT, rb.send_ordered()).await {
            Ok(Ok(r)) => r,
            Ok(Err(e)) => return Err(e.into()),
            Err(_) => return Err(NetDrop("stream server timed out").into()),
        };
        let status = resp.status();
        if status.is_success() {
            if mode != preferred {
                mode_cache.store(mode, Ordering::Relaxed);
            }
            return Ok(resp);
        }
        let code = status.as_u16();
        // 403/406/416 may be caused by mismatched Origin, third-party Cookie, or strict browser headers
        if matches!(code, 403 | 406 | 416) {
            last_status.get_or_insert(code);
            continue;
        }
        return Err(HttpStatus(code).into());
    }
    Err(HttpStatus(last_status.unwrap_or(403)).into())
}

/// Fetch a small resource (playlist, key, init segment) with timeout & fallback.
async fn fetch_small(
    shared: &Shared,
    job: &HlsJob,
    url: &str,
    range: Option<(u64, u64)>,
    mode_cache: &AtomicU8,
) -> anyhow::Result<(Vec<u8>, String)> {
    let mut resp = send_with_fallback(shared, job, url, range, mode_cache).await?;
    let partial = resp.status() == reqwest::StatusCode::PARTIAL_CONTENT;
    let final_url = resp.url().to_string();
    let mut data = Vec::with_capacity(resp.content_length().unwrap_or(0).min(8 << 20) as usize);
    loop {
        match tokio::time::timeout(CHUNK_TIMEOUT, resp.chunk()).await {
            Ok(Ok(Some(c))) => data.extend_from_slice(&c),
            Ok(Ok(None)) => break,
            Ok(Err(e)) => return Err(e.into()),
            Err(_) => return Err(NetDrop("stream server stalled while reading").into()),
        }
    }
    if let Some((off, len)) = range {
        if !partial {
            let (a, b) = (off as usize, (off + len) as usize);
            if data.len() < b {
                bail!("a part of the stream is shorter than its list says");
            }
            data = data[a..b].to_vec();
        } else if data.len() as u64 != len {
            return Err(NetDrop("a part of the stream came incomplete").into());
        }
    }
    Ok((data, final_url))
}

/// Stream one media segment chunk-by-chunk with lock-free real-time progress and rate limiting.
async fn fetch_segment_streaming(
    shared: &Shared,
    job: &HlsJob,
    url: &str,
    range: Option<(u64, u64)>,
    mode_cache: &AtomicU8,
    progress: &Progress,
    tracker: &StreamTracker,
) -> anyhow::Result<Vec<u8>> {
    let mut resp = send_with_fallback(shared, job, url, range, mode_cache).await?;
    let partial = resp.status() == reqwest::StatusCode::PARTIAL_CONTENT;
    let mut data = Vec::with_capacity(resp.content_length().unwrap_or(131_072).min(16 << 20) as usize);
    let mut guard = InFlightGuard::new(progress, &tracker.in_flight);
    loop {
        let chunk = match tokio::time::timeout(CHUNK_TIMEOUT, resp.chunk()).await {
            Ok(Ok(Some(c))) => c,
            Ok(Ok(None)) => break,
            Ok(Err(e)) => return Err(e.into()),
            Err(_) => return Err(NetDrop("stream segment timed out mid-transfer").into()),
        };
        if chunk.is_empty() {
            continue;
        }
        shared.limiter.acquire(chunk.len()).await;
        job.limiter.acquire(chunk.len()).await;
        data.extend_from_slice(&chunk);
        guard.add(chunk.len() as u64);
        tracker.update(progress);
    }
    if let Some((off, len)) = range {
        if !partial {
            let (a, b) = (off as usize, (off + len) as usize);
            if data.len() < b {
                bail!("a part of the stream is shorter than its list says");
            }
            data = data[a..b].to_vec();
        } else if data.len() as u64 != len {
            return Err(NetDrop("a part of the stream came incomplete").into());
        }
    }
    let received = guard.commit();
    // Adjust progress.bytes if a range slice cut down the full response
    if received > data.len() as u64 {
        atomic_sub_sat(&progress.bytes, received - data.len() as u64);
    }
    Ok(data)
}

/// Decode an inline `data:...;base64,...` key URI or fetch an HTTP(S) key URI.
async fn fetch_key(
    shared: &Shared,
    job: &HlsJob,
    uri: &str,
    mode_cache: &AtomicU8,
) -> anyhow::Result<Vec<u8>> {
    if uri.to_ascii_lowercase().starts_with("data:") {
        if let Some((meta, payload)) = uri.split_once(',') {
            if meta.to_ascii_lowercase().contains(";base64") {
                if let Some(decoded) = crate::checksum::base64(payload.trim()) {
                    return Ok(decoded);
                }
            }
            return Ok(payload.as_bytes().to_vec());
        }
        bail!("invalid inline AES key");
    }
    Ok(fetch_small(shared, job, uri, None, mode_cache).await?.0)
}

async fn fetch_text(
    shared: &Shared,
    job: &HlsJob,
    url: &str,
    mode_cache: &AtomicU8,
) -> anyhow::Result<(String, String)> {
    let (b, at) = fetch_small(shared, job, url, None, mode_cache).await?;
    Ok((String::from_utf8_lossy(&b).into_owned(), at))
}

fn part_file(dir: &Path, i: usize) -> PathBuf {
    dir.join(format!("{i:06}.part"))
}

struct PreparedTrack {
    playlist: MediaPlaylist,
    chosen: Vec<usize>,
    first_at: f64,
    dir: PathBuf,
}

fn prepare_track(url: &str, text: &str, clip: Option<(f64, f64)>, dir: PathBuf) -> anyhow::Result<PreparedTrack> {
    if !is_m3u8_text(text) {
        bail!("not a valid HLS playlist");
    }
    let playlist = parse_media(url, text)?;
    if !playlist.ended {
        bail!("live streams are not supported (the playlist has no end)");
    }
    if playlist.parts.is_empty() {
        bail!("the playlist has no parts");
    }
    let (chosen, first_at) = match clip {
        Some((a, b)) => {
            let (c, at) = playlist.parts_between(a, b);
            if c.is_empty() {
                bail!("the part asked for is after the end of the video");
            }
            (c, at)
        }
        None => ((0..playlist.parts.len()).collect(), 0.0),
    };
    Ok(PreparedTrack { playlist, chosen, first_at, dir })
}

/// Download all chosen parts of one media playlist and join them into `output`.
#[allow(clippy::too_many_arguments)]
async fn download_track(
    shared: &Arc<Shared>,
    job: &Arc<HlsJob>,
    track: PreparedTrack,
    output: PathBuf,
    progress: &Arc<Progress>,
    tracker: &Arc<StreamTracker>,
    mode_cache: &Arc<AtomicU8>,
    cancel: &CancellationToken,
) -> anyhow::Result<()> {
    std::fs::create_dir_all(&track.dir)?;

    // Fetch encryption keys once
    let mut keys: HashMap<String, Vec<u8>> = HashMap::new();
    for p in track.chosen.iter().map(|&i| &track.playlist.parts[i]) {
        if let Some(k) = &p.key {
            if !keys.contains_key(&k.uri) {
                let bytes = tokio::select! {
                    r = fetch_key(shared, job, &k.uri, mode_cache) => r.context("could not load key")?,
                    _ = cancel.cancelled() => return Err(Cancelled.into()),
                };
                keys.insert(k.uri.clone(), bytes);
            }
        }
    }
    let keys = Arc::new(keys);
    let parts = Arc::new(track.playlist.parts);
    let chosen = Arc::new(track.chosen);
    let part_dir = Arc::new(track.dir);

    // Cap HLS concurrency to 8 so streaming CDNs stay smooth and avoid 429 bans
    let max_workers = job.connections.clamp(1, 8) as usize;
    let active_limit = Arc::new(Semaphore::new(max_workers));
    let throttled = Arc::new(AtomicUsize::new(0));
    let next = Arc::new(AtomicUsize::new(0));
    let child = cancel.child_token();
    let mut set = JoinSet::new();

    for _ in 0..max_workers {
        let (shared, job, progress, tracker, mode_cache, child, next, parts, keys, chosen, part_dir, active_limit, throttled) = (
            shared.clone(),
            job.clone(),
            progress.clone(),
            tracker.clone(),
            mode_cache.clone(),
            child.clone(),
            next.clone(),
            parts.clone(),
            keys.clone(),
            chosen.clone(),
            part_dir.clone(),
            active_limit.clone(),
            throttled.clone(),
        );
        set.spawn(async move {
            loop {
                let n = next.fetch_add(1, Ordering::Relaxed);
                if n >= chosen.len() {
                    return Ok::<(), anyhow::Error>(());
                }
                let i = chosen[n];
                let path = part_file(&part_dir, i);
                if path.exists() {
                    continue;
                }
                let mut attempt = 0u32;
                let mut net_tries = 0u32;
                loop {
                    let _permit = tokio::select! {
                        p = active_limit.acquire() => match p {
                            Ok(p) => p,
                            Err(_) => return Err(Cancelled.into()),
                        },
                        _ = child.cancelled() => return Err(Cancelled.into()),
                    };
                    let fut = async {
                        let _g = ConnGuard::new(&progress);
                        let mut data = fetch_segment_streaming(
                            &shared,
                            &job,
                            &parts[i].url,
                            parts[i].range,
                            &mode_cache,
                            &progress,
                            &tracker,
                        )
                        .await?;
                        let key_info = parts[i].key.as_ref().map(|k| {
                            let iv = k.iv.unwrap_or_else(|| (parts[i].sequence as u128).to_be_bytes());
                            (k.uri.clone(), iv)
                        });
                        let keys_c = keys.clone();
                        let path_c = path.clone();
                        // Offload decryption, disguised-header cleanup, and NTFS write off Tokio workers
                        let written = tokio::task::spawn_blocking(move || -> anyhow::Result<u64> {
                            if let Some((uri, iv)) = key_info {
                                let key = keys_c.get(&uri).ok_or_else(|| anyhow!("missing key"))?;
                                decrypt(key, &iv, &mut data)?;
                            }
                            strip_disguised_header(&mut data);
                            let tmp = path_c.with_extension("tmp");
                            {
                                let mut f = std::fs::File::create(&tmp)?;
                                f.write_all(&data)?;
                            }
                            std::fs::rename(&tmp, &path_c)?;
                            Ok(data.len() as u64)
                        })
                        .await??;
                        Ok::<u64, anyhow::Error>(written)
                    };
                    let r = tokio::select! {
                        r = fut => r,
                        _ = child.cancelled() => return Err(Cancelled.into()),
                    };
                    drop(_permit);
                    match r {
                        Ok(written) => {
                            tracker.done_bytes.fetch_add(written, Ordering::Relaxed);
                            progress.parts_done.fetch_add(1, Ordering::Relaxed);
                            tracker.update(&progress);
                            break;
                        }
                        Err(e) => {
                            let status = http_status_of(&e);
                            let rate_limited = matches!(status, Some(429 | 503));
                            if rate_limited && max_workers > 2 {
                                // Permanently trim one permit on rate-limit bursts (down to at least 2)
                                let dropped = throttled.fetch_add(1, Ordering::Relaxed);
                                if dropped + 2 < max_workers {
                                    if let Ok(p) = active_limit.try_acquire() {
                                        p.forget();
                                    }
                                }
                            }
                            if is_network_error(&e) {
                                net_tries += 1;
                                if net_tries > job.retries.max(8) {
                                    return Err(e);
                                }
                            } else {
                                attempt += 1;
                                if attempt > job.retries.max(3) {
                                    return Err(e);
                                }
                            }
                            let wait_ms = if rate_limited {
                                (1500u64 * (attempt.max(1) as u64)).min(10_000)
                            } else {
                                (400u64 * (attempt.max(net_tries).max(1) as u64)).min(4_000)
                            };
                            tokio::select! {
                                _ = tokio::time::sleep(Duration::from_millis(wait_ms)) => {}
                                _ = child.cancelled() => return Err(Cancelled.into()),
                            }
                        }
                    }
                }
            }
        });
    }

    let mut first_error = None;
    while let Some(r) = set.join_next().await {
        let r = r.map_err(|e| anyhow!("worker crashed: {e}")).and_then(|r| r);
        if let Err(e) = r {
            if first_error.is_none() && !cancel.is_cancelled() {
                first_error = Some(e);
            }
            child.cancel();
        }
    }
    if cancel.is_cancelled() {
        return Err(Cancelled.into());
    }
    if let Some(e) = first_error {
        return Err(e);
    }

    // Fetch init segment (fMP4) if present, then assemble with a 4 MB write buffer
    let init = match &track.playlist.init_url {
        Some(u) => Some(
            tokio::select! {
                r = fetch_small(shared, job, u, track.playlist.init_range, mode_cache) => r?.0,
                _ = cancel.cancelled() => return Err(Cancelled.into()),
            },
        ),
        None => None,
    };
    let part_dir_c = (*part_dir).clone();
    let chosen_c = chosen.clone();
    let cancel_c = cancel.clone();
    tokio::task::spawn_blocking(move || -> anyhow::Result<()> {
        let mut out = std::io::BufWriter::with_capacity(4 << 20, std::fs::File::create(&output)?);
        if let Some(init) = init {
            out.write_all(&init)?;
        }
        for &i in chosen_c.iter() {
            if cancel_c.is_cancelled() {
                return Err(Cancelled.into());
            }
            let mut f = std::fs::File::open(part_file(&part_dir_c, i))?;
            std::io::copy(&mut f, &mut out)?;
        }
        out.flush()?;
        Ok(())
    })
    .await??;
    Ok(())
}

/// Gets the stream (or only the parts of `job.clip`) into `job.output`.
/// Gives when the first part it took starts in the stream (seconds; 0
/// without a clip): the clip starts that much later in the file.
pub async fn run(
    shared: Arc<Shared>,
    job: HlsJob,
    progress: Arc<Progress>,
    cancel: CancellationToken,
) -> anyhow::Result<f64> {
    let job = Arc::new(job);
    let mode_cache = Arc::new(AtomicU8::new(0));

    // 1. Fetch playlist; follow master playlist to its best video (+ optional separate audio)
    let (mut text, mut url) = tokio::select! {
        r = fetch_text(&shared, &job, &job.url, &mode_cache) => r.context("could not load playlist")?,
        _ = cancel.cancelled() => return Err(Cancelled.into()),
    };
    if !is_m3u8_text(&text) {
        bail!("not a valid HLS playlist");
    }
    let mut audio_url: Option<String> = None;
    if text.contains("#EXT-X-STREAM-INF") {
        let pick = best_master(&url, &text)?.ok_or_else(|| anyhow!("no video variant found"))?;
        audio_url = pick.audio_url.filter(|a| a != &pick.video_url);
        (text, url) = tokio::select! {
            r = fetch_text(&shared, &job, &pick.video_url, &mode_cache) => r.context("could not load video variant playlist")?,
            _ = cancel.cancelled() => return Err(Cancelled.into()),
        };
    }

    let video_dir = if audio_url.is_some() { job.temp_dir.join("v") } else { job.temp_dir.clone() };
    let video_track = prepare_track(&url, &text, job.clip, video_dir)?;
    let first_at = video_track.first_at;

    // Optional separate audio track declared by `#EXT-X-MEDIA:TYPE=AUDIO`
    let audio_track = match audio_url {
        Some(au) => {
            let (atext, aurl) = tokio::select! {
                r = fetch_text(&shared, &job, &au, &mode_cache) => r.context("could not load audio playlist")?,
                _ = cancel.cancelled() => return Err(Cancelled.into()),
            };
            Some(prepare_track(&aurl, &atext, job.clip, job.temp_dir.join("a"))?)
        }
        None => None,
    };

    // 2. Count total parts & already-downloaded parts (resume survival) across track(s)
    let total_parts = (video_track.chosen.len() + audio_track.as_ref().map(|a| a.chosen.len()).unwrap_or(0)) as u32;
    let mut done_parts = 0u32;
    let mut done_bytes = 0u64;
    for &i in &video_track.chosen {
        if let Ok(m) = std::fs::metadata(part_file(&video_track.dir, i)) {
            done_parts += 1;
            done_bytes += m.len();
        }
    }
    if let Some(at) = &audio_track {
        for &i in &at.chosen {
            if let Ok(m) = std::fs::metadata(part_file(&at.dir, i)) {
                done_parts += 1;
                done_bytes += m.len();
            }
        }
    }
    progress.parts_total.store(total_parts, Ordering::Relaxed);
    progress.parts_done.store(done_parts, Ordering::Relaxed);
    progress.bytes.store(done_bytes, Ordering::Relaxed);
    let tracker = Arc::new(StreamTracker::new(total_parts, done_bytes));
    tracker.update(&progress);

    // 3. Download & assemble
    if let Some(at) = audio_track {
        std::fs::create_dir_all(&job.temp_dir)?;
        let video_joined = job.temp_dir.join("video.joined");
        let audio_joined = job.temp_dir.join("audio.joined");
        download_track(&shared, &job, video_track, video_joined.clone(), &progress, &tracker, &mode_cache, &cancel).await?;
        download_track(&shared, &job, at, audio_joined.clone(), &progress, &tracker, &mode_cache, &cancel).await?;
        progress.assembling.store(true, Ordering::Relaxed);
        crate::tools::restore_ffmpeg(&shared.client()).await;
        progress.set_step(Some(Step::Join));
        let (out, p2, c2) = (job.output.clone(), progress.clone(), cancel.clone());
        let merge_name = job
            .output
            .file_name()
            .and_then(|n| n.to_str())
            .map(|n| n.strip_suffix(".sgpart").unwrap_or(n))
            .map(|n| {
                let ext = crate::filename::extension(n);
                if ext == "ts" || ext.is_empty() { "stream.mp4".to_string() } else { n.to_string() }
            })
            .unwrap_or_else(|| "stream.mp4".to_string());
        let merged = tokio::task::spawn_blocking(move || {
            crate::mux::merge(&video_joined, &audio_joined, &out, &merge_name, &|f| p2.step_at(f), Some(&c2))
        })
        .await?;
        progress.set_step(None);
        merged?;
    } else {
        let out = job.output.clone();
        download_track(&shared, &job, video_track, out, &progress, &tracker, &mode_cache, &cancel).await?;
    }

    progress.assembling.store(false, Ordering::Relaxed);
    progress.progress_pm.store(10_000, Ordering::Relaxed);
    let temp_dir = job.temp_dir.clone();
    let _ = tokio::task::spawn_blocking(move || std::fs::remove_dir_all(&temp_dir)).await;
    Ok(first_at)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_png_and_gif_disguised_ts_prefixes() {
        let mut ts = vec![0u8; 188 * 4];
        for i in 0..4 {
            ts[i * 188] = 0x47;
            ts[i * 188 + 1] = (i as u8) + 1;
        }
        // Fake PNG prefix
        let mut png_wrapped = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDRfakeIEND\xaeB`\x82".to_vec();
        png_wrapped.extend_from_slice(&ts);
        strip_disguised_header(&mut png_wrapped);
        assert_eq!(png_wrapped, ts);

        // Fake GIF prefix
        let mut gif_wrapped = b"GIF89a\x01\x00\x01\x00junkbytes".to_vec();
        gif_wrapped.extend_from_slice(&ts);
        strip_disguised_header(&mut gif_wrapped);
        assert_eq!(gif_wrapped, ts);

        // Clean fMP4 segment stays untouched
        let mut fmp4 = vec![0u8; 512];
        fmp4[4..8].copy_from_slice(b"ftyp");
        let orig = fmp4.clone();
        strip_disguised_header(&mut fmp4);
        assert_eq!(fmp4, orig);
    }
}
