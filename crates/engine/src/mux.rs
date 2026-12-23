//! Joining a video-only and an audio-only file into one playable file.
//! Uses ffmpeg in "copy" mode: no re-encoding, so it takes seconds and keeps
//! the original quality.

use anyhow::{bail, Context};
use std::path::{Path, PathBuf};
use std::process::Command;

/// A helper program (ffmpeg, yt-dlp): the copy in the app's "tools"
/// folder wins, then one next to EzooDownload.exe, then PATH.
pub fn find_tool(name: &str) -> Option<PathBuf> {
    let exe_name = if cfg!(windows) { format!("{name}.exe") } else { name.to_string() };
    // yt-dlp: its folder build first (it starts much faster)
    if name == "yt-dlp" {
        if let Some(p) = crate::tools::ytdlp_folder_build() {
            return Some(p);
        }
    }
    if let Some(p) = crate::tools::bundled(name) {
        return Some(p);
    }
    if let Ok(me) = std::env::current_exe() {
        let local = me.with_file_name(&exe_name);
        if local.exists() {
            return Some(local);
        }
        let in_folder = me.with_file_name(name).join("bin").join(&exe_name);
        if in_folder.exists() {
            return Some(in_folder);
        }
    }
    let mut probe = Command::new(&exe_name);
    probe.arg("--version");
    hide_window(&mut probe);
    match probe.output() {
        Ok(o) if o.status.success() => Some(PathBuf::from(exe_name)),
        // ffmpeg prints its version with -version and fails on --version
        Ok(_) if name == "ffmpeg" => {
            let mut p = Command::new(&exe_name);
            p.arg("-version");
            hide_window(&mut p);
            p.output().ok().filter(|o| o.status.success()).map(|_| PathBuf::from(&exe_name))
        }
        _ => None,
    }
}

pub fn find_ffmpeg() -> Option<PathBuf> {
    find_tool("ffmpeg")
}

/// ffmpeg muxer name for the final file extension. The output path ends in
/// `.sgpart` while downloading, so ffmpeg can't guess it from the name.
pub fn format_for(file_name: &str) -> &'static str {
    match crate::filename::extension(file_name).as_str() {
        "webm" => "webm",
        "mkv" => "matroska",
        "m4a" | "mp4" | "m4v" | "mov" => "mp4",
        _ => "matroska",
    }
}

/// Files from this size on are written once only: the "plays while still
/// loading" order of an MP4 file (+faststart) writes the whole file a second
/// time, minutes for a big video, and a file on the computer plays and
/// winds forward as well without it.
const FASTSTART_UP_TO: u64 = 1 << 30;

fn len_of(p: &Path) -> u64 {
    std::fs::metadata(p).map(|m| m.len()).unwrap_or(0)
}

/// Run ffmpeg (`cmd`, its output file last) and tell how far it is: how much
/// of `expected` bytes `output` has. Stopped at once when `cancel` fires.
/// Gives what ffmpeg said when it failed.
pub fn run_watched(
    cmd: &mut Command,
    output: &Path,
    expected: u64,
    on: &dyn Fn(f64),
    cancel: Option<&tokio_util::sync::CancellationToken>,
) -> anyhow::Result<()> {
    use std::io::Read;
    use std::process::Stdio;
    hide_window(cmd);
    let mut child = cmd.stdin(Stdio::null()).stdout(Stdio::null()).stderr(Stdio::piped()).spawn().context("could not start ffmpeg")?;
    let mut stderr = child.stderr.take();
    let errors = std::thread::spawn(move || {
        let mut s = String::new();
        if let Some(e) = stderr.as_mut() {
            let _ = e.read_to_string(&mut s);
        }
        s
    });
    let status = loop {
        if let Some(st) = child.try_wait()? {
            break st;
        }
        if cancel.is_some_and(|c| c.is_cancelled()) {
            let _ = child.kill();
            let _ = child.wait();
            let _ = errors.join();
            return Err(crate::http_download::Cancelled.into());
        }
        if expected > 0 {
            on((len_of(output) as f64 / expected as f64).min(0.99));
        }
        std::thread::sleep(std::time::Duration::from_millis(300));
    };
    let said = errors.join().unwrap_or_default();
    if !status.success() {
        let last = said.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or("unknown error").to_string();
        bail!("{last}");
    }
    on(1.0);
    Ok(())
}

pub fn merge(
    video: &Path,
    audio: &Path,
    output: &Path,
    final_name: &str,
    on: &dyn Fn(f64),
    cancel: Option<&tokio_util::sync::CancellationToken>,
) -> anyhow::Result<()> {
    let Some(ffmpeg) = find_ffmpeg() else {
        bail!("{MISSING}");
    };
    let format = format_for(final_name);
    let expected = len_of(video) + len_of(audio);
    let mut cmd = Command::new(&ffmpeg);
    cmd.args(["-hide_banner", "-loglevel", "error", "-y", "-i"])
        .arg(video)
        .arg("-i")
        .arg(audio)
        .args(["-map", "0:v:0", "-map", "1:a:0", "-c", "copy"]);
    if format == "mp4" && expected < FASTSTART_UP_TO {
        // play while still loading, like normal web videos
        cmd.args(["-movflags", "+faststart"]);
    }
    cmd.args(["-f", format]).arg(output);
    run_watched(&mut cmd, output, expected, on, cancel).map_err(|e| match e.downcast::<crate::http_download::Cancelled>() {
        Ok(c) => anyhow::Error::new(c),
        Err(e) => anyhow::anyhow!("ffmpeg could not merge video and audio: {e}"),
    })
}

/// What to say when our ffmpeg.exe is not there (it comes with the setup).
pub const MISSING: &str = "ffmpeg.exe is missing from the \"tools\" folder of Download Desk Manager and could not be downloaded again (no internet, or an antivirus removes it): install Download Desk Manager again, or allow ffmpeg.exe in the antivirus";

/// Returns true if `path` starts with a standard ISO BMFF / MP4 `ftyp` box.
pub fn is_valid_mp4(path: &Path) -> bool {
    use std::io::Read;
    let Ok(mut f) = std::fs::File::open(path) else {
        return false;
    };
    let mut hdr = [0u8; 12];
    f.read_exact(&mut hdr).is_ok() && &hdr[4..8] == b"ftyp"
}

/// Detects whether a downloaded stream is masked with dummy PNG image headers
/// before MPEG-TS packets (common on hosts like StreamHG, HydraHD, etc.).
pub fn has_png_obfuscation(path: &Path) -> bool {
    use std::io::Read;
    const PNG_SIG: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
    let Ok(mut f) = std::fs::File::open(path) else {
        return false;
    };
    let mut buf = vec![0u8; 8192];
    let Ok(n) = f.read(&mut buf) else {
        return false;
    };
    buf[..n].windows(PNG_SIG.len()).any(|w| w == PNG_SIG)
}

fn has_mpegts_sync_in(buf: &[u8]) -> bool {
    for stride in [188usize, 192usize] {
        // Require at least 3 consecutive sync bytes (0x47) at exact packet stride
        // (or 4 when buffer is large enough) so plain text / TypeScript files never match.
        let hops = if buf.len() >= stride * 3 + 1 { 3 } else if buf.len() >= stride * 2 + 1 { 2 } else { continue };
        let limit = buf.len().saturating_sub(stride * hops);
        for i in 0..limit.min(8192) {
            if buf[i] == 0x47 && (1..=hops).all(|k| buf[i + k * stride] == 0x47) {
                return true;
            }
        }
    }
    false
}

/// Returns true if `path` contains real MPEG-TS / M2TS video packets (including
/// PNG-obfuscated TS streams), and false for plain text files such as TypeScript `.ts`.
pub fn is_ts_video(path: &Path) -> bool {
    use std::io::Read;
    const PNG_SIG: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
    const IEND_SIG: &[u8; 4] = b"IEND";
    let Ok(mut f) = std::fs::File::open(path) else {
        return false;
    };
    let mut buf = vec![0u8; 65_536];
    let Ok(n) = f.read(&mut buf) else {
        return false;
    };
    let buf = &buf[..n];
    if has_mpegts_sync_in(buf) {
        return true;
    }
    // Check for MPEG-TS packets immediately after a dummy PNG wrapper
    if let Some(png_pos) = buf.windows(PNG_SIG.len()).position(|w| w == PNG_SIG) {
        if let Some(rel_iend) = buf[png_pos..].windows(IEND_SIG.len()).position(|w| w == IEND_SIG) {
            let after = png_pos + rel_iend + 8; // IEND (4) + CRC (4)
            if after < buf.len() && has_mpegts_sync_in(&buf[after..]) {
                return true;
            }
        }
    }
    false
}

fn find_bytes(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack.windows(needle.len()).position(|w| w == needle)
}

/// Strips dummy PNG image wrappers (`\x89PNG...IEND<crc>`) embedded before MPEG-TS
/// segments. Returns `Ok(true)` if at least one PNG header was stripped.
fn deobfuscate_png_ts(src: &Path, dst: &Path) -> anyhow::Result<bool> {
    use std::io::{Read, Write};
    const PNG_SIG: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
    const IEND_SIG: &[u8; 4] = b"IEND";

    let mut fin = std::fs::File::open(src)?;
    let mut fout = std::fs::File::create(dst)?;
    let mut buf: Vec<u8> = Vec::with_capacity(2 * 1024 * 1024);
    let mut chunk = vec![0u8; 1024 * 1024];
    let mut stripped = 0usize;

    loop {
        let n = fin.read(&mut chunk)?;
        if n == 0 {
            if !buf.is_empty() {
                if let Some(idx) = find_bytes(&buf, PNG_SIG) {
                    fout.write_all(&buf[..idx])?;
                    if let Some(rel) = find_bytes(&buf[idx..], IEND_SIG) {
                        let skip_end = (idx + rel + 8).min(buf.len());
                        fout.write_all(&buf[skip_end..])?;
                        stripped += 1;
                    } else {
                        fout.write_all(&buf[idx..])?;
                    }
                } else {
                    fout.write_all(&buf)?;
                }
            }
            break;
        }
        buf.extend_from_slice(&chunk[..n]);
        loop {
            let Some(idx) = find_bytes(&buf, PNG_SIG) else {
                let keep = 16usize.min(buf.len());
                let flush_len = buf.len() - keep;
                if flush_len > 0 {
                    fout.write_all(&buf[..flush_len])?;
                    buf.drain(..flush_len);
                }
                break;
            };
            if idx > 0 {
                fout.write_all(&buf[..idx])?;
                buf.drain(..idx);
            }
            let Some(rel) = find_bytes(&buf, IEND_SIG) else {
                // Keep waiting for IEND unless this isn't a tiny fake header (> 2 MB)
                if buf.len() > 2 * 1024 * 1024 {
                    fout.write_all(&buf[..PNG_SIG.len()])?;
                    buf.drain(..PNG_SIG.len());
                    continue;
                }
                break;
            };
            if buf.len() < rel + 8 {
                break;
            }
            buf.drain(..rel + 8);
            stripped += 1;
        }
    }
    fout.flush()?;
    let out_len = std::fs::metadata(dst).map(|m| m.len()).unwrap_or(0);
    Ok(stripped > 0 && out_len > 0)
}

/// A joined stream (HLS or direct `.ts` / `.m2ts` video) into an ordinary MP4
/// file: plays in every player, with seeking. Strictly lossless (`-c copy`):
/// nothing is re-encoded and the original video & audio quality is preserved.
pub fn ts_to_mp4(input: &Path, output: &Path, on: &dyn Fn(f64), cancel: Option<&tokio_util::sync::CancellationToken>) -> anyhow::Result<()> {
    let Some(ffmpeg) = find_ffmpeg() else {
        bail!("{MISSING}");
    };

    // Strip dummy PNG wrappers from obfuscated TS streams when present.
    let deobf_path = output.with_extension("deobf.ts");
    let use_deobf = has_png_obfuscation(input) && deobfuscate_png_ts(input, &deobf_path).unwrap_or(false);
    let src: &Path = if use_deobf { &deobf_path } else { input };

    // An MP4 file is a bit smaller than the transport stream it comes from.
    let expected = len_of(src) * 95 / 100;
    let faststart = expected < FASTSTART_UP_TO;
    let ts_sync = {
        use std::io::Read;
        let mut b = vec![0u8; 16_384];
        std::fs::File::open(src)
            .and_then(|mut f| f.read(&mut b))
            .map(|n| has_mpegts_sync_in(&b[..n]))
            .unwrap_or(false)
    };

    // Lossless remux strategies (all `-c copy`, zero re-encoding):
    //   (force_mpegts_input, add_aac_adtstoasc_bsf)
    let attempts: [(bool, bool); 3] = if ts_sync {
        [(true, false), (true, true), (false, false)]
    } else {
        [(false, false), (false, true), (true, false)]
    };

    let mut last_err: Option<anyhow::Error> = None;
    for (force_mpegts, aac_bsf) in attempts {
        let _ = std::fs::remove_file(output);
        let mut cmd = Command::new(&ffmpeg);
        cmd.args(["-hide_banner", "-loglevel", "error", "-y", "-fflags", "+genpts"]);
        if force_mpegts {
            cmd.args(["-f", "mpegts"]);
        }
        cmd.arg("-i")
            .arg(src)
            .args(["-map", "0:v?", "-map", "0:a?", "-c", "copy"]);
        if aac_bsf {
            cmd.args(["-bsf:a", "aac_adtstoasc"]);
        }
        if faststart {
            cmd.args(["-movflags", "+faststart"]);
        }
        cmd.args(["-f", "mp4"]).arg(output);

        let r = run_watched(&mut cmd, output, expected, on, cancel);
        let made = std::fs::metadata(output).map(|m| m.len() > 0).unwrap_or(false);
        match r {
            Ok(()) if made => {
                if use_deobf {
                    let _ = std::fs::remove_file(&deobf_path);
                }
                return Ok(());
            }
            Ok(()) => {
                let _ = std::fs::remove_file(output);
                last_err = Some(anyhow::anyhow!("ffmpeg could not make the MP4 file: nothing was written"));
            }
            Err(e) => {
                let _ = std::fs::remove_file(output);
                if e.is::<crate::http_download::Cancelled>() {
                    if use_deobf {
                        let _ = std::fs::remove_file(&deobf_path);
                    }
                    return Err(e);
                }
                last_err = Some(anyhow::anyhow!("ffmpeg could not make the MP4 file: {e}"));
            }
        }
    }

    if use_deobf {
        let _ = std::fs::remove_file(&deobf_path);
    }
    Err(last_err.unwrap_or_else(|| anyhow::anyhow!("ffmpeg could not make the MP4 file")))
}

/// "Play while downloading" for picture + sound in two files: one playable
/// file of what is there so far (the first `video_ready` / `audio_ready`
/// bytes, nothing is re-encoded, takes a moment). `output` gets a
/// Matroska (.mkv) file: it takes every kind of picture and sound.
pub fn preview_snapshot(video: &Path, video_ready: u64, audio: Option<(&Path, u64)>, output: &Path) -> anyhow::Result<()> {
    let Some(ffmpeg) = find_ffmpeg() else {
        bail!("{MISSING}");
    };
    // only the part with no gap ("subfile": ffmpeg reads just those bytes)
    let part = |p: &Path, n: u64| {
        let mut s = std::ffi::OsString::from(format!("subfile,,start,0,end,{n},,:"));
        s.push(p.as_os_str());
        s
    };
    let mut cmd = Command::new(&ffmpeg);
    cmd.args(["-hide_banner", "-loglevel", "error", "-y", "-protocol_whitelist", "file,subfile", "-i"])
        .arg(part(video, video_ready));
    if let Some((a, n)) = audio {
        cmd.arg("-i").arg(part(a, n)).args(["-map", "0:v:0", "-map", "1:a:0"]);
    } else {
        cmd.args(["-map", "0:v:0"]);
    }
    cmd.args(["-c", "copy", "-f", "matroska"]).arg(output);
    hide_window(&mut cmd);
    let out = cmd.output().context("could not start ffmpeg")?;
    // the cut at the end makes ffmpeg complain; what it wrote is fine
    let made = std::fs::metadata(output).map(|m| m.len() > 1024).unwrap_or(false);
    if !made {
        let err = String::from_utf8_lossy(&out.stderr);
        let last = err.lines().rev().find(|l| !l.trim().is_empty()).unwrap_or("unknown error");
        bail!("ffmpeg could not prepare the preview: {last}");
    }
    Ok(())
}

/// Turn a downloaded sound (or video) file into an MP3 file.
pub fn to_mp3(input: &Path, output: &Path, kbps: u64, title: Option<&str>) -> anyhow::Result<()> {
    to_mp3_watched(input, output, kbps, title, &|_| {}, None)
}

/// The same, telling how far it is.
pub fn to_mp3_watched(
    input: &Path,
    output: &Path,
    kbps: u64,
    title: Option<&str>,
    on: &dyn Fn(f64),
    cancel: Option<&tokio_util::sync::CancellationToken>,
) -> anyhow::Result<()> {
    let Some(ffmpeg) = find_ffmpeg() else {
        bail!("{MISSING}");
    };
    // the sound usually comes at about 128 kb/s
    let expected = len_of(input) * kbps.max(32) / 128;
    let mut cmd = Command::new(&ffmpeg);
    cmd.args(["-hide_banner", "-loglevel", "error", "-y", "-i"])
        .arg(input)
        .args(["-vn", "-map", "0:a:0", "-map_metadata", "-1", "-c:a", "libmp3lame", "-b:a"])
        .arg(format!("{kbps}k"))
        // the name shows on phones, car radios and players
        .args(["-id3v2_version", "3"]);
    if let Some(t) = title.map(str::trim).filter(|t| !t.is_empty()) {
        cmd.arg("-metadata").arg(format!("title={}", t.chars().take(200).collect::<String>()));
    }
    cmd.args(["-f", "mp3"]).arg(output);
    run_watched(&mut cmd, output, expected, on, cancel).map_err(|e| match e.downcast::<crate::http_download::Cancelled>() {
        Ok(c) => anyhow::Error::new(c),
        Err(e) => anyhow::anyhow!("ffmpeg could not make the MP3 file: {e}"),
    })
}

pub(crate) fn hide_window(cmd: &mut Command) {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    #[cfg(not(windows))]
    let _ = cmd;
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn preview_of_half_downloaded_video_and_sound() {
        let Some(ffmpeg) = find_ffmpeg() else { return };
        let dir = std::env::temp_dir().join(format!("swiftget-preview-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let (v, a) = (dir.join(".x.video.sgpart"), dir.join(".x.audio.sgpart"));
        let gen = |args: &[&str], out: &Path| {
            let ok = Command::new(&ffmpeg).args(["-hide_banner", "-loglevel", "error", "-y"]).args(args).arg(out).status().unwrap();
            assert!(ok.success());
        };
        // like YouTube: fragmented MP4, picture and sound apart
        gen(&["-f", "lavfi", "-i", "testsrc=size=320x240:rate=25:duration=20", "-c:v", "mpeg4", "-an", "-movflags", "+frag_keyframe+empty_moov", "-f", "mp4"], &v);
        gen(&["-f", "lavfi", "-i", "sine=frequency=440:duration=20", "-c:a", "aac", "-vn", "-movflags", "+frag_keyframe+empty_moov", "-f", "mp4"], &a);
        // the files are full size already (sparse), only half is real
        let (vl, al) = (std::fs::metadata(&v).unwrap().len(), std::fs::metadata(&a).unwrap().len());
        let out = dir.join("x (preview).mkv");
        preview_snapshot(&v, vl / 2, Some((&a, al / 2)), &out).unwrap();
        let probe = Command::new(&ffmpeg).arg("-i").arg(&out).output().unwrap();
        let info = String::from_utf8_lossy(&probe.stderr);
        assert!(info.contains("Video: mpeg4") && info.contains("Audio: aac"), "{info}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn stream_to_mp4() {
        let Some(ffmpeg) = find_ffmpeg() else { return };
        let dir = std::env::temp_dir().join(format!("swiftget-ts-test-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let ts = dir.join("x.ts.sgpart");
        let ok = Command::new(&ffmpeg)
            .args(["-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc=size=320x240:rate=25:duration=2", "-f", "lavfi", "-i", "sine=duration=2", "-c:v", "mpeg4", "-c:a", "aac", "-f", "mpegts"])
            .arg(&ts)
            .status()
            .unwrap();
        assert!(ok.success());
        let out = dir.join("x.mp4.tmp");
        ts_to_mp4(&ts, &out, &|_| {}, None).unwrap();
        assert!(is_valid_mp4(&out));
        let probe = Command::new(&ffmpeg).arg("-i").arg(&out).output().unwrap();
        let info = String::from_utf8_lossy(&probe.stderr);
        assert!(info.contains("mp4") && info.contains("Audio: aac"), "{info}");

        // Real MPEG-TS video is detected; plain TypeScript text file is ignored.
        assert!(is_ts_video(&ts));
        let code_ts = dir.join("app.ts");
        std::fs::write(&code_ts, "export function greet(name: string): string { return `Hi ${name}`; }\n".repeat(40)).unwrap();
        assert!(!is_ts_video(&code_ts));

        // PNG-obfuscated TS stream is also detected and remuxed losslessly to MP4.
        let obf = dir.join("obf.ts");
        let mut raw = b"\x89PNG\r\n\x1a\n\x00\x00\x00\x00IEND\xae\x42\x60\x82".to_vec();
        raw.extend_from_slice(&std::fs::read(&ts).unwrap());
        std::fs::write(&obf, &raw).unwrap();
        assert!(is_ts_video(&obf));
        let obf_out = dir.join("obf.mp4.tmp");
        ts_to_mp4(&obf, &obf_out, &|_| {}, None).unwrap();
        assert!(is_valid_mp4(&obf_out));

        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn makes_mp3() {
        let Some(ffmpeg) = find_ffmpeg() else { return };
        let dir = std::env::temp_dir().join("swiftget-mp3-test");
        let _ = std::fs::create_dir_all(&dir);
        let a = dir.join("a.m4a.sgpart");
        let ok = Command::new(&ffmpeg)
            .args(["-hide_banner", "-loglevel", "error", "-y", "-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:a", "aac", "-f", "mp4"])
            .arg(&a)
            .status()
            .unwrap();
        assert!(ok.success());
        let out = dir.join("song.mp3.tmp");
        to_mp3(&a, &out, 192, Some("Song")).unwrap();
        let probe = Command::new(&ffmpeg).arg("-i").arg(&out).output().unwrap();
        let info = String::from_utf8_lossy(&probe.stderr);
        assert!(info.contains("Audio: mp3") && info.contains("Song"), "{info}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    /// Real merge, only when ffmpeg is installed (skipped otherwise).
    #[test]
    fn merges_video_and_audio() {
        let Some(ffmpeg) = find_ffmpeg() else { return };
        let dir = std::env::temp_dir().join("swiftget-mux-test");
        let _ = std::fs::create_dir_all(&dir);
        let (v, a) = (dir.join("v.mp4"), dir.join("a.m4a"));
        let gen = |args: &[&str]| {
            let ok = Command::new(&ffmpeg).args(["-hide_banner", "-loglevel", "error", "-y"]).args(args).status().unwrap();
            assert!(ok.success());
        };
        gen(&["-f", "lavfi", "-i", "testsrc=size=320x240:rate=25:duration=2", "-c:v", "mpeg4", "-an", v.to_str().unwrap()]);
        gen(&["-f", "lavfi", "-i", "sine=frequency=440:duration=2", "-c:a", "aac", "-vn", a.to_str().unwrap()]);
        // the output still has the .sgpart name while downloading
        let out = dir.join("Clip [1080p].mp4.sgpart");
        let last = std::cell::Cell::new(0.0);
        merge(&v, &a, &out, "Clip [1080p].mp4", &|f| last.set(f), None).unwrap();
        // the second bar reaches its end
        assert_eq!(last.get(), 1.0);
        let probe = Command::new(&ffmpeg).arg("-i").arg(&out).output().unwrap();
        let info = String::from_utf8_lossy(&probe.stderr);
        assert!(info.contains("Video: mpeg4") && info.contains("Audio: aac"), "{info}");
        let _ = std::fs::remove_dir_all(&dir);
    }

    #[test]
    fn formats() {
        assert_eq!(format_for("a [1080p].mp4"), "mp4");
        assert_eq!(format_for("a.webm"), "webm");
        assert_eq!(format_for("a.mkv"), "matroska");
    }
}
