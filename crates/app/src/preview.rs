//! "Play while downloading": open the part of a video / song that is
//! already here in the user's player, while the rest keeps coming.
//!
//! Supports:
//!   1. Ordinary HTTP single-file `.sgpart` downloads (direct player launch or hard-link preview).
//!   2. YouTube DASH video+audio pairs (quick remux snapshot).
//!   3. Live BitTorrent media files streamed directly over a local HTTP Range server
//!      backed by `librqbit`'s piece-prioritizing async `FileStream` — allowing instant
//!      playback and seeking without waiting for the entire torrent!

#[cfg(test)]
use swiftget_engine::sync::LockOk;
use std::collections::HashMap;
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;

/// Second names made for previews, removed when no player holds them.
static LINKS: Mutex<Vec<(PathBuf, std::time::Instant)>> = Mutex::new(Vec::new());

/// Play `part` (the file being downloaded) as a `final_name` file.
pub(crate) fn play(part: &Path, final_name: &str) -> std::io::Result<()> {
    let ext = swiftget_engine::filename::extension(final_name);
    #[cfg(windows)]
    if let Some(player) = player_for(&ext) {
        std::process::Command::new(player).arg(part).spawn()?;
        return Ok(());
    }
    let link = free_name(link_name(part, final_name, &ext))?;
    std::fs::hard_link(part, &link)?;
    LINKS.lock().unwrap_or_else(|p| p.into_inner()).push((link.clone(), std::time::Instant::now()));
    open::that_detached(&link)
}

/// Never over a file that is already there (it could be the user's own).
fn free_name(first: PathBuf) -> std::io::Result<PathBuf> {
    let mut link = first;
    let mut n = 2;
    while link.exists() {
        let (stem, e) = (
            link.file_stem().unwrap_or_default().to_string_lossy().into_owned(),
            link.extension().unwrap_or_default().to_string_lossy().into_owned(),
        );
        let base = stem.trim_end_matches(|c: char| c.is_ascii_digit() || c == ' ').to_string();
        link = link.with_file_name(format!("{base} {n}.{e}"));
        n += 1;
        if n > 50 {
            return Err(std::io::Error::other("too many preview files"));
        }
    }
    Ok(link)
}

/// Picture and sound in two files (YouTube): one file of what is there so
/// far is made (a few seconds, nothing re-encoded) and opened.
pub(crate) fn play_pair(
    video: PathBuf,
    video_ready: u64,
    audio: Option<(PathBuf, u64)>,
    final_name: &str,
    done: impl FnOnce(Option<String>) + Send + 'static,
) {
    let first = link_name(&video, final_name, "mkv");
    std::thread::spawn(move || {
        let result = (|| -> anyhow::Result<()> {
            let out = free_name(first)?;
            swiftget_engine::mux::preview_snapshot(&video, video_ready, audio.as_ref().map(|(p, n)| (p.as_path(), *n)), &out)?;
            LINKS.lock().unwrap_or_else(|p| p.into_inner()).push((out.clone(), std::time::Instant::now()));
            open::that_detached(&out)?;
            Ok(())
        })();
        done(result.err().map(|e| format!("{e:#}")));
    });
}

// ------------------------------------------------------------------ librqbit Torrent HTTP Stream Server

struct TorrentStreamTarget {
    torrents: Arc<swiftget_engine::bt::Torrents>,
    rt: tokio::runtime::Handle,
    gid: String,
    file_index: usize,
    file_name: String,
    file_size: u64,
}

struct StreamServer {
    port: u16,
    next_id: AtomicU64,
    sessions: Arc<Mutex<HashMap<u64, Arc<TorrentStreamTarget>>>>,
}

static STREAM_SERVER: OnceLock<StreamServer> = OnceLock::new();

fn ensure_stream_server() -> Option<&'static StreamServer> {
    if let Some(s) = STREAM_SERVER.get() {
        return Some(s);
    }
    let listener = std::net::TcpListener::bind("127.0.0.1:0").ok()?;
    let port = listener.local_addr().ok()?.port();
    let sessions: Arc<Mutex<HashMap<u64, Arc<TorrentStreamTarget>>>> = Arc::new(Mutex::new(HashMap::new()));
    let sessions_bg = sessions.clone();

    std::thread::spawn(move || {
        for stream in listener.incoming().flatten() {
            let sessions_conn = sessions_bg.clone();
            std::thread::spawn(move || {
                handle_stream_client(stream, sessions_conn);
            });
        }
    });

    let _ = STREAM_SERVER.set(StreamServer {
        port,
        next_id: AtomicU64::new(1),
        sessions,
    });
    STREAM_SERVER.get()
}

fn mime_for_ext(ext: &str) -> &'static str {
    match ext {
        "mkv" => "video/x-matroska",
        "mp4" | "m4v" => "video/mp4",
        "webm" => "video/webm",
        "avi" => "video/x-msvideo",
        "mov" => "video/quicktime",
        "ts" | "m2ts" => "video/mp2t",
        "flv" => "video/x-flv",
        "wmv" => "video/x-ms-wmv",
        "mp3" => "audio/mpeg",
        "m4a" | "aac" => "audio/mp4",
        "flac" => "audio/flac",
        "ogg" | "opus" => "audio/ogg",
        "wav" => "audio/wav",
        _ => "application/octet-stream",
    }
}

fn url_encode_filename(name: &str) -> String {
    let mut out = String::with_capacity(name.len() + 16);
    for b in name.bytes() {
        match b {
            b'A'..=b'Z' | b'a'..=b'z' | b'0'..=b'9' | b'-' | b'_' | b'.' | b'~' => out.push(b as char),
            _ => out.push_str(&format!("%{b:02X}")),
        }
    }
    out
}

fn parse_http_range(range_hdr: &str, file_size: u64) -> Option<(u64, u64)> {
    let spec = range_hdr.trim().strip_prefix("bytes=")?;
    let first_range = spec.split(',').next()?.trim();
    let (start_s, end_s) = first_range.split_once('-')?;
    let (start_s, end_s) = (start_s.trim(), end_s.trim());
    if start_s.is_empty() {
        let suffix: u64 = end_s.parse().ok()?;
        if suffix == 0 || file_size == 0 {
            return None;
        }
        Some((file_size.saturating_sub(suffix), file_size))
    } else {
        let start: u64 = start_s.parse().ok()?;
        if start >= file_size {
            return None;
        }
        let end_excl = if end_s.is_empty() {
            file_size
        } else {
            let end_incl: u64 = end_s.parse().ok()?;
            if end_incl < start {
                return None;
            }
            (end_incl + 1).min(file_size)
        };
        Some((start, end_excl))
    }
}

fn handle_stream_client(
    mut tcp: std::net::TcpStream,
    sessions: Arc<Mutex<HashMap<u64, Arc<TorrentStreamTarget>>>>,
) {
    use tokio::io::{AsyncReadExt, AsyncSeekExt};

    let _ = tcp.set_nodelay(true);
    let _ = tcp.set_read_timeout(Some(Duration::from_secs(20)));
    let _ = tcp.set_write_timeout(Some(Duration::from_secs(60)));

    let mut req_buf = [0u8; 8192];
    let mut filled = 0usize;
    loop {
        if filled >= req_buf.len() {
            return;
        }
        match tcp.read(&mut req_buf[filled..]) {
            Ok(0) | Err(_) => return,
            Ok(n) => {
                filled += n;
                if req_buf[..filled].windows(4).any(|w| w == b"\r\n\r\n") {
                    break;
                }
            }
        }
    }

    let req_str = String::from_utf8_lossy(&req_buf[..filled]);
    let mut lines = req_str.lines();
    let first = lines.next().unwrap_or("");
    let mut parts = first.split_whitespace();
    let method = parts.next().unwrap_or("");
    let target = parts.next().unwrap_or("");
    if method != "GET" && method != "HEAD" {
        let _ = tcp.write_all(b"HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n");
        return;
    }

    let id: u64 = target
        .strip_prefix("/stream/")
        .and_then(|rest| rest.split('/').next())
        .and_then(|s| s.parse().ok())
        .unwrap_or(0);
    let sess = { sessions.lock().unwrap_or_else(|p| p.into_inner()).get(&id).cloned() };
    let Some(sess) = sess else {
        let _ = tcp.write_all(b"HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n");
        return;
    };

    let range_hdr = lines
        .find_map(|l| {
            let (k, v) = l.split_once(':')?;
            k.trim().eq_ignore_ascii_case("range").then(|| v.trim().to_string())
        });

    let total = sess.file_size;
    let (start, end_excl, is_partial) = match range_hdr {
        Some(ref rh) => match parse_http_range(rh, total) {
            Some((s, e)) => (s, e, true),
            None => {
                let resp = format!(
                    "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */{total}\r\nConnection: close\r\n\r\n"
                );
                let _ = tcp.write_all(resp.as_bytes());
                return;
            }
        },
        None => (0, total, false),
    };

    let ext = swiftget_engine::filename::extension(&sess.file_name);
    let mime = mime_for_ext(&ext);
    let content_len = end_excl.saturating_sub(start);

    let header = if is_partial {
        let end_incl = end_excl.saturating_sub(1);
        format!(
            "HTTP/1.1 206 Partial Content\r\nContent-Type: {mime}\r\nAccept-Ranges: bytes\r\nContent-Range: bytes {start}-{end_incl}/{total}\r\nContent-Length: {content_len}\r\nConnection: close\r\n\r\n"
        )
    } else {
        format!(
            "HTTP/1.1 200 OK\r\nContent-Type: {mime}\r\nAccept-Ranges: bytes\r\nContent-Length: {content_len}\r\nConnection: close\r\n\r\n"
        )
    };
    if tcp.write_all(header.as_bytes()).is_err() {
        return;
    }
    if method == "HEAD" || content_len == 0 {
        return;
    }

    // Open direct librqbit piece-prioritizing stream and seek to requested byte range
    let Ok((mut fstream, _, _)) = sess.rt.block_on(sess.torrents.open_file_stream(&sess.gid, sess.file_index)) else {
        return;
    };
    if start > 0 && sess.rt.block_on(fstream.seek(std::io::SeekFrom::Start(start))).is_err() {
        return;
    }

    let mut remaining = content_len;
    let mut chunk = vec![0u8; 64 * 1024];
    while remaining > 0 {
        let want = (remaining as usize).min(chunk.len());
        match sess.rt.block_on(fstream.read(&mut chunk[..want])) {
            Ok(0) | Err(_) => break,
            Ok(n) => {
                if tcp.write_all(&chunk[..n]).is_err() {
                    break;
                }
                remaining = remaining.saturating_sub(n as u64);
            }
        }
    }
    let _ = tcp.flush();
}

/// Start a local HTTP Range stream backed directly by `librqbit` for a live torrent file,
/// and launch the user's media player (VLC, MPC-HC, MPV, PotPlayer, or system default) on it.
pub(crate) fn play_torrent_stream(
    torrents: Arc<swiftget_engine::bt::Torrents>,
    rt: tokio::runtime::Handle,
    gid: String,
    file_index: usize,
    path: &Path,
    file_size: u64,
) -> Result<(), String> {
    let server = ensure_stream_server().ok_or_else(|| "Could not start local media stream server".to_string())?;
    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("video.mp4")
        .to_string();

    let id = server.next_id.fetch_add(1, Ordering::Relaxed);
    let target = Arc::new(TorrentStreamTarget {
        torrents,
        rt,
        gid,
        file_index,
        file_name: file_name.clone(),
        file_size,
    });
    {
        let mut map = server.sessions.lock().unwrap_or_else(|p| p.into_inner());
        if map.len() > 24 {
            let oldest = *map.keys().min().unwrap_or(&0);
            map.remove(&oldest);
        }
        map.insert(id, target);
    }

    let url = format!("http://127.0.0.1:{}/stream/{id}/{}", server.port, url_encode_filename(&file_name));

    #[cfg(windows)]
    {
        if let Some(player) = streaming_player(&file_name) {
            if std::process::Command::new(player).arg(&url).spawn().is_ok() {
                return Ok(());
            }
        }
    }
    open::that_detached(&url).map_err(|e| e.to_string())
}

#[cfg(windows)]
fn streaming_player(file_name: &str) -> Option<PathBuf> {
    let ext = swiftget_engine::filename::extension(file_name);
    if let Some(p) = player_for(&ext) {
        let lower = p.to_string_lossy().to_ascii_lowercase();
        if ["vlc", "mpv", "mpc-hc", "mpc-be", "potplayer", "kmplayer", "gom", "smplayer"]
            .iter()
            .any(|k| lower.contains(k))
        {
            return Some(p);
        }
    }
    let candidates = [
        r"C:\Program Files\VideoLAN\VLC\vlc.exe",
        r"C:\Program Files (x86)\VideoLAN\VLC\vlc.exe",
        r"C:\Program Files\MPC-HC\mpc-hc64.exe",
        r"C:\Program Files (x86)\MPC-HC\mpc-hc.exe",
        r"C:\Program Files\MPC-BE x64\mpc-be64.exe",
        r"C:\Program Files\DAUM\PotPlayer\PotPlayerMini64.exe",
        r"C:\Program Files (x86)\DAUM\PotPlayer\PotPlayerMini.exe",
        r"C:\Program Files\mpv\mpv.exe",
    ];
    for c in candidates {
        let p = PathBuf::from(c);
        if p.is_file() {
            return Some(p);
        }
    }
    player_for(&ext)
}

/// Remove the second names no player uses any more. A player that is
/// still starting gets half a minute to open its file.
pub(crate) fn clean_up() {
    clean(std::time::Duration::from_secs(30));
}

/// At exit: every name a player does not hold open right now.
pub(crate) fn clean_all() {
    clean(std::time::Duration::ZERO);
}

fn clean(grace: std::time::Duration) {
    let mut links = LINKS.lock().unwrap_or_else(|p| p.into_inner());
    links.retain(|(p, made)| p.exists() && (made.elapsed() < grace || std::fs::remove_file(p).is_err()));
}

fn link_name(part: &Path, final_name: &str, ext: &str) -> PathBuf {
    let stem = Path::new(final_name).file_stem().map(|s| s.to_string_lossy().into_owned()).unwrap_or_else(|| "video".into());
    let ext = if ext.is_empty() { "mp4" } else { ext };
    part.with_file_name(format!("{stem} (preview).{ext}"))
}

/// The program Windows uses to open files with this extension, if it is an
/// ordinary program (not a Store app, not a stand-in like rundll32).
#[cfg(windows)]
fn player_for(ext: &str) -> Option<PathBuf> {
    use windows_sys::Win32::UI::Shell::{AssocQueryStringW, ASSOCF_INIT_IGNOREUNKNOWN, ASSOCF_NOTRUNCATE, ASSOCSTR_EXECUTABLE};
    if ext.is_empty() {
        return None;
    }
    let wide = |s: &str| s.encode_utf16().chain(Some(0)).collect::<Vec<u16>>();
    let (dot_ext, verb) = (wide(&format!(".{ext}")), wide("open"));
    let mut buf = vec![0u16; 1024];
    let mut len = buf.len() as u32;
    let hr = unsafe {
        AssocQueryStringW(
            ASSOCF_INIT_IGNOREUNKNOWN | ASSOCF_NOTRUNCATE,
            ASSOCSTR_EXECUTABLE,
            dot_ext.as_ptr(),
            verb.as_ptr(),
            buf.as_mut_ptr(),
            &mut len,
        )
    };
    if hr != 0 {
        return None;
    }
    let end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    let exe = PathBuf::from(String::from_utf16_lossy(&buf[..end]));
    let lower = exe.to_string_lossy().to_ascii_lowercase();
    let stand_in = ["rundll32", "explorer.exe", "openwith", "\\windowsapps\\", "launchwinapp"].iter().any(|k| lower.contains(k));
    (!stand_in && lower.ends_with(".exe") && exe.is_file()).then_some(exe)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_http_ranges_properly() {
        assert_eq!(parse_http_range("bytes=0-99", 1000), Some((0, 100)));
        assert_eq!(parse_http_range("bytes=500-", 1000), Some((500, 1000)));
        assert_eq!(parse_http_range("bytes=-100", 1000), Some((900, 1000)));
        assert_eq!(parse_http_range("bytes=1000-1005", 1000), None);
    }

    #[test]
    fn second_name_has_the_real_extension() {
        let part = Path::new("/tmp/x/.Clip.mp4.sgpart");
        assert_eq!(link_name(part, "Clip [1080p].mp4", "mp4"), Path::new("/tmp/x/Clip [1080p] (preview).mp4"));
        assert_eq!(link_name(part, "song", ""), Path::new("/tmp/x/song (preview).mp4"));
    }

    #[test]
    fn plays_through_a_second_name() {
        let dir = std::env::temp_dir().join(format!("ddm-preview-{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let part = dir.join("a.mp4.sgpart");
        std::fs::write(&part, b"data").unwrap();
        let link = link_name(&part, "a.mp4", "mp4");
        std::fs::hard_link(&part, &link).unwrap();
        std::fs::write(&part, b"more data").unwrap();
        assert_eq!(std::fs::read(&link).unwrap(), b"more data");
        LINKS.lock_ok().push((link.clone(), std::time::Instant::now()));
        clean_up();
        assert!(link.exists(), "a player that is still starting keeps it");
        clean_all();
        assert!(!link.exists() && part.exists());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
