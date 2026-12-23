//! Torrents (.torrent files and magnet links).
//!
//! Reading .torrent files and magnet links, and what the windows show of a
//! running torrent. The sharing itself is in [`crate::bt`] (librqbit, inside
//! the program).
//!
//! By default nothing is shared (seeded) after a torrent is complete; the
//! user can choose minutes of sharing in Options > Torrents.

use anyhow::{anyhow, bail};
use std::path::{Path, PathBuf};

// ------------------------------------------------------------------ bencode

/// A value of a .torrent file (bencode).
#[derive(Debug, Clone, PartialEq)]
enum Ben {
    Int(i64),
    Bytes(Vec<u8>),
    List(Vec<Ben>),
    Dict(Vec<(Vec<u8>, Ben)>),
}

impl Ben {
    fn get(&self, key: &str) -> Option<&Ben> {
        match self {
            Ben::Dict(d) => d.iter().find(|(k, _)| k == key.as_bytes()).map(|(_, v)| v),
            _ => None,
        }
    }
    fn int(&self) -> Option<i64> {
        match self {
            Ben::Int(i) => Some(*i),
            _ => None,
        }
    }
    fn text(&self) -> Option<String> {
        match self {
            Ben::Bytes(b) => Some(String::from_utf8_lossy(b).into_owned()),
            _ => None,
        }
    }
    fn list(&self) -> &[Ben] {
        match self {
            Ben::List(l) => l,
            _ => &[],
        }
    }
}

struct Reader<'a> {
    data: &'a [u8],
    pos: usize,
    depth: u32,
}

impl Reader<'_> {
    fn peek(&self) -> anyhow::Result<u8> {
        self.data.get(self.pos).copied().ok_or_else(|| anyhow!("the torrent file is cut short"))
    }
    fn number_until(&mut self, end: u8) -> anyhow::Result<i64> {
        let start = self.pos;
        while self.peek()? != end {
            self.pos += 1;
            if self.pos - start > 20 {
                bail!("not a torrent file");
            }
        }
        let s = std::str::from_utf8(&self.data[start..self.pos]).map_err(|_| anyhow!("not a torrent file"))?;
        self.pos += 1;
        s.parse().map_err(|_| anyhow!("not a torrent file"))
    }
    fn value(&mut self) -> anyhow::Result<Ben> {
        self.depth += 1;
        if self.depth > 64 {
            bail!("not a torrent file");
        }
        let v = match self.peek()? {
            b'i' => {
                self.pos += 1;
                Ben::Int(self.number_until(b'e')?)
            }
            b'l' => {
                self.pos += 1;
                let mut list = Vec::new();
                while self.peek()? != b'e' {
                    list.push(self.value()?);
                }
                self.pos += 1;
                Ben::List(list)
            }
            b'd' => {
                self.pos += 1;
                let mut dict = Vec::new();
                while self.peek()? != b'e' {
                    let Ben::Bytes(k) = self.value()? else { bail!("not a torrent file") };
                    let v = self.value()?;
                    dict.push((k, v));
                }
                self.pos += 1;
                Ben::Dict(dict)
            }
            b'0'..=b'9' => {
                let len = usize::try_from(self.number_until(b':')?).map_err(|_| anyhow!("not a torrent file"))?;
                let end = self.pos.checked_add(len).filter(|e| *e <= self.data.len()).ok_or_else(|| anyhow!("the torrent file is cut short"))?;
                let b = self.data[self.pos..end].to_vec();
                self.pos = end;
                Ben::Bytes(b)
            }
            _ => bail!("not a torrent file"),
        };
        self.depth -= 1;
        Ok(v)
    }
}

/// One file inside a torrent.
#[derive(Debug, Clone, PartialEq)]
pub struct TorrentFile {
    /// path inside the torrent's folder, with "/" between the parts
    pub path: String,
    pub size: u64,
    /// its number in the torrent, 1-based, counting the padding files the
    /// list leaves out (what "select-file" wants)
    pub index: usize,
}

/// What a .torrent file shares.
#[derive(Debug, Clone, PartialEq)]
pub struct TorrentInfo {
    /// the folder (several files) or file name
    pub name: String,
    pub files: Vec<TorrentFile>,
    pub total: u64,
    /// several files (in a folder named `name`), or one
    pub multi: bool,
    /// the trackers it names
    pub trackers: Vec<String>,
    /// its id (the SHA-1 of its "info" part, as a magnet link names it)
    pub info_hash: Option<String>,
}

/// More files than any real torrent has: refused (a file made to hurt).
const MAX_FILES: usize = 200_000;

/// A part of a path in a torrent as Windows can keep it safely: no "..",
/// no name of a device (CON, NUL...), none of \ / : * ? " < > |, no dot or
/// space at the end.
pub fn safe_part(part: &str) -> String {
    let p = part.trim();
    if p.is_empty() || p == "." || p == ".." {
        return "_".into();
    }
    let s = crate::filename::sanitize(p);
    if s.is_empty() || s.chars().all(|c| c == '.') {
        "_".into()
    } else {
        s
    }
}

/// The files whose path in the torrent is not safe to write as it is: their
/// number and the path to write them at instead (from the save folder, as
/// aria2's "index-out" wants it). Empty: every path is fine.
pub fn safe_paths(info: &TorrentInfo) -> Vec<(usize, String)> {
    let name = safe_part(&info.name);
    let name_changed = name != info.name;
    let mut out = Vec::new();
    for f in &info.files {
        let parts: Vec<&str> = f.path.split('/').collect();
        let safe: Vec<String> = parts.iter().map(|p| safe_part(p)).collect();
        let changed = name_changed || parts.iter().zip(&safe).any(|(a, b)| *a != b.as_str());
        if !changed {
            continue;
        }
        let rel = if info.multi { format!("{name}/{}", safe.join("/")) } else { name.clone() };
        out.push((f.index, rel));
    }
    out
}

/// A path written by the torrent program stays inside `dir`.
pub fn stays_inside(path: &Path, dir: &Path) -> bool {
    use std::path::Component;
    // "dir/./name" as aria2 writes it; a path given from the folder
    let clean = |p: &Path| p.components().filter(|c| !matches!(c, Component::CurDir)).collect::<PathBuf>();
    let (path, dir) = (clean(path), clean(dir));
    let rel = if path.is_absolute() || path.has_root() {
        match path.strip_prefix(&dir) {
            Ok(r) => r.to_path_buf(),
            Err(_) => return false,
        }
    } else {
        path
    };
    rel.components().all(|c| matches!(c, Component::Normal(_)))
}

/// Where the "info" part of a .torrent file is (its bytes make the id).
fn info_span(data: &[u8]) -> Option<(usize, usize)> {
    let mut r = Reader { data, pos: 0, depth: 0 };
    if r.peek().ok()? != b'd' {
        return None;
    }
    r.pos += 1;
    while r.peek().ok()? != b'e' {
        let Ben::Bytes(k) = r.value().ok()? else { return None };
        let start = r.pos;
        r.value().ok()?;
        if k == b"info" {
            return Some((start, r.pos));
        }
    }
    None
}

/// The magnet link of a .torrent file (its id, name and trackers).
pub fn magnet_of(data: &[u8]) -> Option<String> {
    let info = parse_torrent(data).ok()?;
    let hash = info.info_hash?;
    let enc = |s: &str| percent_encoding::utf8_percent_encode(s, percent_encoding::NON_ALPHANUMERIC).to_string();
    let mut m = format!("magnet:?xt=urn:btih:{hash}&dn={}", enc(&info.name));
    for t in info.trackers.iter().take(20) {
        m.push_str("&tr=");
        m.push_str(&enc(t));
    }
    Some(m)
}

/// Read a .torrent file.
pub fn parse_torrent(data: &[u8]) -> anyhow::Result<TorrentInfo> {
    // a description, never more (the biggest real ones are a few MB)
    if data.len() > 32 << 20 {
        bail!("not a torrent file");
    }
    let root = Reader { data, pos: 0, depth: 0 }.value()?;
    let info = root.get("info").ok_or_else(|| anyhow!("not a torrent file"))?;
    let name = info
        .get("name.utf-8")
        .or_else(|| info.get("name"))
        .and_then(Ben::text)
        .unwrap_or_else(|| "torrent".into());
    let mut files = Vec::new();
    let multi = info.get("files").is_some();
    if info.get("files").is_some_and(|l| l.list().len() > MAX_FILES) {
        bail!("this torrent has too many files");
    }
    if let Some(list) = info.get("files") {
        for (n, f) in list.list().iter().enumerate() {
            let parts = f.get("path.utf-8").or_else(|| f.get("path")).map(Ben::list).unwrap_or(&[]);
            let path: Vec<String> = parts.iter().filter_map(Ben::text).collect();
            // padding files (BEP 47) are not real files
            let pad = f.get("attr").and_then(Ben::text).map(|a| a.contains('p')).unwrap_or(false)
                || path.first().map(|p| p.starts_with(".pad")).unwrap_or(false);
            if pad {
                continue;
            }
            files.push(TorrentFile {
                path: path.join("/"),
                size: f.get("length").and_then(Ben::int).unwrap_or(0).max(0) as u64,
                index: n + 1,
            });
        }
    } else {
        files.push(TorrentFile { path: name.clone(), size: info.get("length").and_then(Ben::int).unwrap_or(0).max(0) as u64, index: 1 });
    }
    if files.is_empty() {
        bail!("this torrent has no files");
    }
    let total = files.iter().fold(0u64, |a, f| a.saturating_add(f.size));
    let mut trackers: Vec<String> = Vec::new();
    for t in root.get("announce").and_then(Ben::text).into_iter().chain(
        root.get("announce-list").map(Ben::list).unwrap_or(&[]).iter().flat_map(|tier| tier.list().iter().filter_map(Ben::text)),
    ) {
        let t = t.trim().to_string();
        if !t.is_empty() && t.len() < 1024 && !trackers.contains(&t) {
            trackers.push(t);
        }
    }
    let info_hash = info_span(data).map(|(a, b)| {
        let d = ring::digest::digest(&ring::digest::SHA1_FOR_LEGACY_USE_ONLY, &data[a..b]);
        d.as_ref().iter().map(|x| format!("{x:02x}")).collect()
    });
    Ok(TorrentInfo { name, files, total, multi, trackers, info_hash })
}

/// A magnet link of a torrent ("magnet:?xt=urn:btih:...").
pub fn is_magnet(s: &str) -> bool {
    let s = s.trim().to_ascii_lowercase();
    // a real one is a few hundred characters
    s.len() <= 8192 && !s.contains(char::is_whitespace) && s.starts_with("magnet:?") && (s.contains("xt=urn:btih:") || s.contains("xt=urn:btmh:"))
}

/// Is this a direct HTTP/HTTPS link to a `.torrent` file?
pub fn is_torrent_url(s: &str) -> bool {
    let t = s.trim();
    if !(t.starts_with("http://") || t.starts_with("https://")) {
        return false;
    }
    let clean = t.split(['?', '#']).next().unwrap_or(t);
    clean.to_ascii_lowercase().ends_with(".torrent")
}

/// Is this download a torrent: a magnet link or a .torrent file on the disk.
pub fn is_torrent_source(s: &str) -> bool {
    is_magnet(s) || (!s.contains("://") && s.to_ascii_lowercase().ends_with(".torrent"))
}

/// Does this file path look like a playable video or audio file?
pub fn is_media_file(path: &str) -> bool {
    let ext = crate::filename::extension(path);
    matches!(
        ext.as_str(),
        "mp4" | "mkv" | "webm" | "avi" | "mov" | "m4v" | "flv" | "wmv" | "ts" | "m2ts" | "mpg"
            | "mpeg" | "ogv" | "3gp" | "mp3" | "m4a" | "aac" | "flac" | "ogg" | "opus" | "wav"
    )
}

/// The name a magnet link gives ("dn="), if any.
pub fn magnet_name(uri: &str) -> Option<String> {
    let query = uri.trim().split_once('?')?.1;
    query.split('&').find_map(|kv| {
        let (k, v) = kv.split_once('=')?;
        (k == "dn").then(|| percent_encoding::percent_decode_str(&v.replace('+', " ")).decode_utf8_lossy().trim().to_string())
    }).filter(|n| !n.is_empty())
}

// --------------------------------------------------------------- running

/// The state of one torrent.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct TorrentStatus {
    /// "active", "waiting", "paused", "error", "complete", "removed"
    pub status: String,
    pub total: u64,
    pub done: u64,
    pub speed: u64,
    pub upload_speed: u64,
    pub connections: u32,
    pub seeders: u32,
    /// all chosen files are here (it may still share them)
    pub seeding: bool,
    /// the torrent's name, once known (magnet links learn it first)
    pub name: Option<String>,
    /// a magnet link got its file list: the torrent itself goes on here
    pub followed_by: Option<String>,
    pub error: Option<String>,
    /// how many pieces, and which are here (hex, a bit a piece)
    pub pieces: u32,
    pub bitfield: String,
    /// the trackers it asks
    pub trackers: Vec<String>,
    /// bytes sent to others
    pub upload_total: u64,
    /// raw wire bytes received in this live session (updates every 16 KB chunk,
    /// unlike `done` which only advances after a full piece passes SHA-1)
    pub fetched_bytes: u64,
}

/// One person a torrent is connected to.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Peer {
    pub address: String,
    pub down: u64,
    pub up: u64,
    /// how much of the torrent they have (0..1; below 0: not known)
    pub have: f32,
    pub seeder: bool,
}

/// How much of the pieces a bitfield (hex) says are there (0..1).
pub fn share_of(bitfield: &str) -> f32 {
    if bitfield.is_empty() {
        return 0.0;
    }
    let ones: u32 = bitfield.chars().filter_map(|c| c.to_digit(16)).map(|d| d.count_ones()).sum();
    ones as f32 / (bitfield.len() as f32 * 4.0)
}

/// Which pieces are here, as up to `n` runs: (from, to, here) in 0..1.
pub fn piece_runs(bitfield: &str, pieces: u32, n: usize) -> Vec<(f32, f32, bool)> {
    if pieces == 0 || bitfield.is_empty() || n == 0 {
        return Vec::new();
    }
    let has = |i: u32| -> bool {
        let c = bitfield.as_bytes().get((i / 4) as usize).and_then(|c| (*c as char).to_digit(16)).unwrap_or(0);
        c & (8 >> (i % 4)) != 0
    };
    let cells = (pieces as usize).min(n);
    let mut out: Vec<(f32, f32, bool)> = Vec::new();
    for cell in 0..cells {
        let a = (cell as u64 * pieces as u64 / cells as u64) as u32;
        let b = (((cell as u64 + 1) * pieces as u64 / cells as u64) as u32).max(a + 1);
        // a cell is "here" when all its pieces are
        let here = (a..b).all(has);
        let (from, to) = (cell as f32 / cells as f32, (cell + 1) as f32 / cells as f32);
        match out.last_mut() {
            Some(last) if last.2 == here => last.1 = to,
            _ => out.push((from, to, here)),
        }
    }
    out
}

/// Public trackers added to every torrent (the torrent's own come first).
/// Long-running, open ones that answer most torrents.
pub const PUBLIC_TRACKERS: &[&str] = &[
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://exodus.desync.com:6969/announce",
    "udp://explodie.org:6969/announce",
    "udp://open.demonii.com:1337/announce",
    "udp://tracker.dler.org:6969/announce",
    "udp://tracker.tiny-vps.com:6969/announce",
    "udp://tracker.openbittorrent.com:6969/announce",
    "udp://tracker.bittor.pw:1337/announce",
    "udp://opentracker.io:6969/announce",
    "udp://tracker.tryhackx.org:6969/announce",
    "https://tracker.tamersunion.org:443/announce",
    "http://tracker.opentrackr.org:1337/announce",
];

/// Extra high-uptime trackers automatically injected in Torrent Turbo Mode
/// to maximize swarm discovery and reachable seeders.
pub const TURBO_TRACKERS: &[&str] = &[
    "udp://tracker.opentrackr.org:1337/announce",
    "udp://open.demonii.com:1337/announce",
    "udp://open.stealth.si:80/announce",
    "udp://tracker.torrent.eu.org:451/announce",
    "udp://exodus.desync.com:6969/announce",
    "udp://explodie.org:6969/announce",
    "udp://tracker.dler.org:6969/announce",
    "udp://tracker.tiny-vps.com:6969/announce",
    "udp://tracker.openbittorrent.com:6969/announce",
    "udp://tracker.bittor.pw:1337/announce",
    "udp://opentracker.io:6969/announce",
    "udp://tracker.tryhackx.org:6969/announce",
    "udp://tracker-udp.gbitt.info:80/announce",
    "udp://retracker01-msk-virt.corbina.net:80/announce",
    "udp://tracker.theoks.net:6969/announce",
    "udp://tracker.filemail.com:6969/announce",
    "udp://tracker.moeking.me:6969/announce",
    "udp://tracker1.bt.moack.co.kr:80/announce",
    "udp://p4p.arenabg.com:1337/announce",
    "udp://tracker.auctor.tv:6969/announce",
    "udp://movies.zsw.ca:6969/announce",
    "udp://bt.ktrackers.com:6666/announce",
    "udp://tracker.0x7c0.com:6969/announce",
    "udp://tracker.fnix.net:6969/announce",
    "udp://wepzone.net:6969/announce",
    "udp://evan.im:6969/announce",
    "udp://tracker.gmi.gd:6969/announce",
    "udp://tracker.srv00.com:6969/announce",
    "udp://tracker.qu.ax:6969/announce",
    "udp://isk.richardsw.club:6969/announce",
    "udp://t.overflow.biz:6969/announce",
    "udp://d40969.acod.regrucolo.ru:6969/announce",
    "https://tracker.tamersunion.org:443/announce",
    "https://tracker.gbitt.info:443/announce",
    "https://tracker.loligirl.cn:443/announce",
    "https://tracker.renfei.net:443/announce",
    "http://tracker.opentrackr.org:1337/announce",
    "http://tracker.bt4g.com:2095/announce",
    "http://tracker.mywaifu.best:6969/announce",
    "http://tracker.files.fm:6969/announce",
];

/// Options for one torrent.
#[derive(Debug, Clone, Default)]
pub struct AddOptions {
    pub dir: PathBuf,
    /// files to get, 1-based ("1,3-5"); `None` = all
    pub select: Option<String>,
    /// the download's own limit, KB/s (0 = only the limit of all downloads)
    pub download_limit_kb: u64,
    /// check every piece on the disk again (not what was noted of them)
    pub check: bool,
    /// the first and last pieces of the biggest file first (a video plays sooner)
    pub first_last: bool,
    /// trackers the user added (besides the torrent's own and the public ones)
    pub trackers: Vec<String>,
    /// high-throughput Turbo Mode (450 peers, 8 MB pipeline, extra trackers)
    pub turbo: bool,
}

/// An address a tracker can have (udp, http, https; no spaces or commas).
pub fn is_tracker(t: &str) -> bool {
    let l = t.trim().to_ascii_lowercase();
    (l.starts_with("udp://") || l.starts_with("http://") || l.starts_with("https://"))
        && t.len() < 1024
        && !t.contains([',', ' ', '\n', '\r'])
        && url::Url::parse(t.trim()).is_ok()
}

/// One file of a running torrent.
#[derive(Debug, Clone, PartialEq)]
pub struct FileState {
    /// its number in the torrent (1-based)
    pub index: usize,
    pub path: PathBuf,
    pub size: u64,
    pub done: u64,
    /// one of the files the user wants (the others only get the bits of
    /// pieces they share with those)
    pub selected: bool,
}

/// Common incomplete-file suffixes appended by other torrent clients / downloaders.
pub const EXTERNAL_TEMP_EXTS: &[(&str, &str)] = &[
    (".!qB", "qBittorrent"),
    (".!ut", "uTorrent / BitTorrent"),
    (".!bt", "BitTorrent"),
    (".part", "Transmission / aria2"),
    (".bc!", "BitComet"),
    (".fdmdownload", "Free Download Manager"),
    (".incomplete", "Other torrent client"),
    (".dlpart", "Other torrent client"),
    (".crdownload", "Browser"),
    (".tmp", "Temporary file"),
];

/// Strip a known temporary suffix (case-insensitive) from a filename, returning `(clean_name, ext, client_hint)`.
pub fn strip_temp_suffix(name: &str) -> (String, Option<&'static str>, Option<&'static str>) {
    let lower = name.to_ascii_lowercase();
    for &(ext, client) in EXTERNAL_TEMP_EXTS {
        if lower.ends_with(&ext.to_ascii_lowercase()) && name.len() > ext.len() {
            let clean = name[..name.len() - ext.len()].to_string();
            return (clean, Some(ext), Some(client));
        }
    }
    (name.to_string(), None, None)
}

/// Verification status of one file inside a torrent when checking an existing
/// incomplete download from another program.
#[derive(Debug, Clone, PartialEq)]
pub struct VerifiedFile {
    /// 1-based torrent file index
    pub index: usize,
    /// Relative path inside the torrent (forward slashes)
    pub path: String,
    /// Expected full file size in bytes
    pub size: u64,
    /// Matched existing file on disk (if any)
    pub found_path: Option<PathBuf>,
    /// Exact target path expected by Download Desk Manager under `resolved_save_dir`
    pub target_path: PathBuf,
    /// Temporary suffix detected on the existing file (e.g. ".!qB", ".!ut")
    pub temp_ext: Option<String>,
    /// Likely external client that created the incomplete file
    pub client_hint: Option<String>,
    /// Actual file length currently on disk
    pub disk_bytes: u64,
    /// SHA-1 verified bytes belonging to this file
    pub verified_bytes: u64,
    /// Total pieces touching this file
    pub total_pieces: u32,
    /// Verified valid pieces touching this file
    pub verified_pieces: u32,
}

impl VerifiedFile {
    pub fn percent(&self) -> f32 {
        if self.size == 0 {
            if self.found_path.is_some() { 100.0 } else { 0.0 }
        } else {
            ((self.verified_bytes as f64 / self.size as f64) * 100.0).clamp(0.0, 100.0) as f32
        }
    }
}

/// Summary of checking an existing incomplete torrent download from another client.
#[derive(Debug, Clone, PartialEq)]
pub struct VerifyReport {
    pub info: TorrentInfo,
    /// Save folder to pass to Download Desk Manager when resuming
    pub resolved_save_dir: PathBuf,
    pub total_pieces: u32,
    pub verified_pieces: u32,
    pub total_bytes: u64,
    pub verified_bytes: u64,
    pub matched_files: usize,
    pub total_files: usize,
    pub detected_client: Option<String>,
    /// `(source_path, target_path)` pairs to rename/move before resuming
    pub temp_renames: Vec<(PathBuf, PathBuf)>,
    pub files: Vec<VerifiedFile>,
    pub cancelled: bool,
}

impl VerifyReport {
    pub fn percent(&self) -> f32 {
        if self.total_bytes == 0 {
            0.0
        } else {
            ((self.verified_bytes as f64 / self.total_bytes as f64) * 100.0).clamp(0.0, 100.0) as f32
        }
    }
    pub fn remaining_bytes(&self) -> u64 {
        self.total_bytes.saturating_sub(self.verified_bytes)
    }
}

struct StreamEntry {
    /// None for BEP-47 padding files; Some(idx into report.files) for real files
    real_idx: Option<usize>,
    offset: u64,
    len: u64,
}

struct PieceSpec {
    info: TorrentInfo,
    piece_len: u64,
    hashes: Vec<[u8; 20]>,
    entries: Vec<StreamEntry>,
    stream_total: u64,
}

fn parse_piece_spec(data: &[u8]) -> anyhow::Result<PieceSpec> {
    let info = parse_torrent(data)?;
    let root = Reader { data, pos: 0, depth: 0 }.value()?;
    let idict = root.get("info").ok_or_else(|| anyhow!("not a torrent file"))?;
    let piece_len = idict
        .get("piece length")
        .and_then(Ben::int)
        .filter(|&n| n > 0)
        .ok_or_else(|| anyhow!("missing piece length in .torrent"))? as u64;
    let raw_pieces = match idict.get("pieces") {
        Some(Ben::Bytes(b)) if !b.is_empty() && b.len().is_multiple_of(20) => b,
        _ => bail!("missing or invalid SHA-1 piece hashes in .torrent"),
    };
    let hashes: Vec<[u8; 20]> = raw_pieces
        .chunks_exact(20)
        .map(|c| {
            let mut h = [0u8; 20];
            h.copy_from_slice(c);
            h
        })
        .collect();

    let mut entries = Vec::new();
    let mut offset = 0u64;
    let mut real_cursor = 0usize;
    if let Some(list) = idict.get("files") {
        for f in list.list() {
            let parts = f.get("path.utf-8").or_else(|| f.get("path")).map(Ben::list).unwrap_or(&[]);
            let path: Vec<String> = parts.iter().filter_map(Ben::text).collect();
            let pad = f.get("attr").and_then(Ben::text).map(|a| a.contains('p')).unwrap_or(false)
                || path.first().map(|p| p.starts_with(".pad")).unwrap_or(false);
            let len = f.get("length").and_then(Ben::int).unwrap_or(0).max(0) as u64;
            let real_idx = if pad {
                None
            } else {
                let idx = real_cursor;
                real_cursor += 1;
                Some(idx)
            };
            entries.push(StreamEntry { real_idx, offset, len });
            offset = offset.saturating_add(len);
        }
    } else {
        let len = idict.get("length").and_then(Ben::int).unwrap_or(0).max(0) as u64;
        entries.push(StreamEntry { real_idx: Some(0), offset: 0, len });
        offset = len;
    }

    Ok(PieceSpec { info, piece_len, hashes, entries, stream_total: offset })
}

fn safe_rel_path(torrent_rel: &str) -> PathBuf {
    let mut p = PathBuf::new();
    for part in torrent_rel.split('/') {
        p.push(safe_part(part));
    }
    p
}

/// Probe `base / rel` and `base / rel + temp_ext` for an existing file on disk.
fn find_candidate_file(base: &Path, rel: &Path) -> Option<(PathBuf, Option<String>, Option<String>)> {
    let exact = base.join(rel);
    if exact.is_file() {
        return Some((exact, None, None));
    }
    let name = exact.file_name()?.to_string_lossy().to_string();
    let parent = exact.parent()?;
    for &(ext, client) in EXTERNAL_TEMP_EXTS {
        let cand = parent.join(format!("{name}{ext}"));
        if cand.is_file() {
            return Some((cand, Some(ext.to_string()), Some(client.to_string())));
        }
        // case-insensitive fallback on suffix (e.g. .!qb vs .!qB)
        let cand_low = parent.join(format!("{name}{}", ext.to_ascii_lowercase()));
        if cand_low != cand && cand_low.is_file() {
            return Some((cand_low, Some(ext.to_string()), Some(client.to_string())));
        }
    }
    None
}

/// Inspect an existing file or folder downloaded (partially or completely) by
/// another torrent client or download manager, verify every piece against the
/// `.torrent` SHA-1 hashes, and compute how to resume cleanly in Download Desk Manager.
pub fn verify_external_files<F>(
    torrent_bytes: &[u8],
    existing_path: &Path,
    cancel: &std::sync::atomic::AtomicBool,
    mut on_progress: F,
) -> anyhow::Result<VerifyReport>
where
    F: FnMut(u32, u32),
{
    use std::io::{Read, Seek, SeekFrom};
    use std::sync::atomic::Ordering;

    let spec = parse_piece_spec(torrent_bytes)?;
    let info = &spec.info;
    let top_safe = safe_part(&info.name);
    let total_pieces = spec.hashes.len() as u32;

    // 1. Resolve save_dir & match each file on disk
    let resolved_save_dir: PathBuf;
    let mut matched: Vec<Option<(PathBuf, Option<String>, Option<String>)>> = vec![None; info.files.len()];

    if !info.multi {
        // Single-file torrent
        let target_rel = PathBuf::from(&top_safe);
        if existing_path.is_file() {
            resolved_save_dir = existing_path.parent().unwrap_or_else(|| Path::new(".")).to_path_buf();
            let fname = existing_path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
            let (_, ext, client) = strip_temp_suffix(&fname);
            matched[0] = Some((
                existing_path.to_path_buf(),
                ext.map(String::from),
                client.map(String::from),
            ));
        } else {
            resolved_save_dir = existing_path.to_path_buf();
            matched[0] = find_candidate_file(existing_path, &target_rel).or_else(|| {
                let raw_rel = PathBuf::from(&info.name);
                if raw_rel != target_rel {
                    find_candidate_file(existing_path, &raw_rel)
                } else {
                    None
                }
            });
        }
    } else {
        // Multi-file torrent: determine whether user picked the parent dir, the torrent's own dir, or a file inside
        let search_dir = if existing_path.is_file() {
            // Try walking up based on the file's relative path in the torrent
            let fname = existing_path.file_name().map(|n| n.to_string_lossy().to_string()).unwrap_or_default();
            let (clean_name, _, _) = strip_temp_suffix(&fname);
            let mut found_root: Option<PathBuf> = None;
            for f in &info.files {
                let parts: Vec<String> = f.path.split('/').map(safe_part).collect();
                if parts.last().is_some_and(|last| last.eq_ignore_ascii_case(&clean_name)) {
                    let mut p = existing_path.to_path_buf();
                    for _ in 0..parts.len() {
                        if let Some(par) = p.parent() {
                            p = par.to_path_buf();
                        }
                    }
                    found_root = Some(p);
                    break;
                }
            }
            found_root.unwrap_or_else(|| existing_path.parent().unwrap_or_else(|| Path::new(".")).to_path_buf())
        } else {
            existing_path.to_path_buf()
        };

        // Candidate A: files are inside `search_dir / top_safe / <rel>` (user picked parent folder)
        let nested_base = search_dir.join(&top_safe);
        let hits_a: Vec<_> = info
            .files
            .iter()
            .map(|f| find_candidate_file(&nested_base, &safe_rel_path(&f.path)))
            .collect();
        let count_a = hits_a.iter().filter(|h| h.is_some()).count();

        // Candidate B: files are directly inside `search_dir / <rel>` (user picked the torrent folder itself)
        let hits_b: Vec<_> = info
            .files
            .iter()
            .map(|f| find_candidate_file(&search_dir, &safe_rel_path(&f.path)))
            .collect();
        let count_b = hits_b.iter().filter(|h| h.is_some()).count();

        if count_b > count_a {
            matched = hits_b;
            // If search_dir is already named `top_safe`, its parent IS the exact save_dir!
            let same_name = search_dir
                .file_name()
                .is_some_and(|n| n.to_string_lossy().eq_ignore_ascii_case(&top_safe));
            if same_name {
                if let Some(par) = search_dir.parent() {
                    resolved_save_dir = par.to_path_buf();
                } else {
                    resolved_save_dir = search_dir;
                }
            } else {
                // User's folder has a different name; we'll place matched files under `search_dir / top_safe` on resume
                resolved_save_dir = search_dir;
            }
        } else {
            matched = hits_a;
            resolved_save_dir = search_dir;
        }
    }

    // Build VerifiedFile records & open file handles for hashing
    let mut files = Vec::with_capacity(info.files.len());
    let mut temp_renames = Vec::new();
    let mut detected_client: Option<String> = None;
    let mut open_files: Vec<Option<(std::fs::File, u64)>> = Vec::with_capacity(info.files.len());

    for (i, tf) in info.files.iter().enumerate() {
        let target_path = if info.multi {
            resolved_save_dir.join(&top_safe).join(safe_rel_path(&tf.path))
        } else {
            resolved_save_dir.join(&top_safe)
        };
        let (found_path, temp_ext, client_hint, disk_bytes, handle) = match matched[i].take() {
            Some((p, ext, client)) => {
                if detected_client.is_none() {
                    detected_client = client.clone();
                }
                let (len, fh) = match std::fs::File::open(&p) {
                    Ok(f) => {
                        let l = f.metadata().map(|m| m.len()).unwrap_or(0);
                        (l, Some((f, l)))
                    }
                    Err(_) => (0, None),
                };
                if p != target_path {
                    temp_renames.push((p.clone(), target_path.clone()));
                }
                (Some(p), ext, client, len, fh)
            }
            None => (None, None, None, 0, None),
        };
        open_files.push(handle);
        files.push(VerifiedFile {
            index: tf.index,
            path: tf.path.clone(),
            size: tf.size,
            found_path,
            target_path,
            temp_ext,
            client_hint,
            disk_bytes,
            verified_bytes: 0,
            total_pieces: 0,
            verified_pieces: 0,
        });
    }

    // Precompute total_pieces touching each file
    for entry in &spec.entries {
        if let Some(ridx) = entry.real_idx {
            if entry.len == 0 {
                continue;
            }
            let p_start = (entry.offset / spec.piece_len) as u32;
            let p_end = ((entry.offset + entry.len - 1) / spec.piece_len) as u32;
            if let Some(vf) = files.get_mut(ridx) {
                vf.total_pieces = p_end.saturating_sub(p_start) + 1;
            }
        }
    }

    // 2. Exact SHA-1 piece-by-piece verification
    let mut verified_pieces = 0u32;
    let mut verified_bytes = 0u64;
    let mut cancelled = false;
    let mut buf = vec![0u8; 64 * 1024];
    let mut entry_cursor = 0usize;

    for (p_idx, expected) in spec.hashes.iter().enumerate() {
        if cancel.load(Ordering::Relaxed) {
            cancelled = true;
            break;
        }
        let p_start = (p_idx as u64).saturating_mul(spec.piece_len);
        if p_start >= spec.stream_total {
            break;
        }
        let p_end = p_start.saturating_add(spec.piece_len).min(spec.stream_total);
        let p_size = p_end - p_start;

        // Advance cursor to first entry ending after p_start
        while entry_cursor < spec.entries.len()
            && spec.entries[entry_cursor].offset.saturating_add(spec.entries[entry_cursor].len) <= p_start
        {
            entry_cursor += 1;
        }

        // Gather all entries overlapping [p_start, p_end)
        let mut overlaps: Vec<(Option<usize>, u64, u64)> = Vec::new();
        let mut can_verify = true;
        let mut cur = entry_cursor;
        let mut pos = p_start;
        while pos < p_end && cur < spec.entries.len() {
            let e = &spec.entries[cur];
            if e.len == 0 {
                cur += 1;
                continue;
            }
            let e_end = e.offset.saturating_add(e.len);
            let seg_end = p_end.min(e_end);
            let seg_len = seg_end - pos;
            let file_off = pos - e.offset;
            if let Some(ridx) = e.real_idx {
                match open_files.get(ridx).and_then(|o| o.as_ref()) {
                    Some((_, disk_len)) if *disk_len >= file_off + seg_len => {
                        overlaps.push((Some(ridx), file_off, seg_len));
                    }
                    _ => {
                        can_verify = false;
                        break;
                    }
                }
            } else {
                // Padding file: always zero bytes per BEP 47
                overlaps.push((None, 0, seg_len));
            }
            pos = seg_end;
            if pos >= e_end {
                cur += 1;
            }
        }

        if can_verify && pos == p_end {
            let mut ctx = ring::digest::Context::new(&ring::digest::SHA1_FOR_LEGACY_USE_ONLY);
            let mut io_ok = true;
            for &(opt_ridx, file_off, seg_len) in &overlaps {
                match opt_ridx {
                    Some(ridx) => {
                        let Some((ref mut fh, _)) = open_files[ridx] else {
                            io_ok = false;
                            break;
                        };
                        if fh.seek(SeekFrom::Start(file_off)).is_err() {
                            io_ok = false;
                            break;
                        }
                        let mut left = seg_len;
                        while left > 0 {
                            let take = (left as usize).min(buf.len());
                            if fh.read_exact(&mut buf[..take]).is_err() {
                                io_ok = false;
                                break;
                            }
                            ctx.update(&buf[..take]);
                            left -= take as u64;
                        }
                    }
                    None => {
                        let zeros = [0u8; 4096];
                        let mut left = seg_len;
                        while left > 0 {
                            let take = (left as usize).min(zeros.len());
                            ctx.update(&zeros[..take]);
                            left -= take as u64;
                        }
                    }
                }
                if !io_ok {
                    break;
                }
            }
            if io_ok {
                let digest = ctx.finish();
                if digest.as_ref() == expected {
                    verified_pieces += 1;
                    verified_bytes = verified_bytes.saturating_add(p_size);
                    for &(opt_ridx, _, seg_len) in &overlaps {
                        if let Some(ridx) = opt_ridx {
                            if let Some(vf) = files.get_mut(ridx) {
                                vf.verified_bytes = vf.verified_bytes.saturating_add(seg_len).min(vf.size);
                                vf.verified_pieces += 1;
                            }
                        }
                    }
                }
            }
        }

        if (p_idx + 1).is_multiple_of(16) || p_idx + 1 == spec.hashes.len() {
            on_progress((p_idx + 1) as u32, total_pieces);
        }
    }

    let matched_files = files.iter().filter(|f| f.found_path.is_some()).count();
    let total_files = files.len();
    let total_bytes = info.total;
    // Cap verified_bytes to real file total (exclude padding bytes)
    let real_verified: u64 = files.iter().map(|f| f.verified_bytes).sum();
    let verified_bytes = real_verified.min(total_bytes);

    Ok(VerifyReport {
        info: spec.info,
        resolved_save_dir,
        total_pieces,
        verified_pieces,
        total_bytes,
        verified_bytes,
        matched_files,
        total_files,
        detected_client,
        temp_renames,
        files,
        cancelled,
    })
}

/// Prepare verified incomplete files from another torrent client so Download Desk
/// Manager can seamlessly check & resume them without re-downloading verified pieces:
/// renames temporary extensions (`.!qB`, `.!ut`, `.part`, `.bc!`, etc.) to their
/// exact torrent target paths without overwriting unrelated existing files.
pub fn prepare_external_resume(report: &VerifyReport) -> anyhow::Result<usize> {
    let mut moved = 0usize;
    for (from, to) in &report.temp_renames {
        if from == to || !from.exists() {
            continue;
        }
        if let Some(parent) = to.parent() {
            std::fs::create_dir_all(parent)?;
        }
        if to.exists() {
            // Avoid clobbering an existing file unless it's 0 bytes
            let dst_len = std::fs::metadata(to).map(|m| m.len()).unwrap_or(1);
            if dst_len > 0 {
                continue;
            }
            let _ = std::fs::remove_file(to);
        }
        std::fs::rename(from, to)?;
        // Clean stale aria2 sidecar if present
        let aria = PathBuf::from(format!("{}.aria2", to.display()));
        if aria.is_file() {
            let _ = std::fs::remove_file(aria);
        }
        moved += 1;
    }
    Ok(moved)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn ben_str(s: &str) -> String {
        format!("{}:{s}", s.len())
    }

    #[test]
    fn reads_a_multi_file_torrent() {
        let t = format!(
            "d8:announce{}4:infod5:filesld6:lengthi100e4:pathl{}{}eed6:lengthi5e4:pathl{}eed4:attr1:p6:lengthi7e4:pathl{}eee4:name{}12:piece lengthi16384e6:pieces0:ee",
            ben_str("http://t/a"),
            ben_str("Season 1"),
            ben_str("ep1.mkv"),
            ben_str("readme.txt"),
            ben_str(".pad"),
            ben_str("My Show")
        );
        let i = parse_torrent(t.as_bytes()).unwrap();
        assert_eq!(i.name, "My Show");
        assert_eq!(i.files, vec![
            TorrentFile { path: "Season 1/ep1.mkv".into(), size: 100, index: 1 },
            TorrentFile { path: "readme.txt".into(), size: 5, index: 2 },
        ]);
        assert_eq!(i.total, 105);
        assert!(i.multi);
        assert_eq!(i.trackers, vec!["http://t/a".to_string()]);
        assert_eq!(i.info_hash.as_deref().map(str::len), Some(40));
        assert!(safe_paths(&i).is_empty(), "nothing to change");
    }

    #[test]
    fn unsafe_names_are_written_safely() {
        let t = format!(
            "d4:infod5:filesld6:lengthi1e4:pathl{}{}eed6:lengthi1e4:pathl{}eed6:lengthi1e4:pathl{}eee4:name{}ee",
            ben_str(".."),
            ben_str("evil.exe"),
            ben_str("CON"),
            ben_str("ok.txt"),
            ben_str("Show")
        );
        let i = parse_torrent(t.as_bytes()).unwrap();
        let out = safe_paths(&i);
        assert_eq!(out.len(), 2, "{out:?}");
        assert_eq!(out[0], (1, "Show/_/evil.exe".to_string()));
        assert!(!out[1].1.ends_with("/CON"), "{out:?}");
        assert!(out.iter().all(|(_, p)| !p.split('/').any(|x| x == "..")));
        // a torrent whose own name leads out
        let t = format!("d4:infod6:lengthi3e4:name{}ee", ben_str("../../x.exe"));
        let i = parse_torrent(t.as_bytes()).unwrap();
        let out = safe_paths(&i);
        assert_eq!(out.len(), 1);
        assert!(!out[0].1.contains(['/', '\\']) && out[0].1 != "..", "a name, never a way out: {out:?}");
        assert!(stays_inside(Path::new("/d/a/b.txt"), Path::new("/d")));
        assert!(!stays_inside(Path::new("/d/../e.txt"), Path::new("/d")));
        assert!(!stays_inside(Path::new("/e/x"), Path::new("/d")));
        assert!(stays_inside(Path::new("/d/./a/b"), Path::new("/d/")));
    }

    #[test]
    fn magnets_trackers_and_pieces() {
        let t = format!("d8:announce{}4:infod6:lengthi3e4:name{}ee", ben_str("udp://t.test:1/a"), ben_str("a b"));
        let m = magnet_of(t.as_bytes()).unwrap();
        assert!(m.starts_with("magnet:?xt=urn:btih:") && m.contains("&dn=a%20b") && m.contains("&tr=udp%3A%2F%2Ft%2Etest%3A1%2Fa"), "{m}");
        assert!(is_magnet(&m));
        assert!(is_tracker("udp://tracker.test:80/announce"));
        assert!(!is_tracker("udp://a,b"));
        assert!(!is_tracker("file:///etc/passwd"));
        assert!((share_of("f0") - 0.5).abs() < 1e-6);
        // 8 pieces, the first 4 here
        let runs = piece_runs("f0", 8, 100);
        assert_eq!(runs, vec![(0.0, 0.5, true), (0.5, 1.0, false)]);
    }

    #[test]
    fn reads_a_single_file_torrent_and_refuses_junk() {
        let t = format!("d4:infod6:lengthi42e4:name{}ee", ben_str("film.mp4"));
        let i = parse_torrent(t.as_bytes()).unwrap();
        assert_eq!(i.files, vec![TorrentFile { path: "film.mp4".into(), size: 42, index: 1 }]);
        assert!(parse_torrent(b"<html>").is_err());
        assert!(parse_torrent(b"d4:infod6:lengthi42e4:name99:x").is_err());
        assert!(parse_torrent(&b"l".repeat(200)).is_err());
    }

    #[test]
    fn magnet_links() {
        let m = "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Big+Film%20(2024)&tr=udp%3A%2F%2Ft";
        assert!(is_magnet(m));
        assert!(is_torrent_source(m));
        assert!(is_torrent_source(r"C:\Users\a\Downloads\x.torrent"));
        assert!(!is_torrent_source("https://site/x.torrent"));
        assert!(!is_magnet("magnet:?xt=urn:sha1:abc"));
        assert_eq!(magnet_name(m).as_deref(), Some("Big Film (2024)"));
        assert_eq!(magnet_name("magnet:?xt=urn:btih:00"), None);
    }

    #[test]
    fn verifies_and_resumes_incomplete_external_files() {
        use std::sync::atomic::AtomicBool;

        // Build a valid single-file .torrent with 4 pieces of 16 KiB each
        let piece_len = 16384usize;
        let full_data: Vec<u8> = (0..(piece_len * 4)).map(|i| ((i * 31 + 7) & 0xff) as u8).collect();
        let mut pieces = Vec::new();
        for chunk in full_data.chunks(piece_len) {
            let d = ring::digest::digest(&ring::digest::SHA1_FOR_LEGACY_USE_ONLY, chunk);
            pieces.extend_from_slice(d.as_ref());
        }
        let mut torrent = Vec::new();
        torrent.extend_from_slice(b"d4:infod6:lengthi65536e4:name9:movie.mkv12:piece lengthi16384e6:pieces80:");
        torrent.extend_from_slice(&pieces);
        torrent.extend_from_slice(b"ee");

        let dir = std::env::temp_dir().join(format!("ddm-verify-ext-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();

        // Simulate qBittorrent incomplete file (.!qB): pieces 0 & 2 valid, piece 1 corrupted, piece 3 missing (zeros)
        let mut partial = full_data.clone();
        partial[piece_len + 10] ^= 0xFF; // corrupt piece 1
        partial[piece_len * 3..].fill(0); // piece 3 missing
        let qb_file = dir.join("movie.mkv.!qB");
        std::fs::write(&qb_file, &partial).unwrap();

        let cancel = AtomicBool::new(false);
        let report = verify_external_files(&torrent, &qb_file, &cancel, |_, _| {}).unwrap();
        assert_eq!(report.total_pieces, 4);
        assert_eq!(report.verified_pieces, 2);
        assert_eq!(report.verified_bytes, (piece_len * 2) as u64);
        assert_eq!(report.detected_client.as_deref(), Some("qBittorrent"));
        assert_eq!(report.matched_files, 1);
        assert_eq!(report.resolved_save_dir, dir);
        assert_eq!(report.temp_renames.len(), 1);
        assert!((report.percent() - 50.0).abs() < 0.01);

        // Prepare resume: renames movie.mkv.!qB -> movie.mkv
        let moved = prepare_external_resume(&report).unwrap();
        assert_eq!(moved, 1);
        assert!(!qb_file.exists());
        assert!(dir.join("movie.mkv").is_file());

        // Also test multi-file torrent with .!ut extension when picking torrent's own folder
        let sub_dir = dir.join("MyPack");
        std::fs::create_dir_all(&sub_dir).unwrap();
        let f1 = vec![0xAAu8; 20000];
        let f2 = vec![0xBBu8; 12768];
        let mut combined = Vec::new();
        combined.extend_from_slice(&f1);
        combined.extend_from_slice(&f2);
        let mut mp = Vec::new();
        for chunk in combined.chunks(piece_len) {
            let d = ring::digest::digest(&ring::digest::SHA1_FOR_LEGACY_USE_ONLY, chunk);
            mp.extend_from_slice(d.as_ref());
        }
        let mut mt = Vec::new();
        mt.extend_from_slice(
            b"d4:infod5:filesld6:lengthi20000e4:pathl5:a.bineed6:lengthi12768e4:pathl5:b.bineee4:name6:MyPack12:piece lengthi16384e6:pieces40:",
        );
        mt.extend_from_slice(&mp);
        mt.extend_from_slice(b"ee");
        std::fs::write(sub_dir.join("a.bin.!ut"), &f1).unwrap();
        std::fs::write(sub_dir.join("b.bin"), &f2).unwrap();

        let r2 = verify_external_files(&mt, &sub_dir, &cancel, |_, _| {}).unwrap();
        assert_eq!(r2.resolved_save_dir, dir);
        assert_eq!(r2.verified_pieces, 2);
        assert_eq!(r2.verified_bytes, 32768);
        assert_eq!(r2.detected_client.as_deref(), Some("uTorrent / BitTorrent"));
        assert_eq!(r2.temp_renames.len(), 1);
        assert_eq!(prepare_external_resume(&r2).unwrap(), 1);
        assert!(sub_dir.join("a.bin").is_file());

        let _ = std::fs::remove_dir_all(&dir);
    }

}
