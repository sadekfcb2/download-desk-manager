//! "Add a torrent": a magnet link, `.torrent` URL, or `.torrent` file, the
//! files it shares (each can be left out or filtered), the folder, and:
//!   1. normal download (powered by in-process `librqbit`);
//!   2. fetch files (inspect magnet / `.torrent` URL file list without downloading);
//!   3. download & watch (starts download with first+last pieces prioritized and opens streaming player);
//!   4. watch only without downloading (streams into a temporary folder and cleans up automatically);
//!   5. verify & resume incomplete files downloaded in another program (qBittorrent, uTorrent,
//!      BitTorrent, Transmission, BitComet, FDM, etc.) using exact SHA-1 piece verification!

use crate::i18n::{t, tf};
use crate::open_window;
use crate::*;
use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use swiftget_engine::torrent;

thread_local! {
    /// opens the window from places that only have the shared context
    static OPENER: std::cell::RefCell<Option<Ui>> = const { std::cell::RefCell::new(None) };
    /// full unfiltered file list of the currently loaded torrent
    static ALL_FILES: std::cell::RefCell<Vec<(bool, torrent::TorrentFile)>> = const { std::cell::RefCell::new(Vec::new()) };
    /// visible row indices -> index in ALL_FILES
    static SHOWN_INDICES: std::cell::RefCell<Vec<usize>> = const { std::cell::RefCell::new(Vec::new()) };
    /// per-file verification label (1-based index -> "67% · 1.2 GB")
    static VERIFY_BADGES: std::cell::RefCell<HashMap<usize, String>> = std::cell::RefCell::new(HashMap::new());
    /// last completed external-file verification report (for 1-click resume)
    static LAST_REPORT: std::cell::RefCell<Option<torrent::VerifyReport>> = const { std::cell::RefCell::new(None) };
}

/// Active Watch-Only stream session (info-hash gid + temp folder)
static STREAM_SEQ: AtomicU64 = AtomicU64::new(1);
static ACTIVE_STREAM: std::sync::Mutex<Option<(String, PathBuf)>> = std::sync::Mutex::new(None);
/// Cancellation flag for an active SHA-1 file verification scan
static VERIFY_CANCEL: std::sync::Mutex<Option<Arc<AtomicBool>>> = std::sync::Mutex::new(None);

/// Open the torrent window with this magnet link / .torrent file.
pub(crate) fn open_source(source: &str) {
    if let Some(ui) = OPENER.with(|o| o.borrow().clone()) {
        open(&ui, Some(source));
    }
}

/// A web address of a .torrent file (by its name), not something to save as it is.
pub(crate) fn looks_like_torrent(url: &str, file_name: Option<&str>) -> bool {
    let path = url::Url::parse(url)
        .map(|u| u.path().to_ascii_lowercase())
        .unwrap_or_default();
    (url.starts_with("http://") || url.starts_with("https://"))
        && (path.ends_with(".torrent")
            || file_name.is_some_and(|n| n.trim().to_ascii_lowercase().ends_with(".torrent")))
}

/// A .torrent link clicked in the browser: fetched immediately and opened in the torrent window.
pub(crate) fn fetch_and_open(ctx: &Ctx, url: String, headers: RequestHeaders, file_name: Option<String>) {
    let mgr = ctx.mgr.clone();
    ctx.rt.spawn(async move {
        let result = mgr.fetch_torrent_file(&url, &headers).await;
        let _ = slint::invoke_from_event_loop(move || match result {
            Ok(path) => open_source(&path.display().to_string()),
            Err(_) => {
                if let Some(ui) = OPENER.with(|o| o.borrow().clone()) {
                    open_add_dialog(&ui.ctx, url, headers, file_name, VideoExtra::default());
                }
            }
        });
    });
}

/// Open the torrent window showing the files of an existing torrent download.
pub(crate) fn open_for_download(ui: &Ui, id: u64) {
    let Some(v) = ui.ctx.mgr.get(id) else { return };
    if v.kind != DownloadKind::Torrent {
        return;
    }
    let save_dir = if v.save_path.is_dir() {
        v.save_path.clone()
    } else {
        v.save_path.parent().map(|p| p.to_path_buf()).unwrap_or_else(|| v.save_path.clone())
    };
    open(ui, Some(&v.url));
    if let Some(d) = ui.torrent.upgrade() {
        d.set_folder(save_dir.display().to_string().into());
        if d.get_name().is_empty() {
            d.set_name(v.file_name.into());
        }
        if d.get_files().row_count() == 0 {
            if let Some(live) = ui.ctx.mgr.torrent_live(id) {
                if !live.files.is_empty() {
                    let synth: Vec<(bool, torrent::TorrentFile)> = live
                        .files
                        .iter()
                        .map(|f| {
                            let rel = f
                                .path
                                .strip_prefix(&save_dir)
                                .unwrap_or(&f.path)
                                .to_string_lossy()
                                .replace('\\', "/");
                            (
                                f.selected,
                                torrent::TorrentFile {
                                    path: rel,
                                    size: f.size,
                                    index: f.index,
                                },
                            )
                        })
                        .collect();
                    let total: u64 = synth.iter().map(|(_, f)| f.size).sum();
                    let has_media = synth.iter().any(|(_, f)| torrent::is_media_file(&f.path));
                    d.set_magnet(false);
                    d.set_has_media(has_media);
                    d.set_info(tf("{} in {} files", &[&fmt_size(total), &synth.len()]).into());
                    ALL_FILES.with(|a| *a.borrow_mut() = synth);
                    rebuild_rows(&d, &ui.torrent_rows);
                }
            }
        }
    }
}

/// Open the torrent window and guide the user directly into verifying & resuming
/// an incomplete download from another program.
pub(crate) fn open_verify_mode(ui: &Ui) {
    open(ui, None);
    let Some(d) = ui.torrent.upgrade() else { return };
    if d.get_source().trim().is_empty() {
        d.set_front(false);
        if let Some(p) = crate::winfx::on_top_of(crate::winfx::file_box(), d.window())
            .add_filter("Torrent", &["torrent"])
            .pick_file()
        {
            d.set_source(p.display().to_string().into());
            d.invoke_load();
            d.set_verify_summary(
                t("Torrent loaded. Now click “Check incomplete file…” or “Check folder…” to scan your partial files.").into(),
            );
        }
    } else {
        d.invoke_verify_existing_file();
    }
}

fn clear_verify_state(d: &TorrentDialog) {
    if let Some(flag) = VERIFY_CANCEL.lock().unwrap_or_else(|p| p.into_inner()).take() {
        flag.store(true, Ordering::Relaxed);
    }
    VERIFY_BADGES.with(|b| b.borrow_mut().clear());
    LAST_REPORT.with(|r| *r.borrow_mut() = None);
    d.set_verifying(false);
    d.set_verify_progress(0.0);
    d.set_verify_summary(SharedString::new());
    d.set_verify_ready(false);
    d.set_verify_client(SharedString::new());
}

pub(crate) fn open(ui: &Ui, source: Option<&str>) {
    let Some(d) = ui.torrent.upgrade() else { return };
    clear_verify_state(&d);
    match source {
        Some(s) => {
            d.set_source(s.into());
            d.set_resolved_source(SharedString::new());
        }
        None if !d.window().is_visible() => {
            let clip = arboard::Clipboard::new()
                .ok()
                .and_then(|mut c| c.get_text().ok())
                .unwrap_or_default();
            let trimmed = clip.trim();
            d.set_source(
                if torrent::is_magnet(trimmed) || torrent::is_torrent_url(trimmed) {
                    trimmed.into()
                } else {
                    SharedString::new()
                },
            );
            d.set_resolved_source(SharedString::new());
        }
        None => {}
    }
    d.set_filter(SharedString::new());
    d.set_media_only(false);
    d.invoke_load();
    open_window!(d);
    d.window().set_minimized(false);
}

fn checked_summary(all: &[(bool, torrent::TorrentFile)]) -> String {
    let checked_count = all.iter().filter(|(c, _)| *c).count();
    let checked_bytes: u64 = all.iter().filter(|(c, _)| *c).map(|(_, f)| f.size).sum();
    if checked_bytes > 0 {
        format!(
            "{} ({})",
            tf("{} of {} files checked", &[&checked_count, &all.len()]),
            fmt_size(checked_bytes)
        )
    } else {
        tf("{} of {} files checked", &[&checked_count, &all.len()])
    }
}

/// "1,3,4": the torrent's 1-based indices of checked files; `None` when all are checked.
fn selection(rows: &VecModel<LinkRow>) -> Option<String> {
    let all_with_state = ALL_FILES.with(|a| a.borrow().clone());
    if !all_with_state.is_empty() {
        if all_with_state.iter().all(|(c, _)| *c) {
            return None;
        }
        return Some(
            all_with_state
                .iter()
                .filter(|(c, _)| *c)
                .map(|(_, f)| f.index.to_string())
                .collect::<Vec<_>>()
                .join(","),
        );
    }
    let all: Vec<LinkRow> = (0..rows.row_count()).filter_map(|i| rows.row_data(i)).collect();
    if all.iter().all(|r| r.checked) {
        return None;
    }
    Some(
        all.iter()
            .filter(|r| r.checked)
            .map(|r| r.text.to_string())
            .collect::<Vec<_>>()
            .join(","),
    )
}

fn rebuild_rows(d: &TorrentDialog, rows: &VecModel<LinkRow>) {
    let q = d.get_filter().to_lowercase();
    let media_only = d.get_media_only();
    let all = ALL_FILES.with(|a| a.borrow().clone());
    let badges = VERIFY_BADGES.with(|b| b.borrow().clone());
    let mut shown = Vec::new();
    let mut vec = Vec::new();
    for (idx, (checked, f)) in all.iter().enumerate() {
        let is_media = torrent::is_media_file(&f.path);
        if media_only && !is_media {
            continue;
        }
        if !q.is_empty() && !f.path.to_lowercase().contains(&q) {
            continue;
        }
        shown.push(idx);
        let badge = badges.get(&f.index).cloned().unwrap_or_default();
        vec.push(LinkRow {
            checked: *checked,
            name: f.path.clone().into(),
            rtl: crate::i18n::rtl_text(&f.path),
            kind: kind_for(&f.path).into(),
            ext: fmt_size(f.size).into(),
            text: f.index.to_string().into(),
            url: if is_media { "media".into() } else { SharedString::new() },
            size: badge.into(),
        });
    }
    SHOWN_INDICES.with(|s| *s.borrow_mut() = shown);
    rows.set_vec(vec);
    d.set_checked_text(checked_summary(&all).into());
}

fn populate_info(
    d: &TorrentDialog,
    rows: &VecModel<LinkRow>,
    settings: &Settings,
    info: torrent::TorrentInfo,
) {
    let has_media = info.files.iter().any(|f| torrent::is_media_file(&f.path));
    d.set_magnet(false);
    d.set_has_media(has_media);
    d.set_name(info.name.clone().into());
    d.set_info(tf("{} in {} files", &[&fmt_size(info.total), &info.files.len()]).into());
    if let Some(big) = info.files.iter().max_by_key(|f| f.size) {
        d.set_folder(
            settings
                .dir_for(&settings.category_of(&big.path, ""))
                .display()
                .to_string()
                .into(),
        );
    }
    let list: Vec<(bool, torrent::TorrentFile)> = info.files.into_iter().map(|f| (true, f)).collect();
    ALL_FILES.with(|a| *a.borrow_mut() = list);
    rebuild_rows(d, rows);
}

/// Stop any active Watch-Only stream and delete its temporary folder.
pub(crate) fn stop_active_stream(mgr: &Arc<Manager>) {
    let prev = ACTIVE_STREAM.lock().unwrap_or_else(|p| p.into_inner()).take();
    if let Some((gid, dir)) = prev {
        let bt = mgr.torrents().clone();
        mgr.runtime().spawn(async move {
            bt.forget(&gid).await;
            tokio::time::sleep(std::time::Duration::from_millis(500)).await;
            let _ = std::fs::remove_dir_all(&dir);
        });
    }
}

/// Clean up all temporary torrent stream directories on exit.
#[allow(dead_code)]
pub(crate) fn cleanup_all_streams(mgr: &Arc<Manager>) {
    stop_active_stream(mgr);
    let base = std::env::temp_dir().join("ddm-torrent-stream");
    let _ = std::fs::remove_dir_all(&base);
}

fn effective_source(d: &TorrentDialog) -> String {
    let resolved = d.get_resolved_source().trim().to_string();
    if !resolved.is_empty() && std::path::Path::new(&resolved).is_file() {
        return resolved;
    }
    d.get_source().trim().trim_matches('"').to_string()
}

fn start_watch_only_session(
    w: slint::Weak<TorrentDialog>,
    mgr: Arc<Manager>,
    source: String,
    select_file: Option<String>,
) {
    let Some(d) = w.upgrade() else { return };
    if !torrent::is_torrent_source(&source) && !torrent::is_torrent_url(&source) {
        d.set_message(t("This is not a magnet link or a .torrent file").into());
        return;
    }
    stop_active_stream(&mgr);

    let seq = STREAM_SEQ.fetch_add(1, Ordering::Relaxed);
    let stream_dir = std::env::temp_dir()
        .join("ddm-torrent-stream")
        .join(format!("s-{seq}"));
    let _ = std::fs::create_dir_all(&stream_dir);

    d.set_message(SharedString::new());
    d.set_fetching(false);
    d.set_streaming(true);
    d.set_stream_status(t("Connecting to peers & buffering media for instant playback…").into());

    let bt = mgr.torrents().clone();
    let rt_handle = mgr.runtime().clone();
    let settings = mgr.settings();
    let limit_kb = settings.effective_limit() / 1024;
    let mgr_bg = mgr.clone();

    mgr.runtime().spawn(async move {
        let actual_src = if torrent::is_torrent_url(&source) {
            match mgr_bg.fetch_torrent_file(&source, &RequestHeaders::default()).await {
                Ok(p) => p.to_string_lossy().into_owned(),
                Err(e) => {
                    let msg = format!("{e:#}");
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Some(d) = w.upgrade() {
                            d.set_streaming(false);
                            d.set_stream_status(SharedString::new());
                            d.set_message(msg.into());
                        }
                    });
                    let _ = std::fs::remove_dir_all(&stream_dir);
                    return;
                }
            }
        } else {
            source.clone()
        };

        let opts = torrent::AddOptions {
            dir: stream_dir.clone(),
            select: select_file.clone(),
            download_limit_kb: limit_kb,
            check: false,
            first_last: true,
            trackers: Vec::new(),
            turbo: bt.is_turbo(),
        };

        let gid = match bt.add(&actual_src, &opts).await {
            Ok(g) => g,
            Err(e) => {
                let msg = format!("{e:#}");
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(d) = w.upgrade() {
                        d.set_streaming(false);
                        d.set_stream_status(SharedString::new());
                        d.set_message(msg.into());
                    }
                });
                let _ = std::fs::remove_dir_all(&stream_dir);
                return;
            }
        };

        *ACTIVE_STREAM.lock().unwrap_or_else(|p| p.into_inner()) = Some((gid.clone(), stream_dir.clone()));

        let mut player_opened = false;
        for _ in 0..7200 {
            tokio::time::sleep(std::time::Duration::from_millis(500)).await;
            let still_active = ACTIVE_STREAM
                .lock()
                .unwrap_or_else(|p| p.into_inner())
                .as_ref()
                .is_some_and(|(_, dir)| dir == &stream_dir);
            if !still_active {
                return;
            }

            let Ok(st) = bt.status(&gid).await else { break };
            if st.status == "error" {
                let err = st.error.unwrap_or_else(|| "Stream failed".into());
                let w2 = w.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(d) = w2.upgrade() {
                        d.set_streaming(false);
                        d.set_stream_status(SharedString::new());
                        d.set_message(err.into());
                    }
                });
                break;
            }

            let files = bt.files(&gid).await.unwrap_or_default();
            if files.is_empty() {
                let status_line = format!(
                    "{} ({} peers)",
                    t("Connecting to peers & buffering media for instant playback…"),
                    st.connections
                );
                let w2 = w.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(d) = w2.upgrade() {
                        d.set_stream_status(status_line.into());
                    }
                });
                continue;
            }

            let chosen: Vec<&torrent::FileState> = files.iter().filter(|f| f.selected).collect();
            let target_file = chosen
                .iter()
                .copied()
                .filter(|f| torrent::is_media_file(&f.path.to_string_lossy()))
                .max_by_key(|f| f.size)
                .or_else(|| chosen.iter().copied().max_by_key(|f| f.size));

            if let Some(tf_state) = target_file {
                let shown_done = tf_state.done.max(st.done);
                let total = tf_state.size.max(st.total);
                let pct = if total > 0 {
                    (shown_done as f64 * 100.0 / total as f64).min(100.0)
                } else {
                    0.0
                };
                if !player_opened && (tf_state.done >= 2 * 1024 * 1024 || st.seeding || (total > 0 && pct >= 3.0)) {
                    player_opened = true;
                    let path_clone = tf_state.path.clone();
                    let bt_s = bt.clone();
                    let rt_s = rt_handle.clone();
                    let gid_s = gid.clone();
                    let fidx = tf_state.index;
                    let fsize = tf_state.size;
                    let _ = slint::invoke_from_event_loop(move || {
                        if let Err(e) = crate::preview::play_torrent_stream(bt_s, rt_s, gid_s, fidx, &path_clone, fsize) {
                            crate::message(&tf("Could not open the player: {}", &[&e]));
                        }
                    });
                }

                let status_line = if player_opened {
                    format!(
                        "{} · {:.1}% · {}/s ({} peers)",
                        t("Streaming in player (temporary – will clean up on stop)"),
                        pct,
                        fmt_size(st.speed),
                        st.connections
                    )
                } else {
                    format!(
                        "{} · {} ({:.1}%) · {}/s ({} peers)",
                        t("Buffering initial pieces for playback…"),
                        fmt_size(shown_done),
                        pct,
                        fmt_size(st.speed),
                        st.connections
                    )
                };
                let w2 = w.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(d) = w2.upgrade() {
                        d.set_stream_status(status_line.into());
                    }
                });
            }
        }
    });
}

fn run_external_verify(
    d: &TorrentDialog,
    rows: &Rc<VecModel<LinkRow>>,
    mgr: &Arc<Manager>,
    pick_folder: bool,
) {
    let mut src = effective_source(d);
    if src.is_empty() {
        d.set_front(false);
        if let Some(p) = crate::winfx::on_top_of(crate::winfx::file_box(), d.window())
            .add_filter("Torrent", &["torrent"])
            .pick_file()
        {
            src = p.display().to_string();
            d.set_source(src.clone().into());
            d.invoke_load();
        } else {
            return;
        }
    }
    if torrent::is_magnet(&src) {
        d.set_message(t("Fetch the magnet file list first (click “Fetch Files”), or open the .torrent file to verify existing data.").into());
        return;
    }
    let torrent_bytes = match std::fs::read(&src) {
        Ok(b) => b,
        Err(e) => {
            d.set_message(tf("This .torrent file can't be read: {}", &[&e]).into());
            return;
        }
    };
    if let Err(e) = torrent::parse_torrent(&torrent_bytes) {
        d.set_message(tf("This .torrent file can't be read: {}", &[&e]).into());
        return;
    }

    d.set_front(false);
    let picked = if pick_folder {
        let mut fb = crate::winfx::on_top_of(crate::winfx::file_box(), d.window());
        let cur = d.get_folder().to_string();
        if !cur.is_empty() {
            fb = fb.set_directory(&cur);
        }
        fb.pick_folder()
    } else {
        let mut fb = crate::winfx::on_top_of(crate::winfx::file_box(), d.window());
        let cur = d.get_folder().to_string();
        if !cur.is_empty() {
            fb = fb.set_directory(&cur);
        }
        fb.pick_file()
    };
    let Some(existing_path) = picked else { return };

    clear_verify_state(d);
    let cancel = Arc::new(AtomicBool::new(false));
    *VERIFY_CANCEL.lock().unwrap_or_else(|p| p.into_inner()) = Some(cancel.clone());

    d.set_message(SharedString::new());
    d.set_verifying(true);
    d.set_verify_progress(0.0);
    d.set_verify_summary(t("Checking existing files (SHA-1 piece verification)…").into());

    let w = d.as_weak();
    let rows_weak_mgr = mgr.clone();
    let _ = rows;

    let _ = std::thread::Builder::new()
        .name("ddm-torrent-verify".into())
        .spawn(move || {
            let w_prog = w.clone();
            let result = torrent::verify_external_files(&torrent_bytes, &existing_path, &cancel, move |done, total| {
                let frac = if total > 0 { done as f32 / total as f32 } else { 0.0 };
                let msg = tf("Verifying pieces: {} / {} ({:.0}%)", &[&done, &total, &(frac * 100.0)]);
                let w2 = w_prog.clone();
                let _ = slint::invoke_from_event_loop(move || {
                    if let Some(d) = w2.upgrade() {
                        d.set_verify_progress(frac);
                        d.set_verify_summary(msg.into());
                    }
                });
            });

            let _ = slint::invoke_from_event_loop(move || {
                let _ = rows_weak_mgr;
                let Some(d) = w.upgrade() else { return };
                d.set_verifying(false);
                match result {
                    Ok(report) if report.cancelled => {
                        d.set_verify_summary(t("Verification cancelled.").into());
                        d.set_verify_ready(false);
                    }
                    Ok(report) => {
                        d.set_verify_progress(1.0);
                        d.set_folder(report.resolved_save_dir.display().to_string().into());
                        if let Some(ref client) = report.detected_client {
                            d.set_verify_client(client.clone().into());
                        }
                        // Populate per-file verified % badges in the file list
                        let mut badges = HashMap::new();
                        for vf in &report.files {
                            let label = if vf.found_path.is_none() {
                                format!("0% · {}", fmt_size(vf.size))
                            } else if let Some(ref ext) = vf.temp_ext {
                                format!("{:.0}% ({ext}) · {}", vf.percent(), fmt_size(vf.size))
                            } else {
                                format!("{:.0}% · {}", vf.percent(), fmt_size(vf.size))
                            };
                            badges.insert(vf.index, label);
                        }
                        VERIFY_BADGES.with(|b| *b.borrow_mut() = badges);
                        if let Some(ui) = OPENER.with(|o| o.borrow().clone()) {
                            rebuild_rows(&d, &ui.torrent_rows);
                        }

                        if report.matched_files == 0 {
                            d.set_verify_ready(false);
                            d.set_verify_summary(
                                t("No matching files for this torrent were found in the chosen location.").into(),
                            );
                        } else if report.verified_bytes >= report.total_bytes && report.total_bytes > 0 {
                            d.set_verify_ready(true);
                            d.set_verify_summary(
                                tf(
                                    "100% verified ({} in {}/{} pieces). Files are already complete!",
                                    &[&fmt_size(report.verified_bytes), &report.verified_pieces, &report.total_pieces],
                                )
                                .into(),
                            );
                        } else {
                            d.set_verify_ready(true);
                            let pct = format!("{:.1}", report.percent());
                            let rename_note = if !report.temp_renames.is_empty() {
                                format!(" · {}", tf("{} partial file(s) will be prepared automatically", &[&report.temp_renames.len()]))
                            } else {
                                String::new()
                            };
                            let summary = format!(
                                "{}{rename_note}",
                                tf(
                                    "Verified {}% ({} / {}) · {}/{} pieces valid · {} remaining",
                                    &[
                                        &pct,
                                        &fmt_size(report.verified_bytes),
                                        &fmt_size(report.total_bytes),
                                        &report.verified_pieces,
                                        &report.total_pieces,
                                        &fmt_size(report.remaining_bytes()),
                                    ],
                                )
                            );
                            d.set_verify_summary(summary.into());
                        }
                        LAST_REPORT.with(|r| *r.borrow_mut() = Some(report));
                    }
                    Err(e) => {
                        d.set_verify_ready(false);
                        d.set_verify_summary(SharedString::new());
                        d.set_message(tf("Could not verify files: {}", &[&format!("{e:#}")]).into());
                    }
                }
            });
        });
}

pub(crate) fn wire(ui: &Ui) {
    OPENER.with(|o| *o.borrow_mut() = Some(ui.clone()));
    let Some(d) = ui.torrent.upgrade() else { return };
    let rows = ui.torrent_rows.clone();
    d.set_files(ModelRc::from(rows.clone()));

    {
        let (w, mgr, rows) = (d.as_weak(), ui.ctx.mgr.clone(), rows.clone());
        d.on_load(move || {
            let Some(d) = w.upgrade() else { return };
            let src = d.get_source().trim().trim_matches('"').to_string();
            ALL_FILES.with(|a| a.borrow_mut().clear());
            SHOWN_INDICES.with(|s| s.borrow_mut().clear());
            clear_verify_state(&d);
            rows.set_vec(Vec::new());
            d.set_message(SharedString::new());
            d.set_magnet(false);
            d.set_fetching(false);
            d.set_has_media(false);
            let settings = mgr.settings();
            if torrent::is_magnet(&src) || torrent::is_torrent_url(&src) {
                d.set_magnet(true);
                d.set_has_media(true);
                d.set_name(
                    torrent::magnet_name(&src)
                        .unwrap_or_else(|| {
                            if torrent::is_torrent_url(&src) {
                                t("Torrent link")
                            } else {
                                t("Magnet link")
                            }
                        })
                        .into(),
                );
                d.set_info(
                    t("Getting the list of files from the people who share it… (or click “Fetch Files” / “Watch Only”)")
                        .into(),
                );
                d.set_checked_text(SharedString::new());
                if d.get_folder().is_empty() {
                    d.set_folder(settings.dir_for("General").display().to_string().into());
                }
                // Auto-fetch magnet metadata like 1.0.12 so user sees files immediately
                if torrent::is_magnet(&src) {
                    let w2 = d.as_weak();
                    let asked = src.clone();
                    mgr.magnet_files(src.clone(), move |r| {
                        let _ = slint::invoke_from_event_loop(move || {
                            let Some(d) = w2.upgrade() else { return };
                            if d.get_source().trim().trim_matches('"') != asked {
                                return;
                            }
                            if let Ok(file) = r {
                                d.set_resolved_source(file.display().to_string().into());
                                d.set_source(file.display().to_string().into());
                                d.invoke_load();
                            }
                        });
                    });
                }
                return;
            }
            d.set_name(SharedString::new());
            d.set_info(SharedString::new());
            d.set_checked_text(SharedString::new());
            if src.is_empty() {
                return;
            }
            if !src.to_ascii_lowercase().ends_with(".torrent") {
                if src.len() > 8 {
                    d.set_message(t("This is not a magnet link or a .torrent file").into());
                }
                return;
            }
            let info = match std::fs::read(&src)
                .map_err(anyhow::Error::from)
                .and_then(|b| torrent::parse_torrent(&b))
            {
                Ok(i) => i,
                Err(e) => {
                    d.set_message(tf("This .torrent file can't be read: {}", &[&e]).into());
                    return;
                }
            };
            populate_info(&d, &rows, &settings, info);
        });
    }

    {
        let (w, mgr) = (d.as_weak(), ui.ctx.mgr.clone());
        d.on_fetch_files(move || {
            let Some(d) = w.upgrade() else { return };
            let src = d.get_source().trim().trim_matches('"').to_string();
            if !torrent::is_magnet(&src) && !torrent::is_torrent_url(&src) {
                return;
            }
            d.set_fetching(true);
            d.set_message(SharedString::new());
            d.set_info(t("Fetching file list from peers without downloading content…").into());

            let w2 = d.as_weak();
            let mgr2 = mgr.clone();
            if torrent::is_torrent_url(&src) {
                mgr.runtime().spawn(async move {
                    let res = mgr2.fetch_torrent_file(&src, &RequestHeaders::default()).await;
                    let _ = slint::invoke_from_event_loop(move || {
                        let Some(d) = w2.upgrade() else { return };
                        d.set_fetching(false);
                        match res {
                            Ok(path) => {
                                d.set_resolved_source(path.display().to_string().into());
                                if let Ok(bytes) = std::fs::read(&path) {
                                    if let Ok(info) = torrent::parse_torrent(&bytes) {
                                        if let Some(ui) = OPENER.with(|o| o.borrow().clone()) {
                                            let settings = mgr2.settings();
                                            populate_info(&d, &ui.torrent_rows, &settings, info);
                                        }
                                    }
                                }
                            }
                            Err(e) => d.set_message(format!("{e:#}").into()),
                        }
                    });
                });
            } else {
                mgr.magnet_files(src, move |res| {
                    let _ = slint::invoke_from_event_loop(move || {
                        let Some(d) = w2.upgrade() else { return };
                        d.set_fetching(false);
                        match res {
                            Ok(path) => {
                                d.set_resolved_source(path.display().to_string().into());
                                if let Ok(bytes) = std::fs::read(&path) {
                                    if let Ok(info) = torrent::parse_torrent(&bytes) {
                                        if let Some(ui) = OPENER.with(|o| o.borrow().clone()) {
                                            let settings = mgr2.settings();
                                            populate_info(&d, &ui.torrent_rows, &settings, info);
                                        }
                                    }
                                }
                            }
                            Err(e) => d.set_message(e.into()),
                        }
                    });
                });
            }
        });
    }

    {
        let w = d.as_weak();
        d.on_pick_file(move || {
            let Some(d) = w.upgrade() else { return };
            d.set_front(false);
            if let Some(p) = crate::winfx::on_top_of(crate::winfx::file_box(), d.window())
                .add_filter("Torrent", &["torrent"])
                .pick_file()
            {
                d.set_resolved_source(SharedString::new());
                d.set_source(p.display().to_string().into());
                d.invoke_load();
            }
        });
    }

    {
        let (w, rows) = (d.as_weak(), rows.clone());
        d.on_toggle(move |i| {
            let Some(d) = w.upgrade() else { return };
            let real_idx = SHOWN_INDICES.with(|s| s.borrow().get(i as usize).copied());
            if let Some(idx) = real_idx {
                ALL_FILES.with(|a| {
                    if let Some(entry) = a.borrow_mut().get_mut(idx) {
                        entry.0 = !entry.0;
                    }
                });
            }
            if let Some(mut r) = rows.row_data(i as usize) {
                r.checked = !r.checked;
                rows.set_row_data(i as usize, r);
            }
            ALL_FILES.with(|a| d.set_checked_text(checked_summary(&a.borrow()).into()));
        });
    }

    {
        let (w, rows) = (d.as_weak(), rows.clone());
        d.on_check_all(move |on| {
            let Some(d) = w.upgrade() else { return };
            SHOWN_INDICES.with(|s| {
                let shown = s.borrow();
                ALL_FILES.with(|a| {
                    let mut all = a.borrow_mut();
                    for &idx in shown.iter() {
                        if let Some(entry) = all.get_mut(idx) {
                            entry.0 = on;
                        }
                    }
                });
            });
            for i in 0..rows.row_count() {
                if let Some(mut r) = rows.row_data(i) {
                    r.checked = on;
                    rows.set_row_data(i, r);
                }
            }
            ALL_FILES.with(|a| d.set_checked_text(checked_summary(&a.borrow()).into()));
        });
    }

    {
        let (w, rows) = (d.as_weak(), rows.clone());
        d.on_filter_changed(move || {
            if let Some(d) = w.upgrade() {
                rebuild_rows(&d, &rows);
            }
        });
    }

    {
        let w = d.as_weak();
        d.on_browse(move || {
            let Some(d) = w.upgrade() else { return };
            d.set_front(false);
            if let Some(dir) = crate::winfx::on_top_of(crate::winfx::file_box(), d.window())
                .set_directory(d.get_folder().as_str())
                .pick_folder()
            {
                d.set_folder(dir.display().to_string().into());
            }
        });
    }

    // ---- Verify & Resume incomplete file / folder from another program
    {
        let (w, rows, mgr) = (d.as_weak(), rows.clone(), ui.ctx.mgr.clone());
        d.on_verify_existing_file(move || {
            if let Some(d) = w.upgrade() {
                run_external_verify(&d, &rows, &mgr, false);
            }
        });
    }
    {
        let (w, rows, mgr) = (d.as_weak(), rows.clone(), ui.ctx.mgr.clone());
        d.on_verify_existing_folder(move || {
            if let Some(d) = w.upgrade() {
                run_external_verify(&d, &rows, &mgr, true);
            }
        });
    }
    {
        let w = d.as_weak();
        d.on_cancel_verify(move || {
            if let Some(flag) = VERIFY_CANCEL.lock().unwrap_or_else(|p| p.into_inner()).as_ref() {
                flag.store(true, Ordering::Relaxed);
            }
            if let Some(d) = w.upgrade() {
                d.set_verifying(false);
            }
        });
    }
    {
        let (w, mgr, rows) = (d.as_weak(), ui.ctx.mgr.clone(), rows.clone());
        d.on_resume_verified(move || {
            let Some(d) = w.upgrade() else { return };
            let report = LAST_REPORT.with(|r| r.borrow().clone());
            let Some(report) = report else {
                d.set_message(t("Check an incomplete file or folder first.").into());
                return;
            };
            if let Err(e) = torrent::prepare_external_resume(&report) {
                d.set_message(tf("Could not prepare files for resume: {}", &[&format!("{e:#}")]).into());
                return;
            }
            let src = effective_source(&d);
            let select = selection(&rows);
            if select.as_deref() == Some("") {
                d.set_message(t("Check at least one file").into());
                return;
            }
            let id = mgr.add(NewDownload {
                url: src,
                save_dir: Some(report.resolved_save_dir.clone()),
                start: true,
                torrent_select: select,
                torrent_recheck: true,
                ..Default::default()
            });
            clear_verify_state(&d);
            d.set_source(SharedString::new());
            d.set_resolved_source(SharedString::new());
            ALL_FILES.with(|a| a.borrow_mut().clear());
            rows.set_vec(Vec::new());
            let _ = d.hide();
            if let Some(ui) = OPENER.with(|o| o.borrow().clone()) {
                crate::show_progress_for_start(&ui, id);
            }
        });
    }

    // ---- Normal Download
    {
        let (w, mgr, rows) = (d.as_weak(), ui.ctx.mgr.clone(), rows.clone());
        d.on_download(move || {
            let Some(d) = w.upgrade() else { return };
            let src = effective_source(&d);
            if !torrent::is_torrent_source(&src) && !torrent::is_torrent_url(&src) {
                d.set_message(t("This is not a magnet link or a .torrent file").into());
                return;
            }
            let select = selection(&rows);
            if select.as_deref() == Some("") {
                d.set_message(t("Check at least one file").into());
                return;
            }
            let folder = d.get_folder().trim().to_string();
            if folder.is_empty() {
                d.set_message(t("Choose where to save it").into());
                return;
            }
            let start = d.get_start_now();
            let id = mgr.add(NewDownload {
                url: src,
                save_dir: Some(PathBuf::from(folder)),
                start,
                torrent_select: select,
                ..Default::default()
            });
            clear_verify_state(&d);
            d.set_source(SharedString::new());
            d.set_resolved_source(SharedString::new());
            ALL_FILES.with(|a| a.borrow_mut().clear());
            rows.set_vec(Vec::new());
            let _ = d.hide();
            if start {
                if let Some(ui) = OPENER.with(|o| o.borrow().clone()) {
                    crate::show_progress_for_start(&ui, id);
                }
            }
        });
    }

    // ---- Download & Watch
    {
        let (w, mgr, rows) = (d.as_weak(), ui.ctx.mgr.clone(), rows.clone());
        d.on_download_and_watch(move || {
            let Some(d) = w.upgrade() else { return };
            let src = effective_source(&d);
            if !torrent::is_torrent_source(&src) && !torrent::is_torrent_url(&src) {
                d.set_message(t("This is not a magnet link or a .torrent file").into());
                return;
            }
            let select = selection(&rows);
            if select.as_deref() == Some("") {
                d.set_message(t("Check at least one file").into());
                return;
            }
            let folder = d.get_folder().trim().to_string();
            if folder.is_empty() {
                d.set_message(t("Choose where to save it").into());
                return;
            }
            let id = mgr.add(NewDownload {
                url: src,
                save_dir: Some(PathBuf::from(folder)),
                start: true,
                torrent_select: select,
                torrent_first_last: true,
                ..Default::default()
            });
            clear_verify_state(&d);
            d.set_source(SharedString::new());
            d.set_resolved_source(SharedString::new());
            ALL_FILES.with(|a| a.borrow_mut().clear());
            rows.set_vec(Vec::new());
            let _ = d.hide();
            if let Some(ui) = OPENER.with(|o| o.borrow().clone()) {
                crate::show_progress_for_start(&ui, id);
                // Auto-open stream once torrent has metadata and initial pieces
                let mgr_w = mgr.clone();
                mgr.runtime().spawn(async move {
                    for _ in 0..180 {
                        tokio::time::sleep(std::time::Duration::from_millis(800)).await;
                        if let Some(swiftget_engine::PreviewSource::Torrent { gid, file_index, path, size }) = mgr_w.preview_source(id) {
                            let bt = mgr_w.torrents().clone();
                            let rt = mgr_w.runtime().clone();
                            let _ = slint::invoke_from_event_loop(move || {
                                let _ = crate::preview::play_torrent_stream(bt, rt, gid, file_index, &path, size);
                            });
                            break;
                        }
                    }
                });
            }
        });
    }

    // ---- Watch Only (No Download)
    {
        let (w, mgr, rows) = (d.as_weak(), ui.ctx.mgr.clone(), rows.clone());
        d.on_watch_only(move || {
            let Some(d) = w.upgrade() else { return };
            let src = effective_source(&d);
            let select = selection(&rows);
            start_watch_only_session(w.clone(), mgr.clone(), src, select);
        });
    }

    // ---- Watch specific media file row
    {
        let (w, mgr) = (d.as_weak(), ui.ctx.mgr.clone());
        d.on_watch_file(move |i| {
            let Some(d) = w.upgrade() else { return };
            let src = effective_source(&d);
            let real_idx = SHOWN_INDICES.with(|s| s.borrow().get(i as usize).copied());
            let file_index = real_idx.and_then(|idx| ALL_FILES.with(|a| a.borrow().get(idx).map(|(_, f)| f.index.to_string())));
            start_watch_only_session(w.clone(), mgr.clone(), src, file_index);
        });
    }

    // ---- Stop Watching
    {
        let (w, mgr) = (d.as_weak(), ui.ctx.mgr.clone());
        d.on_stop_stream(move || {
            stop_active_stream(&mgr);
            if let Some(d) = w.upgrade() {
                d.set_streaming(false);
                d.set_stream_status(SharedString::new());
            }
        });
    }

    {
        let (w, mgr) = (d.as_weak(), ui.ctx.mgr.clone());
        d.on_close_window(move || {
            stop_active_stream(&mgr);
            if let Some(d) = w.upgrade() {
                clear_verify_state(&d);
                d.set_streaming(false);
                d.set_stream_status(SharedString::new());
                let _ = d.hide();
            }
        });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn row(checked: bool, index: usize) -> LinkRow {
        LinkRow { checked, text: index.to_string().into(), ..Default::default() }
    }

    #[test]
    fn chosen_files() {
        ALL_FILES.with(|a| a.borrow_mut().clear());
        let rows = VecModel::from(vec![row(true, 1), row(false, 3), row(true, 4)]);
        assert_eq!(selection(&rows).as_deref(), Some("1,4"));
        let all = VecModel::from(vec![row(true, 1), row(true, 2)]);
        assert_eq!(selection(&all), None);
        let none = VecModel::from(vec![row(false, 1)]);
        assert_eq!(selection(&none).as_deref(), Some(""));
    }
}
