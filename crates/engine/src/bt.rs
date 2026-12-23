//! Torrents, shared by librqbit inside the program (no helper program).
//!
//! One session for the whole program, started when the first torrent needs
//! it. It remembers which pieces of each torrent are on the disk (a stopped
//! torrent goes on without checking every piece again, after a restart too)
//! and the people it found (the DHT list), in the program's own folder.
//!
//! Files are written by our own store ([`SafeFiles`]): every part of a name
//! made safe for Windows first, the same way the .torrent window shows it.

use crate::sync::LockOk;
use crate::torrent::{
    is_magnet, is_tracker, parse_torrent, safe_part, AddOptions, FileState, Peer, TorrentStatus, PUBLIC_TRACKERS,
    TURBO_TRACKERS,
};
use anyhow::{anyhow, bail, Context};
use librqbit::api::TorrentIdOrHash;
use librqbit::limits::LimitsConfig;
use librqbit::storage::filesystem::FilesystemStorageFactory;
use librqbit::storage::{StorageFactory, StorageFactoryExt, TorrentStorage};
use librqbit::{
    AddTorrent, AddTorrentOptions, AddTorrentResponse, ConnectionOptions, DhtSessionConfig, ListenerMode,
    ListenerOptions, ManagedTorrent, ManagedTorrentShared, PeerConnectionOptions, Session, SessionOptions,
    SessionPersistenceConfig, TorrentMetadata, TorrentStatsState,
};
use librqbit_core::hash_id::Id20;
use librqbit_core::lengths::ValidPieceIndex;
use std::any::TypeId;
use std::collections::{BTreeMap, HashMap, HashSet};
use std::fs::{File, OpenOptions};
use std::io::IoSlice;
use std::num::NonZeroU32;
use std::path::{Path, PathBuf};
use std::str::FromStr;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, Weak};
use std::time::{Duration, Instant};

/// Normal RAM write-coalescing budget (32 MB) and Turbo Mode budget (96 MB).
const CACHE_BUDGET_NORMAL: usize = 32 << 20;
const CACHE_BUDGET_TURBO: usize = 96 << 20;
/// Optimal contiguous sequential disk write chunk (4 MB).
const FLUSH_EXTENT_THRESHOLD: usize = 4 << 20;

/// Normal and Turbo Mode peer pool limits.
const PEER_LIMIT_NORMAL: usize = 200;
const PEER_LIMIT_TURBO: usize = 450;

type Handle = Arc<ManagedTorrent>;

/// Where each file of a torrent goes, under the folder it is saved in: a
/// torrent of many files in a folder of its own name, every part of every
/// name made safe ("CON", "a:b", "x." can't be kept by Windows as they are).
pub fn disk_paths(metadata: &TorrentMetadata) -> Vec<Option<PathBuf>> {
    let info = metadata.info.info();
    let many = info.files.is_some();
    let top = metadata.info.name().map(|n| safe_part(&n)).unwrap_or_else(|| "torrent".into());
    metadata
        .file_infos
        .iter()
        .map(|f| {
            if f.attrs.padding {
                return None;
            }
            let mut p = PathBuf::new();
            if many {
                p.push(&top);
            }
            for part in f.relative_filename.to_string_lossy().split(['/', '\\']) {
                if !part.is_empty() {
                    p.push(safe_part(part));
                }
            }
            Some(p)
        })
        .collect()
}

/// Each torrent's folder (by its id): librqbit keeps it to itself.
type Folders = Arc<Mutex<HashMap<String, PathBuf>>>;

/// Coalescing in-memory write-back cache for incoming 16 KB torrent blocks.
///
/// Merges adjacent/overlapping blocks into contiguous multi-megabyte extents so:
/// 1. SHA-1 piece verification (`pread_exact`) hits RAM directly (zero disk read!)
/// 2. Disk writes go out as large sequential writes (2-4 MB) instead of thousands
///    of random 16 KB syscalls that stall NTFS / HDD / antivirus scanners.
struct WriteCache {
    /// file_id -> sorted non-overlapping, non-adjacent (offset -> bytes)
    extents: HashMap<usize, BTreeMap<u64, Vec<u8>>>,
    total_bytes: usize,
}

impl WriteCache {
    fn new() -> Self {
        Self { extents: HashMap::new(), total_bytes: 0 }
    }

    fn insert(&mut self, file_id: usize, offset: u64, data: &[u8]) {
        if data.is_empty() {
            return;
        }
        let new_end = offset.saturating_add(data.len() as u64);
        let map = self.extents.entry(file_id).or_default();

        let mut start = offset;
        let mut end = new_end;
        let mut to_merge: Vec<(u64, Vec<u8>)> = Vec::new();

        if let Some((&prev_k, prev_v)) = map.range(..=offset).next_back() {
            let prev_end = prev_k.saturating_add(prev_v.len() as u64);
            if prev_end >= offset {
                // Fast path: sequential append right onto the tail of the previous extent
                let next_touches = map.range(offset..).next().is_some_and(|(&nk, _)| nk <= new_end);
                if prev_end == offset && !next_touches {
                    if let Some(v) = map.get_mut(&prev_k) {
                        v.extend_from_slice(data);
                        self.total_bytes += data.len();
                        return;
                    }
                }
                start = prev_k;
                end = end.max(prev_end);
                if let Some(v) = map.remove(&prev_k) {
                    self.total_bytes = self.total_bytes.saturating_sub(v.len());
                    to_merge.push((prev_k, v));
                }
            }
        }

        let follow_keys: Vec<u64> = map.range(offset..=end).map(|(&k, _)| k).collect();
        for k in follow_keys {
            if let Some(v) = map.remove(&k) {
                let ve = k.saturating_add(v.len() as u64);
                end = end.max(ve);
                self.total_bytes = self.total_bytes.saturating_sub(v.len());
                to_merge.push((k, v));
            }
        }

        if to_merge.is_empty() {
            self.total_bytes += data.len();
            map.insert(offset, data.to_vec());
            return;
        }

        let merged_len = (end - start) as usize;
        let mut merged = vec![0u8; merged_len];
        for (k, v) in to_merge {
            let dst = (k - start) as usize;
            merged[dst..dst + v.len()].copy_from_slice(&v);
        }
        let dst = (offset - start) as usize;
        merged[dst..dst + data.len()].copy_from_slice(data);
        self.total_bytes += merged.len();
        map.insert(start, merged);
    }

    /// Hot-path RAM hit: copies `[offset, offset + buf.len())` straight from cache
    /// when fully covered by a merged extent (typical for SHA-1 piece verification).
    fn read_if_covered(&self, file_id: usize, offset: u64, buf: &mut [u8]) -> bool {
        if buf.is_empty() {
            return true;
        }
        let Some(map) = self.extents.get(&file_id) else {
            return false;
        };
        let Some((&k, v)) = map.range(..=offset).next_back() else {
            return false;
        };
        let end = k.saturating_add(v.len() as u64);
        let want_end = offset.saturating_add(buf.len() as u64);
        if want_end <= end {
            let src = (offset - k) as usize;
            buf.copy_from_slice(&v[src..src + buf.len()]);
            true
        } else {
            false
        }
    }

    /// Pop any extents in `file_id` that overlap `[offset, offset + len)`.
    fn take_overlapping(&mut self, file_id: usize, offset: u64, len: usize) -> Vec<(u64, Vec<u8>)> {
        if len == 0 {
            return Vec::new();
        }
        let Some(map) = self.extents.get_mut(&file_id) else {
            return Vec::new();
        };
        let want_end = offset.saturating_add(len as u64);
        let mut keys = Vec::new();
        if let Some((&pk, pv)) = map.range(..=offset).next_back() {
            if pk.saturating_add(pv.len() as u64) > offset {
                keys.push(pk);
            }
        }
        for (&k, _) in map.range(offset..want_end) {
            if keys.last() != Some(&k) {
                keys.push(k);
            }
        }
        let mut out = Vec::with_capacity(keys.len());
        for k in keys {
            if let Some(v) = map.remove(&k) {
                self.total_bytes = self.total_bytes.saturating_sub(v.len());
                out.push((k, v));
            }
        }
        out
    }

    /// Pop extents in `file_id` whose size is at least `min_size` bytes.
    fn take_large_for_file(&mut self, file_id: usize, min_size: usize) -> Vec<(u64, Vec<u8>)> {
        let Some(map) = self.extents.get_mut(&file_id) else {
            return Vec::new();
        };
        let keys: Vec<u64> = map.iter().filter(|(_, v)| v.len() >= min_size).map(|(&k, _)| k).collect();
        let mut out = Vec::with_capacity(keys.len());
        for k in keys {
            if let Some(v) = map.remove(&k) {
                self.total_bytes = self.total_bytes.saturating_sub(v.len());
                out.push((k, v));
            }
        }
        out
    }

    /// True if `file_id` has an extent ready for a large sequential flush.
    fn has_large_for_file(&self, file_id: usize, min_size: usize) -> bool {
        self.extents.get(&file_id).is_some_and(|m| m.values().any(|v| v.len() >= min_size))
    }

    /// Pick the file with the most buffered bytes so one sequential flush relieves pressure fastest.
    fn heaviest_file(&self) -> Option<usize> {
        self.extents
            .iter()
            .filter_map(|(&fid, m)| {
                let sum: usize = m.values().map(|v| v.len()).sum();
                (sum > 0).then_some((fid, sum))
            })
            .max_by_key(|&(_, sum)| sum)
            .map(|(fid, _)| fid)
    }

    /// Pop extents from `file_id` (largest first, then sequential) until `total_bytes <= target`.
    fn take_file_until(&mut self, file_id: usize, target: usize) -> Vec<(u64, Vec<u8>)> {
        let Some(map) = self.extents.get_mut(&file_id) else {
            return Vec::new();
        };
        if self.total_bytes <= target || map.is_empty() {
            return Vec::new();
        }
        let mut by_size: Vec<(u64, usize)> = map.iter().map(|(&k, v)| (k, v.len())).collect();
        by_size.sort_by(|a, b| b.1.cmp(&a.1).then(a.0.cmp(&b.0)));
        let mut picked = Vec::new();
        for (k, _) in by_size {
            if self.total_bytes <= target {
                break;
            }
            if let Some(v) = map.remove(&k) {
                self.total_bytes = self.total_bytes.saturating_sub(v.len());
                picked.push((k, v));
            }
        }
        // Write in ascending file-offset order for optimal sequential disk I/O
        picked.sort_by_key(|(k, _)| *k);
        picked
    }

    fn take_file(&mut self, file_id: usize) -> Vec<(u64, Vec<u8>)> {
        let Some(map) = self.extents.remove(&file_id) else {
            return Vec::new();
        };
        let mut out = Vec::with_capacity(map.len());
        for (k, v) in map {
            self.total_bytes = self.total_bytes.saturating_sub(v.len());
            out.push((k, v));
        }
        out
    }

    fn discard_file(&mut self, file_id: usize) {
        if let Some(map) = self.extents.remove(&file_id) {
            for (_, v) in map {
                self.total_bytes = self.total_bytes.saturating_sub(v.len());
            }
        }
    }

    fn file_ids(&self) -> Vec<usize> {
        self.extents.iter().filter(|(_, m)| !m.is_empty()).map(|(&fid, _)| fid).collect()
    }
}

/// Active storage instances by torrent info-hash, so completion/seeding can flush
/// every last cached byte to disk immediately.
type ActiveStores = Arc<Mutex<HashMap<String, Weak<SafeStoreInner>>>>;

/// Our file store for librqbit: files at their safe names with RAM write coalescing.
#[derive(Clone)]
pub struct SafeFiles {
    folders: Folders,
    cache_budget: Arc<AtomicUsize>,
    stores: ActiveStores,
}

impl Default for SafeFiles {
    fn default() -> Self {
        Self {
            folders: Folders::default(),
            cache_budget: Arc::new(AtomicUsize::new(CACHE_BUDGET_NORMAL)),
            stores: ActiveStores::default(),
        }
    }
}

impl StorageFactory for SafeFiles {
    type Storage = SafeStore;

    fn create(&self, shared: &ManagedTorrentShared, _metadata: &TorrentMetadata) -> anyhow::Result<SafeStore> {
        let info_hash = shared.info_hash.as_string();
        let root = self.folders.lock_ok().get(&info_hash).cloned().context("the torrent's folder is not known")?;
        let inner = Arc::new(SafeStoreInner {
            info_hash: info_hash.clone(),
            root,
            files: Mutex::new(Arc::new(Vec::new())),
            cache: Mutex::new(WriteCache::new()),
            dirty_bytes: AtomicUsize::new(0),
            last_flush: Mutex::new(Instant::now()),
            cache_budget: self.cache_budget.clone(),
            stores: self.stores.clone(),
        });
        self.stores.lock_ok().insert(info_hash, Arc::downgrade(&inner));
        Ok(SafeStore(inner))
    }

    // librqbit keeps its notes of what is on the disk (to go on quickly) only
    // for plain files on the disk; these are such files, at safer names
    fn is_type_id(&self, type_id: TypeId) -> bool {
        type_id == TypeId::of::<Self>() || type_id == TypeId::of::<FilesystemStorageFactory>()
    }

    fn clone_box(&self) -> librqbit::storage::BoxStorageFactory {
        self.clone().boxed()
    }
}

/// One file of a torrent: where it goes, opened when first needed (the
/// files that were not chosen are mostly never made).
struct Slot {
    path: PathBuf,
    file: std::sync::OnceLock<File>,
    /// Strict lock ordering: always acquire `flush_lock` BEFORE `SafeStoreInner::cache`.
    /// Serializes disk flushes against cache-miss disk reads on the same file so
    /// cold reads never observe unflushed holes, while hot RAM hits never block.
    flush_lock: Mutex<()>,
}

struct SafeStoreInner {
    info_hash: String,
    root: PathBuf,
    files: Mutex<Arc<Vec<Option<Slot>>>>,
    cache: Mutex<WriteCache>,
    /// Lock-free mirror of `cache.total_bytes` for O(1) "anything dirty?" checks.
    dirty_bytes: AtomicUsize,
    last_flush: Mutex<Instant>,
    cache_budget: Arc<AtomicUsize>,
    stores: ActiveStores,
}

/// The files of one torrent (none for the padding between files).
pub struct SafeStore(Arc<SafeStoreInner>);

impl Drop for SafeStore {
    fn drop(&mut self) {
        let _ = self.0.flush_all();
    }
}

impl SafeStoreInner {
    fn slots(&self) -> Arc<Vec<Option<Slot>>> {
        self.files.lock_ok().clone()
    }

    fn open_slot(s: &Slot, make: bool) -> anyhow::Result<&File> {
        if let Some(f) = s.file.get() {
            return Ok(f);
        }
        if !make && !s.path.exists() {
            bail!("{} is not there yet", s.path.display());
        }
        if let Some(dir) = s.path.parent() {
            std::fs::create_dir_all(dir).with_context(|| format!("the folder {} can't be made", dir.display()))?;
        }
        let f = OpenOptions::new()
            .create(true)
            .truncate(false)
            .read(true)
            .write(true)
            .open(&s.path)
            .with_context(|| format!("{} can't be opened", s.path.display()))?;
        // a piece written far into the file: no waiting for Windows to fill
        // everything before it with zeros
        crate::fileio::make_sparse(&f);
        let _ = s.file.set(f);
        s.file.get().context("the file was not kept")
    }

    fn write_extents(slot: &Slot, extents: Vec<(u64, Vec<u8>)>) -> anyhow::Result<()> {
        if extents.is_empty() {
            return Ok(());
        }
        let f = Self::open_slot(slot, true)?;
        for (off, data) in extents {
            crate::fileio::write_at(f, &data, off)?;
        }
        Ok(())
    }

    /// Flush large sequential chunks on `prefer_file` and trim global cache below `target`.
    fn flush_pressure(&self, prefer_file: Option<usize>, target: usize) -> anyhow::Result<()> {
        let slots = self.slots();
        if let Some(fid) = prefer_file {
            if let Some(Some(slot)) = slots.get(fid) {
                let _io = slot.flush_lock.lock_ok();
                let batch = {
                    let mut c = self.cache.lock_ok();
                    let b = c.take_large_for_file(fid, FLUSH_EXTENT_THRESHOLD);
                    self.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
                    b
                };
                Self::write_extents(slot, batch)?;
            }
        }
        for _ in 0..16 {
            let next_fid = {
                let c = self.cache.lock_ok();
                if c.total_bytes <= target {
                    break;
                }
                c.heaviest_file()
            };
            let Some(fid) = next_fid else { break };
            let Some(Some(slot)) = slots.get(fid) else {
                let mut c = self.cache.lock_ok();
                c.discard_file(fid);
                self.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
                continue;
            };
            let _io = slot.flush_lock.lock_ok();
            let batch = {
                let mut c = self.cache.lock_ok();
                let b = c.take_file_until(fid, target);
                self.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
                b
            };
            if batch.is_empty() {
                break;
            }
            Self::write_extents(slot, batch)?;
        }
        *self.last_flush.lock_ok() = Instant::now();
        Ok(())
    }

    fn flush_file(&self, file_id: usize) -> anyhow::Result<()> {
        let slots = self.slots();
        let slot = match slots.get(file_id) {
            Some(Some(s)) => s,
            Some(None) => bail!("padding has no file"),
            None => bail!("no such file in the torrent"),
        };
        let _io = slot.flush_lock.lock_ok();
        let batch = {
            let mut c = self.cache.lock_ok();
            let b = c.take_file(file_id);
            self.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
            b
        };
        Self::write_extents(slot, batch)
    }

    fn flush_all(&self) -> anyhow::Result<()> {
        if self.dirty_bytes.load(Ordering::Relaxed) == 0 {
            return Ok(());
        }
        let slots = self.slots();
        let fids = self.cache.lock_ok().file_ids();
        for fid in fids {
            if let Some(Some(slot)) = slots.get(fid) {
                let _io = slot.flush_lock.lock_ok();
                let batch = {
                    let mut c = self.cache.lock_ok();
                    let b = c.take_file(fid);
                    self.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
                    b
                };
                Self::write_extents(slot, batch)?;
            } else {
                let mut c = self.cache.lock_ok();
                c.discard_file(fid);
                self.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
            }
        }
        *self.last_flush.lock_ok() = Instant::now();
        Ok(())
    }
}

impl TorrentStorage for SafeStore {
    fn init(&mut self, _shared: &ManagedTorrentShared, metadata: &TorrentMetadata) -> anyhow::Result<()> {
        let root = self.0.root.clone();
        *self.0.files.lock_ok() = Arc::new(
            disk_paths(metadata)
                .into_iter()
                .map(|p| p.map(|p| Slot { path: root.join(p), file: Default::default(), flush_lock: Mutex::new(()) }))
                .collect(),
        );
        Ok(())
    }

    fn pread_exact(&self, file_id: usize, offset: u64, buf: &mut [u8]) -> anyhow::Result<()> {
        // Fast path: full RAM hit (zero disk read during SHA-1 verification!)
        if self.0.cache.lock_ok().read_if_covered(file_id, offset, buf) {
            return Ok(());
        }
        // Cold path: serialize against any active flush on this file, flush any overlapping
        // cached extents first, then read from disk.
        let slots = self.0.slots();
        let slot = match slots.get(file_id) {
            Some(Some(s)) => s,
            Some(None) => bail!("padding has no file"),
            None => bail!("no such file in the torrent"),
        };
        let _io = slot.flush_lock.lock_ok();
        let overlap = {
            let mut c = self.0.cache.lock_ok();
            if c.read_if_covered(file_id, offset, buf) {
                return Ok(());
            }
            let ov = c.take_overlapping(file_id, offset, buf.len());
            self.0.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
            ov
        };
        if !overlap.is_empty() {
            SafeStoreInner::write_extents(slot, overlap)?;
        }
        Ok(crate::fileio::read_at(SafeStoreInner::open_slot(slot, false)?, buf, offset)?)
    }

    fn pwrite_all(&self, file_id: usize, offset: u64, buf: &[u8]) -> anyhow::Result<()> {
        let budget = self.0.cache_budget.load(Ordering::Relaxed).max(4 << 20);
        let (has_large, over_budget) = {
            let mut c = self.0.cache.lock_ok();
            c.insert(file_id, offset, buf);
            self.0.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
            (c.has_large_for_file(file_id, FLUSH_EXTENT_THRESHOLD), c.total_bytes > budget)
        };
        if has_large || over_budget {
            self.0.flush_pressure(has_large.then_some(file_id), budget * 3 / 4)?;
        }
        Ok(())
    }

    fn pwrite_all_vectored(&self, file_id: usize, offset: u64, bufs: [IoSlice<'_>; 2]) -> anyhow::Result<usize> {
        let budget = self.0.cache_budget.load(Ordering::Relaxed).max(4 << 20);
        let mut written = 0usize;
        let (has_large, over_budget) = {
            let mut c = self.0.cache.lock_ok();
            let mut off = offset;
            for slice in bufs {
                if !slice.is_empty() {
                    c.insert(file_id, off, &slice);
                    off += slice.len() as u64;
                    written += slice.len();
                }
            }
            self.0.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
            (c.has_large_for_file(file_id, FLUSH_EXTENT_THRESHOLD), c.total_bytes > budget)
        };
        if has_large || over_budget {
            self.0.flush_pressure(has_large.then_some(file_id), budget * 3 / 4)?;
        }
        Ok(written)
    }

    fn on_piece_completed(&self, _piece_index: ValidPieceIndex) -> anyhow::Result<()> {
        let dirty = self.0.dirty_bytes.load(Ordering::Relaxed);
        if dirty == 0 {
            return Ok(());
        }
        let budget = self.0.cache_budget.load(Ordering::Relaxed).max(4 << 20);
        let high_water = budget / 2;
        if dirty > high_water {
            self.0.flush_pressure(None, high_water)?;
        } else if self.0.last_flush.lock_ok().elapsed() >= Duration::from_millis(500) {
            // Periodic gentle flush so media players ("Play while downloading") and
            // small files land on disk quickly without random 16 KB thrashing.
            self.0.flush_all()?;
        }
        Ok(())
    }

    fn remove_file(&self, file_id: usize, _filename: &Path) -> anyhow::Result<()> {
        let slots = self.0.slots();
        if let Some(Some(slot)) = slots.get(file_id) {
            let _io = slot.flush_lock.lock_ok();
            {
                let mut c = self.0.cache.lock_ok();
                c.discard_file(file_id);
                self.0.dirty_bytes.store(c.total_bytes, Ordering::Relaxed);
            }
            if slot.path.exists() {
                std::fs::remove_file(&slot.path)?;
            }
        }
        Ok(())
    }

    fn remove_directory_if_empty(&self, path: &Path) -> anyhow::Result<()> {
        let dir = self.0.root.join(path);
        if dir.is_dir() && std::fs::read_dir(&dir)?.next().is_none() {
            std::fs::remove_dir(&dir)?;
        }
        Ok(())
    }

    fn ensure_file_length(&self, file_id: usize, length: u64) -> anyhow::Result<()> {
        let slots = self.0.slots();
        let Some(Some(slot)) = slots.get(file_id) else {
            return Ok(());
        };
        self.0.flush_file(file_id)?;
        let f = SafeStoreInner::open_slot(slot, true)?;
        if f.metadata()?.len() != length {
            f.set_len(length)?;
        }
        Ok(())
    }

    fn take(&self) -> anyhow::Result<Box<dyn TorrentStorage>> {
        self.0.flush_all()?;
        let next = Arc::new(SafeStoreInner {
            info_hash: self.0.info_hash.clone(),
            root: self.0.root.clone(),
            files: Mutex::new(self.0.slots()),
            cache: Mutex::new(WriteCache::new()),
            dirty_bytes: AtomicUsize::new(0),
            last_flush: Mutex::new(Instant::now()),
            cache_budget: self.0.cache_budget.clone(),
            stores: self.0.stores.clone(),
        });
        self.0.stores.lock_ok().insert(next.info_hash.clone(), Arc::downgrade(&next));
        Ok(Box::new(SafeStore(next)))
    }
}

/// What a running torrent can be changed to.
#[derive(Debug, Clone, Default, PartialEq)]
pub struct Live {
    /// files to get, 1-based ("1,3-5"); None = all
    pub select: Option<String>,
    /// trackers the user added
    pub trackers: Vec<String>,
    /// the first and last pieces of the biggest file first
    pub first_last: bool,
    /// high-throughput Turbo Mode
    pub turbo: bool,
}

/// "1,3-5" (1-based, as the window gives it) -> 0-based file numbers.
pub fn parse_select(sel: &str, count: usize) -> Vec<usize> {
    let mut out = Vec::new();
    for part in sel.split(',').map(str::trim).filter(|p| !p.is_empty()) {
        let (a, b) = match part.split_once('-') {
            Some((a, b)) => (a.trim().parse::<usize>().ok(), b.trim().parse::<usize>().ok()),
            None => {
                let n = part.parse::<usize>().ok();
                (n, n)
            }
        };
        if let (Some(a), Some(b)) = (a, b) {
            for i in a.max(1)..=b.min(count) {
                if !out.contains(&(i - 1)) {
                    out.push(i - 1);
                }
            }
        }
    }
    out.sort_unstable();
    out
}

/// The chosen files of a torrent given as its bytes.
fn h_only(select: &Option<String>, add: &AddTorrent<'_>) -> Option<Vec<usize>> {
    let AddTorrent::TorrentFileBytes(b) = add else { return None };
    let n = parse_torrent(b).ok()?.files.len();
    select.as_deref().filter(|s| !s.trim().is_empty()).map(|s| parse_select(s, n)).filter(|v| !v.is_empty())
}

/// The torrent's id (its info hash, 40 hex) from a magnet link or a .torrent file.
pub fn hash_of(source: &str) -> Option<String> {
    if is_magnet(source) {
        let i = source.to_ascii_lowercase().find("xt=urn:btih:")? + "xt=urn:btih:".len();
        let h: String = source[i..].chars().take_while(|c| c.is_ascii_alphanumeric()).collect();
        // 40 hex, or 32 base32 (either case)
        return Id20::from_str(&h).or_else(|_| Id20::from_str(&h.to_ascii_uppercase())).ok().map(|id| id.as_string());
    }
    let data = std::fs::read(source).ok()?;
    parse_torrent(&data).ok()?.info_hash
}

#[derive(Default)]
struct PeerSeen {
    at: Option<Instant>,
    /// address -> bytes from them, bytes to them
    bytes: HashMap<String, (u64, u64)>,
    /// how many sent something since the last look
    sending: u32,
}

/// The torrents of the program.
pub struct Torrents {
    data_dir: PathBuf,
    session: tokio::sync::OnceCell<Arc<Session>>,
    seen: Mutex<HashMap<String, PeerSeen>>,
    /// "first and last pieces first": the open streams that ask for them
    heads: Mutex<HashMap<String, Vec<Box<dyn std::any::Any + Send>>>>,
    folders: Folders,
    /// a download's own speed limit (KB/s) each torrent was started with
    own_limit: Mutex<HashMap<String, u64>>,
    /// whether each running torrent was started with Turbo Mode
    own_turbo: Mutex<HashMap<String, bool>>,
    /// torrents that share for a while after they are complete (a number,
    /// so a later start of the same torrent ends the old sharing)
    sharing: Mutex<HashMap<String, u64>>,
    turns: std::sync::atomic::AtomicU64,
    /// Torrent Turbo Mode switch (shared live with SafeStore RAM write cache)
    turbo: Arc<AtomicBool>,
    cache_budget: Arc<AtomicUsize>,
    stores: ActiveStores,
}

/// Async read+seek stream over a live torrent file backed directly by librqbit.
pub trait TorrentFileStream: tokio::io::AsyncRead + tokio::io::AsyncSeek + Unpin + Send {}
impl<T: tokio::io::AsyncRead + tokio::io::AsyncSeek + Unpin + Send> TorrentFileStream for T {}

impl Torrents {
    pub fn new(data_dir: &Path) -> Torrents {
        Torrents {
            data_dir: data_dir.to_path_buf(),
            session: tokio::sync::OnceCell::new(),
            seen: Mutex::default(),
            heads: Mutex::default(),
            folders: Folders::default(),
            own_limit: Mutex::default(),
            own_turbo: Mutex::default(),
            sharing: Mutex::default(),
            turns: Default::default(),
            turbo: Arc::new(AtomicBool::new(false)),
            cache_budget: Arc::new(AtomicUsize::new(CACHE_BUDGET_NORMAL)),
            stores: ActiveStores::default(),
        }
    }

    /// Flush any pending RAM write cache bytes for torrent `gid` straight to disk.
    pub fn flush_torrent(&self, gid: &str) {
        let store = self.stores.lock_ok().get(gid).and_then(Weak::upgrade);
        if let Some(s) = store {
            let _ = s.flush_all();
        }
    }

    /// Enable or disable Torrent Turbo Mode (updates RAM write cache budget immediately).
    pub fn set_turbo(&self, on: bool) {
        self.turbo.store(on, Ordering::Relaxed);
        self.cache_budget.store(if on { CACHE_BUDGET_TURBO } else { CACHE_BUDGET_NORMAL }, Ordering::Relaxed);
    }

    pub fn is_turbo(&self) -> bool {
        self.turbo.load(Ordering::Relaxed)
    }

    fn peer_opts(turbo: bool) -> PeerConnectionOptions {
        if turbo {
            PeerConnectionOptions {
                connect_timeout: Some(Duration::from_secs(3)),
                read_write_timeout: Some(Duration::from_secs(10)),
                keep_alive_interval: Some(Duration::from_secs(45)),
                // 512 x 16 KB = 8 MB in-flight per fast seeder (saturates high-BDP links)
                max_request_window: Some(512),
            }
        } else {
            PeerConnectionOptions {
                connect_timeout: Some(Duration::from_secs(5)),
                read_write_timeout: Some(Duration::from_secs(15)),
                keep_alive_interval: Some(Duration::from_secs(60)),
                // 192 x 16 KB = 3 MB in-flight per peer for steady, smooth flow
                max_request_window: Some(192),
            }
        }
    }

    fn peer_limit(turbo: bool) -> usize {
        if turbo { PEER_LIMIT_TURBO } else { PEER_LIMIT_NORMAL }
    }

    async fn session(&self) -> anyhow::Result<&Arc<Session>> {
        self.session
            .get_or_try_init(|| async {
                std::fs::create_dir_all(&self.data_dir)?;
                // the folders of the torrents it kept from last time
                let saved = self.data_dir.join("session").join("session.json");
                if let Ok(v) = std::fs::read(&saved).map_err(anyhow::Error::from).and_then(|b| Ok(serde_json::from_slice::<serde_json::Value>(&b)?)) {
                    if let Some(all) = v["torrents"].as_object() {
                        let mut f = self.folders.lock_ok();
                        for t in all.values() {
                            if let (Some(h), Some(dir)) = (t["info_hash"].as_str(), t["output_folder"].as_str()) {
                                f.insert(h.to_ascii_lowercase(), PathBuf::from(dir));
                            }
                        }
                    }
                }
                // no IPv6 on this computer (turned off, or none): IPv4 only
                let v4 = std::net::TcpListener::bind((std::net::Ipv6Addr::UNSPECIFIED, 0)).is_err();
                let turbo = self.is_turbo();
                let mut trackers: HashSet<url::Url> = PUBLIC_TRACKERS.iter().filter_map(|t| url::Url::parse(t).ok()).collect();
                if turbo {
                    trackers.extend(TURBO_TRACKERS.iter().filter_map(|t| url::Url::parse(t).ok()));
                }
                let opts = SessionOptions {
                    dht: Some(DhtSessionConfig {
                        persistence: Some(librqbit::dht::DhtPersistenceConfig {
                            config_filename: Some(self.data_dir.join("dht.json")),
                            ..Default::default()
                        }),
                        ..Default::default()
                    }),
                    fastresume: true,
                    persistence: Some(SessionPersistenceConfig::Json { folder: Some(self.data_dir.join("session")) }),
                    listen: Some(ListenerOptions {
                        // TCP + uTP reaches both standard TCP seeders and modern uTP/NAT seeders
                        mode: ListenerMode::TcpAndUtp,
                        enable_upnp_port_forwarding: turbo,
                        listen_addr: if v4 { (std::net::Ipv4Addr::UNSPECIFIED, 0).into() } else { (std::net::Ipv6Addr::UNSPECIFIED, 0).into() },
                        ipv4_only: v4,
                        ..Default::default()
                    }),
                    connect: Some(ConnectionOptions {
                        enable_tcp: true,
                        proxy_url: None,
                        peer_opts: Some(Self::peer_opts(turbo)),
                    }),
                    ipv4_only: v4,
                    default_storage_factory: Some(
                        SafeFiles {
                            folders: self.folders.clone(),
                            cache_budget: self.cache_budget.clone(),
                            stores: self.stores.clone(),
                        }
                        .boxed(),
                    ),
                    trackers,
                    peer_limit: Some(Self::peer_limit(turbo)),
                    runtime_worker_threads: Some(if turbo { 24 } else { 16 }),
                    ..Default::default()
                };
                let session = Session::new_with_opts(self.data_dir.join("unused"), opts).await.context("torrents can't start")?;
                // what ran last time waits until its download is started again
                let running: Vec<Handle> =
                    session.with_torrents(|all| all.filter(|(_, t)| !t.is_paused()).map(|(_, t)| t.clone()).collect());
                for t in running {
                    let _ = session.pause(&t).await;
                }
                Ok::<_, anyhow::Error>(session)
            })
            .await
    }

    fn id(gid: &str) -> anyhow::Result<TorrentIdOrHash> {
        Ok(TorrentIdOrHash::Hash(Id20::from_str(gid).map_err(|_| anyhow!("not a torrent id"))?))
    }

    async fn handle(&self, gid: &str) -> anyhow::Result<Handle> {
        self.session().await?.get(Self::id(gid)?).ok_or_else(|| anyhow!("the torrent was stopped"))
    }

    /// The speed limits of all torrents together (bytes/s, 0 = none).
    pub async fn set_limits(&self, down: u64, up: u64) {
        let Some(session) = self.session.get() else { return };
        let bps = |b: u64| NonZeroU32::new(b.min(u32::MAX as u64) as u32);
        if session.ratelimits.get_download_bps() != bps(down) {
            session.ratelimits.set_download_bps(bps(down));
        }
        if session.ratelimits.get_upload_bps() != bps(up) {
            session.ratelimits.set_upload_bps(bps(up));
        }
    }

    /// Start (or go on with) a torrent; gives its id.
    pub async fn add(&self, source: &str, o: &AddOptions) -> anyhow::Result<String> {
        let session = self.session().await?.clone();
        let source = source.trim();
        let mut count = None;
        let add = if is_magnet(source) {
            AddTorrent::from_url(source.to_string())
        } else {
            let data = std::fs::read(source).context("the .torrent file can't be read")?;
            count = Some(parse_torrent(&data)?.files.len());
            AddTorrent::from_bytes(data)
        };
        // the chosen files from the start (known for a .torrent file)
        let only = count.zip(o.select.as_deref().filter(|s| !s.trim().is_empty())).map(|(n, s)| parse_select(s, n)).filter(|v| !v.is_empty());
        // known already: as it was asked now
        if let Some(gid) = hash_of(source) {
            self.sharing.lock_ok().remove(&gid);
            if let Some(h) = session.get(Self::id(&gid)?) {
                let turbo = o.turbo || self.is_turbo();
                let same = h.output_folder() == o.dir
                    && o.trackers.iter().all(|t| !is_tracker(t) || h.shared().trackers.iter().any(|u| u.as_str() == t.trim()))
                    && self.own_limit.lock_ok().get(&gid).copied().unwrap_or(0) == o.download_limit_kb
                    && self.own_turbo.lock_ok().get(&gid).copied().unwrap_or(false) == turbo;
                if o.check || self.files_gone(&h) {
                    // checked again from nothing
                    self.forget(&gid).await;
                } else if !same {
                    let bytes = h.with_metadata(|m| m.torrent_bytes.clone())?;
                    let h = self.start_again(&gid, AddTorrent::from_bytes(bytes), o).await?;
                    let _ = self.apply(&gid, &h, o.select.as_deref(), o.first_last).await;
                    return Ok(gid);
                } else {
                    let _ = self.apply(&gid, &h, o.select.as_deref(), o.first_last).await;
                    if h.is_paused() {
                        session.unpause(&h).await?;
                    }
                    return Ok(gid);
                }
            }
            self.folders.lock_ok().insert(gid.clone(), o.dir.clone());
        }
        let h = self.start(add, o, only).await?;
        let gid = h.info_hash().as_string();
        self.sharing.lock_ok().remove(&gid);
        // (a magnet link's files are chosen once it is ready: the next change)
        let _ = self.apply(&gid, &h, o.select.as_deref(), o.first_last).await;
        Ok(gid)
    }

    async fn start(&self, add: AddTorrent<'_>, o: &AddOptions, only: Option<Vec<usize>>) -> anyhow::Result<Handle> {
        let session = self.session().await?.clone();
        let turbo = o.turbo || self.is_turbo();
        let limit = |kb: u64| NonZeroU32::new(kb.saturating_mul(1024).min(u32::MAX as u64) as u32);
        let mut trackers: Vec<String> = o.trackers.iter().map(|t| t.trim().to_string()).filter(|t| is_tracker(t)).collect();
        if turbo {
            for t in TURBO_TRACKERS {
                if !trackers.iter().any(|x| x == t) {
                    trackers.push((*t).to_string());
                }
            }
        }
        let opts = AddTorrentOptions {
            overwrite: true,
            output_folder: Some(o.dir.to_string_lossy().into_owned()),
            ratelimits: LimitsConfig { download_bps: limit(o.download_limit_kb), upload_bps: None },
            trackers: Some(trackers),
            only_files: only,
            peer_limit: Some(Self::peer_limit(turbo)),
            peer_opts: Some(Self::peer_opts(turbo)),
            ..Default::default()
        };
        let h = match session.add_torrent(add, Some(opts)).await? {
            AddTorrentResponse::Added(_, h) | AddTorrentResponse::AlreadyManaged(_, h) => h,
            AddTorrentResponse::ListOnly(_) => bail!("the torrent was not started"),
        };
        if h.is_paused() {
            session.unpause(&h).await?;
        }
        let gid = h.info_hash().as_string();
        self.folders.lock_ok().insert(gid.clone(), o.dir.clone());
        self.own_limit.lock_ok().insert(gid.clone(), o.download_limit_kb);
        self.own_turbo.lock_ok().insert(gid, turbo);
        Ok(h)
    }

    /// Started again with other options (folder, trackers, its own limit):
    /// librqbit forgets a torrent with its notes of which pieces are here,
    /// so the notes are kept aside meanwhile and nothing is checked again.
    async fn start_again(&self, gid: &str, add: AddTorrent<'_>, o: &AddOptions) -> anyhow::Result<Handle> {
        let session = self.session().await?.clone();
        let notes_dir = self.data_dir.join("session");
        let notes = std::fs::read_dir(&notes_dir)
            .ok()
            .and_then(|d| {
                d.filter_map(|e| e.ok()).map(|e| e.path()).find(|p| {
                    p.extension().is_some_and(|x| x == "bitv")
                        && p.file_stem().is_some_and(|n| n.to_string_lossy().eq_ignore_ascii_case(gid))
                })
            });
        let kept = notes.as_ref().and_then(|n| std::fs::read(n).ok());
        if let Some(h) = session.get(Self::id(gid)?) {
            let _ = session.pause(&h).await;
        }
        self.heads.lock_ok().remove(gid);
        session.delete(Self::id(gid)?, false).await.ok();
        if let (Some(n), Some(bytes)) = (&notes, &kept) {
            let _ = std::fs::write(n, bytes);
        }
        self.folders.lock_ok().insert(gid.to_string(), o.dir.clone());
        let only = h_only(&o.select, &add);
        self.start(add, o, only).await
    }

    /// Files it had on the disk are gone (deleted while it was stopped):
    /// checked again from nothing, not taken as there.
    fn files_gone(&self, h: &Handle) -> bool {
        let only = h.only_files();
        let st = h.stats();
        h.with_metadata(|m| {
            disk_paths(m).iter().enumerate().any(|(i, p)| {
                let wanted = only.as_ref().is_none_or(|o| o.contains(&i));
                let had = st.file_progress.get(i).copied().unwrap_or(0) > 0;
                p.as_ref().is_some_and(|p| wanted && had && !h.output_folder().join(p).exists())
            })
        })
        .unwrap_or(false)
    }

    /// The files to get, and "first and last pieces first".
    async fn apply(&self, gid: &str, h: &Handle, select: Option<&str>, first_last: bool) -> anyhow::Result<()> {
        if matches!(h.stats().state, TorrentStatsState::Initializing { .. }) {
            bail!("the torrent is not ready yet");
        }
        let count = h.with_metadata(|m| m.file_infos.len()).unwrap_or(0);
        if count > 0 {
            let want: HashSet<usize> = match select.filter(|s| !s.trim().is_empty()) {
                Some(s) => parse_select(s, count).into_iter().collect(),
                None => (0..count).collect(),
            };
            let now: HashSet<usize> = h.only_files().map(|v| v.into_iter().collect()).unwrap_or_else(|| (0..count).collect());
            if !want.is_empty() && want != now {
                self.session().await?.update_only_files(h, &want).await?;
            }
        }
        self.first_last(gid, h, first_last).await;
        Ok(())
    }

    /// Two streams on the biggest wanted file, one at its start and one at
    /// its end: librqbit asks for the pieces just ahead of each first.
    async fn first_last(&self, gid: &str, h: &Handle, on: bool) {
        self.heads.lock_ok().remove(gid);
        if !on || h.stats().finished {
            return;
        }
        let only = h.only_files();
        let biggest = h
            .with_metadata(|m| {
                m.file_infos
                    .iter()
                    .enumerate()
                    .filter(|(i, f)| !f.attrs.padding && only.as_ref().is_none_or(|o| o.contains(i)))
                    .max_by_key(|(_, f)| f.len)
                    .map(|(i, f)| (i, f.len))
            })
            .ok()
            .flatten();
        let Some((file, len)) = biggest else { return };
        let mut streams = Vec::new();
        for back in [None, Some(len.saturating_sub(2 << 20))] {
            let Ok(Ok(mut s)) = tokio::time::timeout(Duration::from_secs(5), h.clone().stream(file)).await else { break };
            if let Some(pos) = back {
                use tokio::io::AsyncSeekExt;
                if s.seek(std::io::SeekFrom::Start(pos)).await.is_err() {
                    continue;
                }
            }
            streams.push(Box::new(s) as Box<dyn std::any::Any + Send>);
        }
        if !streams.is_empty() {
            self.heads.lock_ok().insert(gid.to_string(), streams);
        }
    }

    /// Open a direct piece-prioritizing async stream for 1-based file `file_index`
    /// in a live torrent, returning `(stream, total_len, disk_path)`.
    pub async fn open_file_stream(&self, gid: &str, file_index: usize) -> anyhow::Result<(Box<dyn TorrentFileStream>, u64, PathBuf)> {
        let h = self.handle(gid).await?;
        let idx = file_index.saturating_sub(1);
        let root = h.output_folder().to_path_buf();
        let (len, path) = h
            .with_metadata(|m| {
                let f = m.file_infos.get(idx)?;
                let p = disk_paths(m).get(idx).and_then(|o| o.clone())?;
                Some((f.len, root.join(p)))
            })
            .ok()
            .flatten()
            .ok_or_else(|| anyhow!("torrent file #{file_index} is not available yet"))?;
        let stream = tokio::time::timeout(Duration::from_secs(15), h.clone().stream(idx))
            .await
            .map_err(|_| anyhow!("timed out opening torrent stream"))??;
        Ok((Box::new(stream), len, path))
    }

    pub async fn status(&self, gid: &str) -> anyhow::Result<TorrentStatus> {
        self.status_ex(gid, true).await
    }

    /// Lightweight torrent status; pass `include_haves = false` on fast ticks to
    /// avoid allocating the full piece bitfield hex string every 400 ms.
    pub async fn status_ex(&self, gid: &str, include_haves: bool) -> anyhow::Result<TorrentStatus> {
        let h = self.handle(gid).await?;
        let s = h.stats();
        if s.finished {
            // Ensure 100% of cached RAM extents are flushed to disk before any caller sees finished/seeding!
            self.flush_torrent(gid);
        }
        let status = match s.state {
            TorrentStatsState::Initializing { .. } => "waiting",
            TorrentStatsState::Live => "active",
            TorrentStatsState::Paused => "paused",
            TorrentStatsState::Error => "error",
        };
        let (speed, upload_speed, connections, fetched_bytes) = s
            .live
            .as_ref()
            .map(|l| {
                (
                    l.download_speed.as_bytes(),
                    l.upload_speed.as_bytes(),
                    l.snapshot.peer_stats.live,
                    l.snapshot.fetched_bytes,
                )
            })
            .unwrap_or_default();
        let (pieces, bitfield) = if include_haves { self.haves(&h) } else { (0, String::new()) };
        let mut trackers: Vec<String> = h.shared().trackers.iter().map(|u| u.to_string()).collect();
        for t in PUBLIC_TRACKERS {
            if !trackers.iter().any(|x| x == t) {
                trackers.push((*t).to_string());
            }
        }
        Ok(TorrentStatus {
            status: status.to_string(),
            total: s.total_bytes,
            done: s.progress_bytes,
            speed,
            upload_speed,
            connections,
            seeders: self.seen.lock_ok().get(gid).map(|p| p.sending).unwrap_or(0),
            seeding: s.finished,
            name: h.name().filter(|n| !n.is_empty()),
            followed_by: None,
            error: s.error.clone(),
            pieces,
            bitfield,
            trackers,
            upload_total: s.uploaded_bytes,
            fetched_bytes,
        })
    }

    /// How many pieces, and which are here (hex, a bit a piece).
    fn haves(&self, h: &Handle) -> (u32, String) {
        let Some(session) = self.session.get() else { return (0, String::new()) };
        let api = librqbit::Api::new(session.clone(), None);
        match api.api_dump_haves(TorrentIdOrHash::Hash(h.info_hash())) {
            Ok((bf, n)) => (n, bf.as_raw_slice().iter().map(|b| format!("{b:02x}")).collect()),
            Err(_) => (0, String::new()),
        }
    }

    /// The people this torrent is connected to (speeds: since the last look).
    pub async fn peers(&self, gid: &str) -> anyhow::Result<Vec<Peer>> {
        let h = self.handle(gid).await?;
        let Some(live) = h.live() else { return Ok(Vec::new()) };
        let snap = live.per_peer_stats_snapshot(Default::default());
        let mut seen = self.seen.lock_ok();
        let p = seen.entry(gid.to_string()).or_default();
        let secs = p.at.map(|a| a.elapsed().as_secs_f64()).filter(|s| *s > 0.2);
        let mut out = Vec::new();
        let mut now = HashMap::new();
        let mut sending = 0;
        for (addr, st) in snap.peers.iter().take(300) {
            let (got, gave) = (st.counters.fetched_bytes, st.counters.uploaded_bytes);
            let (got0, gave0) = p.bytes.get(addr).copied().unwrap_or((got, gave));
            let per = |a: u64, b: u64| secs.map(|s| (a.saturating_sub(b) as f64 / s) as u64).unwrap_or(0);
            let down = per(got, got0);
            if down > 0 {
                sending += 1;
            }
            out.push(Peer { address: addr.clone(), down, up: per(gave, gave0), have: -1.0, seeder: false });
            now.insert(addr.clone(), (got, gave));
        }
        p.bytes = now;
        p.at = Some(Instant::now());
        p.sending = sending;
        out.sort_by(|a, b| b.down.cmp(&a.down).then(b.up.cmp(&a.up)));
        Ok(out)
    }

    /// The files of a torrent once they are known, with how much of each is here.
    pub async fn files(&self, gid: &str) -> anyhow::Result<Vec<FileState>> {
        let h = self.handle(gid).await?;
        let s = h.stats();
        let only = h.only_files();
        let root = h.output_folder().to_path_buf();
        Ok(h.with_metadata(|m| {
            disk_paths(m)
                .into_iter()
                .zip(m.file_infos.iter())
                .enumerate()
                .filter_map(|(i, (p, f))| {
                    Some(FileState {
                        index: i + 1,
                        path: root.join(p?),
                        size: f.len,
                        done: s.file_progress.get(i).copied().unwrap_or(0).min(f.len),
                        selected: only.as_ref().is_none_or(|o| o.contains(&i)),
                    })
                })
                .collect()
        })
        .unwrap_or_default())
    }

    /// Change what a running torrent gets. New trackers or Turbo Mode switch:
    /// the torrent restarts cleanly while keeping its fastresume bitfield
    /// (nothing is rechecked, nothing is lost).
    pub async fn change(&self, gid: &str, live: &Live) -> anyhow::Result<()> {
        let mut h = self.handle(gid).await?;
        let missing = live.trackers.iter().any(|t| is_tracker(t) && !h.shared().trackers.iter().any(|u| u.as_str() == t.trim()));
        let turbo_changed = self.own_turbo.lock_ok().get(gid).copied().unwrap_or(false) != live.turbo;
        if missing || turbo_changed {
            let bytes = h.with_metadata(|m| m.torrent_bytes.clone())?;
            let o = AddOptions {
                dir: h.output_folder().to_path_buf(),
                select: live.select.clone(),
                download_limit_kb: self.own_limit.lock_ok().get(gid).copied().unwrap_or(0),
                first_last: live.first_last,
                trackers: live.trackers.clone(),
                turbo: live.turbo,
                ..Default::default()
            };
            h = self.start_again(gid, AddTorrent::from_bytes(bytes), &o).await?;
            // what is on the disk is taken from the notes: ready in a moment
            let _ = tokio::time::timeout(Duration::from_secs(30), h.wait_until_initialized()).await;
        }
        self.apply(gid, &h, live.select.as_deref(), live.first_last).await
    }

    /// The file list of a magnet link before it is downloaded: only the
    /// torrent's own description is fetched from the people who share it,
    /// into `dir` (a .torrent file, given back). Gives up after `wait`.
    pub async fn metadata(&self, magnet: &str, dir: &Path, wait: Duration) -> anyhow::Result<PathBuf> {
        if !is_magnet(magnet) {
            bail!("not a magnet link");
        }
        std::fs::create_dir_all(dir)?;
        let session = self.session().await?.clone();
        let opts = AddTorrentOptions { list_only: true, ..Default::default() };
        let r = tokio::time::timeout(wait, session.add_torrent(AddTorrent::from_url(magnet.trim().to_string()), Some(opts)))
            .await
            .map_err(|_| anyhow!("nobody sent the file list in time"))??;
        let AddTorrentResponse::ListOnly(r) = r else { bail!("the file list could not be fetched") };
        let path = dir.join(format!("{}.torrent", r.info_hash.as_string()));
        std::fs::write(&path, &r.torrent_bytes)?;
        parse_torrent(&r.torrent_bytes).context("the file list that came is not a torrent")?;
        Ok(path)
    }

    /// People are connected but nobody sends anything: drop them and ask the
    /// trackers and the DHT again (a stop and a start do both), so other
    /// people, who have the pieces, get a turn.
    pub async fn look_for_others(&self, gid: &str) -> anyhow::Result<()> {
        let h = self.handle(gid).await?;
        let session = self.session().await?.clone();
        self.heads.lock_ok().remove(gid);
        session.pause(&h).await?;
        session.unpause(&h).await?;
        Ok(())
    }

    /// Stop it now: what is here stays, and the notes of which pieces are
    /// here, so it goes on from there next time.
    pub async fn remove(&self, gid: &str) {
        self.heads.lock_ok().remove(gid);
        self.seen.lock_ok().remove(gid);
        if let (Some(session), Ok(id)) = (self.session.get(), Self::id(gid)) {
            if let Some(h) = session.get(id) {
                if !h.is_paused() {
                    let _ = session.pause(&h).await;
                }
            }
        }
    }

    /// Forget it altogether (its files stay where they are).
    pub async fn forget(&self, gid: &str) {
        self.heads.lock_ok().remove(gid);
        self.seen.lock_ok().remove(gid);
        self.sharing.lock_ok().remove(gid);
        if let (Some(session), Ok(id)) = (self.session.get(), Self::id(gid)) {
            let _ = session.delete(id, false).await;
        }
    }

    /// Complete: it shares with others until `minutes` passed or it sent
    /// `ratio` times its size, whichever comes first (0 = that one is no
    /// limit; both 0: no sharing), then it is forgotten and `leftovers`
    /// (bits of files that were not chosen) are deleted, with their folder
    /// when it is left empty.
    pub fn share_then_forget(self: &Arc<Self>, gid: &str, minutes: u32, ratio: f32, leftovers: Vec<PathBuf>) {
        self.flush_torrent(gid);
        self.heads.lock_ok().remove(gid);
        let turn = self.turns.fetch_add(1, std::sync::atomic::Ordering::Relaxed) + 1;
        self.sharing.lock_ok().insert(gid.to_string(), turn);
        let me = self.clone();
        let gid = gid.to_string();
        tokio::spawn(async move {
            let started = Instant::now();
            loop {
                let ours = me.sharing.lock_ok().get(&gid) == Some(&turn);
                if !ours {
                    return; // started again since: not ours to end
                }
                let done = match me.handle(&gid).await {
                    Ok(h) => {
                        let s = h.stats();
                        let sent = s.uploaded_bytes as f64 / s.total_bytes.max(1) as f64;
                        (minutes == 0 && ratio <= 0.0)
                            || (minutes > 0 && started.elapsed() >= Duration::from_secs(minutes as u64 * 60))
                            || (ratio > 0.0 && sent >= ratio as f64)
                            || matches!(s.state, TorrentStatsState::Paused | TorrentStatsState::Error)
                    }
                    Err(_) => true,
                };
                if done {
                    if me.sharing.lock_ok().get(&gid) == Some(&turn) {
                        me.forget(&gid).await;
                        for f in &leftovers {
                            if std::fs::remove_file(f).is_ok() {
                                if let Some(dir) = f.parent() {
                                    let _ = std::fs::remove_dir(dir); // only when empty
                                }
                            }
                        }
                    }
                    return;
                }
                tokio::time::sleep(Duration::from_secs(10)).await;
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn file_choices_and_ids() {
        assert_eq!(parse_select("1,3-5", 10), vec![0, 2, 3, 4]);
        assert_eq!(parse_select("4-2, 9, 12, x, 0", 10), vec![8]);
        assert_eq!(parse_select("2,2,1", 3), vec![0, 1]);
        let m = "magnet:?xt=urn:btih:0123456789ABCDEF0123456789abcdef01234567&dn=x";
        assert_eq!(hash_of(m).as_deref(), Some("0123456789abcdef0123456789abcdef01234567"));
        assert_eq!(hash_of("magnet:?xt=urn:btih:zz"), None);
        // the same id written in base32
        let b32 = "magnet:?xt=urn:btih:aerukz4jvpg66ajdivtytk6n54asgrlh&dn=x";
        assert_eq!(hash_of(b32).as_deref(), Some("0123456789abcdef0123456789abcdef01234567"));
    }

    #[test]
    fn write_cache_coalesces_reads_overlaps_and_flushes() {
        let mut c = WriteCache::new();
        // Sequential 16 KB blocks coalesce into one extent
        c.insert(0, 0, &[1u8; 4]);
        c.insert(0, 4, &[2u8; 4]);
        c.insert(0, 8, &[3u8; 4]);
        assert_eq!(c.total_bytes, 12);
        assert_eq!(c.extents.get(&0).unwrap().len(), 1);

        let mut buf = [0u8; 12];
        assert!(c.read_if_covered(0, 0, &mut buf));
        assert_eq!(&buf[0..4], &[1; 4]);
        assert_eq!(&buf[4..8], &[2; 4]);
        assert_eq!(&buf[8..12], &[3; 4]);

        // Out-of-order block followed by bridging block merges into one extent
        c.insert(0, 16, &[5u8; 4]);
        assert_eq!(c.extents.get(&0).unwrap().len(), 2);
        assert!(!c.read_if_covered(0, 0, &mut [0u8; 20]));
        c.insert(0, 12, &[4u8; 4]);
        assert_eq!(c.extents.get(&0).unwrap().len(), 1);
        assert_eq!(c.total_bytes, 20);

        // Overlapping overwrite replaces middle bytes cleanly
        c.insert(0, 6, &[9u8; 4]);
        let mut mid = [0u8; 6];
        assert!(c.read_if_covered(0, 5, &mut mid));
        assert_eq!(mid, [2, 9, 9, 9, 9, 3]);

        // Partial overlap extraction leaves untouched extents alone
        c.insert(0, 100, &[7u8; 8]);
        let ov = c.take_overlapping(0, 10, 15);
        assert_eq!(ov.len(), 1);
        assert_eq!(ov[0].0, 0);
        assert_eq!(c.total_bytes, 8);
        assert!(c.read_if_covered(0, 100, &mut [0u8; 8]));

        // Full SafeStore roundtrip on real temp file (RAM hit + disk flush on take/drop)
        let dir = std::env::temp_dir().join(format!("ddm-safestore-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        let path = dir.join("movie.bin");
        let store = SafeStore(Arc::new(SafeStoreInner {
            info_hash: "test".into(),
            root: dir.clone(),
            files: Mutex::new(Arc::new(vec![Some(Slot { path: path.clone(), file: Default::default(), flush_lock: Mutex::new(()) })])),
            cache: Mutex::new(WriteCache::new()),
            dirty_bytes: AtomicUsize::new(0),
            last_flush: Mutex::new(Instant::now()),
            cache_budget: Arc::new(AtomicUsize::new(CACHE_BUDGET_NORMAL)),
            stores: ActiveStores::default(),
        }));
        store.pwrite_all(0, 0, b"hello ").unwrap();
        store.pwrite_all(0, 6, b"world!").unwrap();
        let mut out = [0u8; 12];
        // Verified directly from RAM cache before disk flush
        store.pread_exact(0, 0, &mut out).unwrap();
        assert_eq!(&out, b"hello world!");
        // take() flushes everything to disk
        let store2 = store.take().unwrap();
        let mut out2 = [0u8; 12];
        store2.pread_exact(0, 0, &mut out2).unwrap();
        assert_eq!(&out2, b"hello world!");
        drop(store2);
        drop(store);
        assert_eq!(std::fs::read(&path).unwrap(), b"hello world!");
        let _ = std::fs::remove_dir_all(&dir);
    }
}
