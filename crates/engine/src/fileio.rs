//! Positional writes and non-blocking buffered writers so many connections
//! can write smoothly into one file at high speed without blocking Tokio
//! workers, segment locks, or the UI thread.

use crate::http::Progress;
use crate::segments::Segment;
use crate::sync::LockOk;
use std::fs::{File, OpenOptions};
use std::io;
use std::path::Path;
use std::sync::atomic::Ordering;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

/// Target per-worker write batch (256 KB). Coalescing tiny 8-16 KB TLS chunks
/// cuts Win32 WriteFile syscalls & NTFS sparse cluster allocations by ~16-32x.
const WRITE_BUF_TARGET: usize = 256 * 1024;
/// Hard per-worker RAM cushion (2 MB) while a previous disk write is still in
/// flight (e.g. during an SSD flush or periodic sync_data), absorbing ~400 ms
/// of disk latency per connection without stalling TCP reads or the UI.
const WRITE_BUF_MAX: usize = 2 * 1024 * 1024;
/// Max age before flushing a partial buffer so slow connections and "Play
/// while downloading" preview still reach disk promptly.
const FLUSH_MAX_AGE: Duration = Duration::from_millis(150);

/// Open an existing part file with read+write and shared read/write access so
/// each worker (and the periodic sync task) gets its own independent Windows
/// kernel `FILE_OBJECT`, avoiding cross-thread serialization on a single
/// synchronous handle.
pub fn open_shared_rw(path: &Path) -> io::Result<File> {
    let mut opts = OpenOptions::new();
    opts.read(true).write(true);
    #[cfg(windows)]
    {
        use std::os::windows::fs::OpenOptionsExt;
        const FILE_SHARE_READ: u32 = 1;
        const FILE_SHARE_WRITE: u32 = 2;
        opts.share_mode(FILE_SHARE_READ | FILE_SHARE_WRITE);
    }
    opts.open(path)
}

/// Per-worker double-buffered async positional writer.
///
/// Incoming chunks are coalesced in RAM and flushed via `spawn_blocking`
/// completely outside `segs` mutex locks. While one 256 KB batch is writing to
/// disk, the worker immediately continues reading from the TCP socket into the
/// next buffer.
pub struct ChunkWriter {
    file: Arc<File>,
    segs: Arc<Mutex<Vec<Segment>>>,
    idx: usize,
    buf: Vec<u8>,
    buf_offset: u64,
    buf_started: Option<Instant>,
    inflight: Option<tokio::task::JoinHandle<io::Result<u64>>>,
    failed: bool,
}

impl ChunkWriter {
    pub fn new(file: Arc<File>, segs: Arc<Mutex<Vec<Segment>>>, idx: usize) -> Self {
        ChunkWriter {
            file,
            segs,
            idx,
            buf: Vec::with_capacity(WRITE_BUF_TARGET),
            buf_offset: 0,
            buf_started: None,
            inflight: None,
            failed: false,
        }
    }

    /// Queue `data` to be written at `offset`. Never blocks the Tokio thread on
    /// disk I/O except when the 2 MB hard RAM ceiling is reached while a prior
    /// flush is still running.
    pub async fn push(&mut self, offset: u64, data: &[u8]) -> io::Result<()> {
        if data.is_empty() {
            return Ok(());
        }
        // Harvest a completed background flush immediately (non-blocking).
        if self.inflight.as_ref().is_some_and(|h| h.is_finished()) {
            self.join_inflight().await?;
        }
        if !self.buf.is_empty() && self.buf_offset + self.buf.len() as u64 != offset {
            // Non-contiguous offset (defensive): flush current run first.
            self.join_inflight().await?;
            self.dispatch_buf();
        }
        if self.buf.is_empty() {
            self.buf_offset = offset;
            self.buf_started = Some(Instant::now());
        }
        self.buf.extend_from_slice(data);

        if self.buf.len() >= WRITE_BUF_MAX {
            self.join_inflight().await?;
            self.dispatch_buf();
        } else if self.inflight.is_none()
            && (self.buf.len() >= WRITE_BUF_TARGET
                || self.buf_started.is_some_and(|t| t.elapsed() >= FLUSH_MAX_AGE))
        {
            self.dispatch_buf();
        }
        Ok(())
    }

    fn dispatch_buf(&mut self) {
        if self.buf.is_empty() {
            return;
        }
        let data = std::mem::replace(&mut self.buf, Vec::with_capacity(WRITE_BUF_TARGET));
        let offset = self.buf_offset;
        self.buf_started = None;
        let file = self.file.clone();
        let segs = self.segs.clone();
        let idx = self.idx;
        self.inflight = Some(tokio::task::spawn_blocking(move || {
            write_at(&file, &data, offset)?;
            let end_off = offset + data.len() as u64;
            let mut table = segs.lock_ok();
            if let Some(s) = table.get_mut(idx) {
                let cur = s.written.unwrap_or(s.start);
                if end_off > cur {
                    s.written = Some(end_off.min(s.pos));
                }
            }
            Ok(end_off)
        }));
    }

    async fn join_inflight(&mut self) -> io::Result<()> {
        if let Some(handle) = self.inflight.take() {
            match handle.await {
                Ok(Ok(_)) => Ok(()),
                Ok(Err(e)) => {
                    self.failed = true;
                    Err(e)
                }
                Err(e) => {
                    self.failed = true;
                    Err(io::Error::other(format!("disk writer task failed: {e}")))
                }
            }
        } else {
            Ok(())
        }
    }

    /// Flush every buffered byte and wait for any in-flight write to complete.
    /// Must be called before returning from a segment transfer so `s.written`
    /// catches up to `s.pos`.
    pub async fn flush_all(&mut self) -> io::Result<()> {
        self.join_inflight().await?;
        if !self.buf.is_empty() && !self.failed {
            self.dispatch_buf();
            self.join_inflight().await?;
        }
        Ok(())
    }

    /// Roll back reserved `s.pos` & `progress.bytes` to the last offset
    /// confirmed written on disk (called only after a disk write failure).
    pub fn rollback_unwritten(&mut self, progress: &Progress) {
        self.failed = true;
        self.buf.clear();
        self.buf_started = None;
        let mut table = self.segs.lock_ok();
        if let Some(s) = table.get_mut(self.idx) {
            let safe = s.written.unwrap_or(s.start).clamp(s.start, s.pos);
            let lost = s.pos.saturating_sub(safe);
            s.pos = safe;
            if lost > 0 {
                progress.bytes.fetch_sub(lost, Ordering::Relaxed);
            }
        }
    }
}

impl Drop for ChunkWriter {
    fn drop(&mut self) {
        // Safety net if a future is dropped unexpectedly before `flush_all`:
        // persist any remaining buffered bytes so `s.pos` never outruns disk.
        if !self.buf.is_empty() && !self.failed {
            if write_at(&self.file, &self.buf, self.buf_offset).is_ok() {
                let end_off = self.buf_offset + self.buf.len() as u64;
                let mut table = self.segs.lock_ok();
                if let Some(s) = table.get_mut(self.idx) {
                    let cur = s.written.unwrap_or(s.start);
                    if end_off > cur {
                        s.written = Some(end_off.min(s.pos));
                    }
                }
            }
            self.buf.clear();
        }
    }
}

#[allow(unused_mut)]
pub fn write_at(file: &File, buf: &[u8], mut offset: u64) -> io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::FileExt;
        file.write_all_at(buf, offset)
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::FileExt;
        let mut rest = buf;
        while !rest.is_empty() {
            let n = file.seek_write(rest, offset)?;
            if n == 0 {
                return Err(io::Error::new(io::ErrorKind::WriteZero, "failed to write data"));
            }
            rest = &rest[n..];
            offset += n as u64;
        }
        Ok(())
    }
}

/// Fill `buf` from `offset` of the file (all of it, or an error).
#[allow(unused_mut)]
pub fn read_at(file: &File, buf: &mut [u8], mut offset: u64) -> io::Result<()> {
    #[cfg(unix)]
    {
        use std::os::unix::fs::FileExt;
        file.read_exact_at(buf, offset)
    }
    #[cfg(windows)]
    {
        use std::os::windows::fs::FileExt;
        let mut got = 0;
        while got < buf.len() {
            let n = file.seek_read(&mut buf[got..], offset)?;
            if n == 0 {
                return Err(io::ErrorKind::UnexpectedEof.into());
            }
            got += n;
            offset += n as u64;
        }
        Ok(())
    }
}

/// On NTFS, writing far into a freshly sized file forces Windows to zero-fill
/// everything before it, which stalls big downloads. Marking the file sparse
/// avoids that. Best effort: failures are ignored.
pub fn make_sparse(file: &File) {
    #[cfg(windows)]
    unsafe {
        use std::os::windows::io::AsRawHandle;
        use windows_sys::Win32::System::Ioctl::FSCTL_SET_SPARSE;
        use windows_sys::Win32::System::IO::DeviceIoControl;
        let mut returned: u32 = 0;
        DeviceIoControl(
            file.as_raw_handle() as _,
            FSCTL_SET_SPARSE,
            std::ptr::null(),
            0,
            std::ptr::null_mut(),
            0,
            &mut returned,
            std::ptr::null_mut(),
        );
    }
    #[cfg(not(windows))]
    let _ = file;
}

/// Windows: the file hidden (or shown again). The temporary file of a running
/// download is hidden, so nobody takes it for the file or deletes it; it is
/// shown again as soon as the download stops (other programs, ffmpeg among
/// them, can't write over a hidden file). Best effort.
pub fn set_hidden(path: &std::path::Path, hidden: bool) {
    #[cfg(windows)]
    {
        use std::os::windows::ffi::OsStrExt;
        use windows_sys::Win32::Storage::FileSystem::{GetFileAttributesW, SetFileAttributesW, FILE_ATTRIBUTE_HIDDEN, INVALID_FILE_ATTRIBUTES};
        let wide: Vec<u16> = path.as_os_str().encode_wide().chain(Some(0)).collect();
        // SAFETY: `wide` is a NUL-terminated path that lives through both calls
        unsafe {
            let now = GetFileAttributesW(wide.as_ptr());
            if now == INVALID_FILE_ATTRIBUTES {
                return;
            }
            let want = if hidden { now | FILE_ATTRIBUTE_HIDDEN } else { now & !FILE_ATTRIBUTE_HIDDEN };
            if want != now {
                SetFileAttributesW(wide.as_ptr(), want);
            }
        }
    }
    #[cfg(not(windows))]
    let _ = (path, hidden);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn chunk_writer_parallel_integrity_and_written_tracking() {
        let tmp = std::env::temp_dir().join(format!("ddm-chunkwriter-test-{}.bin", std::process::id()));
        let _ = std::fs::remove_file(&tmp);
        let total = 8 * 1024 * 1024usize; // 8 MB across 8 concurrent writers (multiple 256 KB flushes each)
        let expected: Vec<u8> = (0..total).map(|i| ((i.wrapping_mul(31) ^ (i >> 7)) & 0xff) as u8).collect();
        let expected = Arc::new(expected);
        {
            let mut opts = OpenOptions::new();
            opts.create(true).read(true).write(true).truncate(true);
            #[cfg(windows)]
            {
                use std::os::windows::fs::OpenOptionsExt;
                opts.share_mode(1 | 2);
            }
            let f = opts.open(&tmp).unwrap();
            make_sparse(&f);
            f.set_len(total as u64).unwrap();
        }
        let segs = Arc::new(Mutex::new(crate::segments::plan(total as u64, 8, 64 * 1024)));
        {
            let mut t = segs.lock_ok();
            for s in t.iter_mut() {
                s.written = Some(s.start);
                s.on_disk = Some(s.start);
            }
        }
        let mut set = tokio::task::JoinSet::new();
        for idx in 0..8 {
            let p = tmp.clone();
            let segs = segs.clone();
            let data = expected.clone();
            set.spawn(async move {
                let f = Arc::new(open_shared_rw(&p).unwrap());
                let (start, end) = {
                    let t = segs.lock_ok();
                    (t[idx].start, t[idx].end)
                };
                let mut writer = ChunkWriter::new(f, segs.clone(), idx);
                let mut cur = start;
                // Stream in realistic 16 KB TLS-sized chunks
                while cur < end {
                    let take = (16 * 1024u64).min(end - cur) as usize;
                    {
                        let mut t = segs.lock_ok();
                        t[idx].pos += take as u64;
                    }
                    writer.push(cur, &data[cur as usize..cur as usize + take]).await.unwrap();
                    cur += take as u64;
                }
                writer.flush_all().await.unwrap();
            });
        }
        while let Some(res) = set.join_next().await {
            res.unwrap();
        }
        {
            let t = segs.lock_ok();
            for s in t.iter() {
                assert_eq!(s.pos, s.end);
                assert_eq!(s.written, Some(s.end));
            }
        }
        let got = std::fs::read(&tmp).unwrap();
        let _ = std::fs::remove_file(&tmp);
        assert_eq!(got.len(), expected.len());
        assert_eq!(got, *expected);
    }
}
