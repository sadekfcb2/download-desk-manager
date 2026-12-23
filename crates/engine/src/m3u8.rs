//! Parsing of HLS playlists (.m3u8).

use anyhow::{anyhow, bail};
use std::collections::HashMap;

#[derive(Debug, Clone, PartialEq)]
pub struct Key {
    pub uri: String,
    pub iv: Option<[u8; 16]>,
}

#[derive(Debug, Clone, PartialEq)]
pub struct Part {
    pub url: String,
    pub sequence: u64,
    pub key: Option<Key>,
    /// only these bytes of the address (#EXT-X-BYTERANGE): (offset, length)
    pub range: Option<(u64, u64)>,
    /// how long it plays, in seconds (#EXTINF)
    pub duration: f64,
}

#[derive(Debug, Default, PartialEq)]
pub struct MediaPlaylist {
    pub init_url: Option<String>,
    /// only these bytes of the init address: (offset, length)
    pub init_range: Option<(u64, u64)>,
    pub parts: Vec<Part>,
    pub ended: bool,
}

/// Parse `KEY=VALUE,KEY="quoted,value"` attribute lists.
pub fn parse_attrs(s: &str) -> HashMap<String, String> {
    let mut out = HashMap::new();
    let mut key = String::new();
    let mut val = String::new();
    let mut in_key = true;
    let mut quoted = false;
    for c in s.chars() {
        if in_key {
            if c == '=' {
                in_key = false;
            } else if c != ',' {
                key.push(c);
            }
        } else if c == '"' {
            quoted = !quoted;
        } else if c == ',' && !quoted {
            out.insert(key.trim().to_ascii_uppercase(), val.clone());
            key.clear();
            val.clear();
            in_key = true;
        } else {
            val.push(c);
        }
    }
    if !key.trim().is_empty() {
        out.insert(key.trim().to_ascii_uppercase(), val);
    }
    out
}

fn resolve(base: &str, rel: &str) -> anyhow::Result<String> {
    let base = url::Url::parse(base)?;
    Ok(base.join(rel.trim())?.to_string())
}

/// Highest-quality video variant of a master playlist, plus its matching
/// separate audio track URI (`#EXT-X-MEDIA:TYPE=AUDIO`) when present.
#[derive(Debug, Clone, PartialEq)]
pub struct MasterPick {
    pub video_url: String,
    pub audio_url: Option<String>,
}

/// Strip a leading UTF-8 BOM if present.
pub fn strip_bom(text: &str) -> &str {
    text.strip_prefix('\u{feff}').unwrap_or(text)
}

/// Returns true if `text` starts with `#EXTM3U` (ignoring BOM, leading whitespace, and case).
pub fn is_m3u8_text(text: &str) -> bool {
    let trimmed = strip_bom(text).trim_start();
    trimmed.len() >= 7 && trimmed[..7].eq_ignore_ascii_case("#EXTM3U")
}

/// For a master playlist, return the highest quality variant URL and any
/// separate `#EXT-X-MEDIA:TYPE=AUDIO` URI belonging to its `AUDIO` group.
pub fn best_master(base: &str, text: &str) -> anyhow::Result<Option<MasterPick>> {
    struct AudioTrack {
        group: String,
        uri: String,
        default: bool,
        autoselect: bool,
    }
    let mut audio_tracks: Vec<AudioTrack> = Vec::new();
    let mut best: Option<(u64, String, Option<String>)> = None;
    let mut pending: Option<(u64, Option<String>)> = None;

    for line in strip_bom(text).lines().map(str::trim) {
        if let Some(attrs) = line.strip_prefix("#EXT-X-MEDIA:") {
            let a = parse_attrs(attrs);
            if a.get("TYPE").is_some_and(|v| v.eq_ignore_ascii_case("AUDIO")) {
                if let (Some(group), Some(uri)) = (a.get("GROUP-ID"), a.get("URI").filter(|u| !u.trim().is_empty())) {
                    if let Ok(resolved) = resolve(base, uri) {
                        audio_tracks.push(AudioTrack {
                            group: group.clone(),
                            uri: resolved,
                            default: a.get("DEFAULT").is_some_and(|v| v.eq_ignore_ascii_case("YES")),
                            autoselect: a.get("AUTOSELECT").is_some_and(|v| v.eq_ignore_ascii_case("YES")),
                        });
                    }
                }
            }
        } else if let Some(attrs) = line.strip_prefix("#EXT-X-STREAM-INF:") {
            let a = parse_attrs(attrs);
            let bw = a.get("BANDWIDTH").and_then(|b| b.parse().ok()).unwrap_or(0);
            let audio_group = a.get("AUDIO").filter(|g| !g.is_empty()).cloned();
            pending = Some((bw, audio_group));
        } else if !line.is_empty() && !line.starts_with('#') {
            if let Some((bw, audio_group)) = pending.take() {
                if best.as_ref().map(|(b, _, _)| bw > *b).unwrap_or(true) {
                    best = Some((bw, resolve(base, line)?, audio_group));
                }
            }
        }
    }
    Ok(best.map(|(_, video_url, audio_group)| {
        let pick_from = |group: Option<&str>| -> Option<String> {
            let matching: Vec<&AudioTrack> = match group {
                Some(g) => audio_tracks.iter().filter(|t| t.group == g).collect(),
                None => audio_tracks.iter().collect(),
            };
            matching
                .iter()
                .find(|t| t.default)
                .or_else(|| matching.iter().find(|t| t.autoselect))
                .or_else(|| matching.first())
                .map(|t| t.uri.clone())
        };
        let audio_url = audio_group
            .as_deref()
            .and_then(|g| pick_from(Some(g)))
            .or_else(|| if audio_group.is_some() { pick_from(None) } else { None });
        MasterPick { video_url, audio_url }
    }))
}

/// For a master playlist, return the URL of the highest quality variant.
pub fn best_variant(base: &str, text: &str) -> anyhow::Result<Option<String>> {
    Ok(best_master(base, text)?.map(|m| m.video_url))
}

/// "1000@200" -> (1000, Some(200)); "1000" -> (1000, None)
fn parse_byterange(s: &str) -> Option<(u64, Option<u64>)> {
    let s = s.trim().trim_matches('"');
    match s.split_once('@') {
        Some((len, off)) => Some((len.trim().parse().ok()?, Some(off.trim().parse().ok()?))),
        None => Some((s.parse().ok()?, None)),
    }
}

fn parse_iv(s: &str) -> Option<[u8; 16]> {
    let hex = s.trim().trim_start_matches("0x").trim_start_matches("0X");
    if hex.len() != 32 || !hex.is_ascii() {
        return None;
    }
    let mut out = [0u8; 16];
    for i in 0..16 {
        out[i] = u8::from_str_radix(&hex[i * 2..i * 2 + 2], 16).ok()?;
    }
    Some(out)
}

/// A real stream has a few thousand parts; a list far beyond this is an
/// attack on memory and disk, not a video.
pub const MAX_PARTS: usize = 200_000;
pub const MAX_PLAYLIST_BYTES: usize = 32 << 20;

impl MediaPlaylist {
    /// How long the whole stream plays (seconds).
    pub fn duration(&self) -> f64 {
        self.parts.iter().map(|p| p.duration).sum()
    }

    /// The parts that play between `start` and `end` (seconds): their
    /// numbers, and when the first of them starts.
    pub fn parts_between(&self, start: f64, end: f64) -> (Vec<usize>, f64) {
        let mut at = 0.0;
        let mut chosen = Vec::new();
        let mut first_at = None;
        for (i, p) in self.parts.iter().enumerate() {
            let (a, b) = (at, at + p.duration);
            at = b;
            if b > start && a < end {
                first_at.get_or_insert(a);
                chosen.push(i);
            }
        }
        (chosen, first_at.unwrap_or(0.0))
    }
}

pub fn parse_media(base: &str, text: &str) -> anyhow::Result<MediaPlaylist> {
    if text.len() > MAX_PLAYLIST_BYTES {
        bail!("the stream's list is too big");
    }
    let mut pl = MediaPlaylist::default();
    let mut seq: u64 = 0;
    let mut key: Option<Key> = None;
    // #EXT-X-BYTERANGE for the next part, and where the last range of each
    // address ended (a range without "@offset" goes on from there)
    let mut next_range: Option<(u64, Option<u64>)> = None;
    let mut range_end: HashMap<String, u64> = HashMap::new();
    let mut next_duration = 0.0f64;
    for line in strip_bom(text).lines().map(str::trim) {
        if line.is_empty() {
            continue;
        }
        if let Some(v) = line.strip_prefix("#EXT-X-MEDIA-SEQUENCE:") {
            seq = v.trim().parse().unwrap_or(0);
        } else if let Some(v) = line.strip_prefix("#EXT-X-PLAYLIST-TYPE:") {
            if v.trim().eq_ignore_ascii_case("VOD") {
                pl.ended = true;
            }
        } else if let Some(attrs) = line.strip_prefix("#EXT-X-KEY:") {
            let a = parse_attrs(attrs);
            let method = a.get("METHOD").map(|s| s.to_ascii_uppercase()).unwrap_or_default();
            key = match method.as_str() {
                "NONE" | "" => None,
                "AES-128" => {
                    let uri = a.get("URI").ok_or_else(|| anyhow!("AES-128 key without URI"))?;
                    let resolved = if uri.trim_start().to_ascii_lowercase().starts_with("data:") {
                        uri.trim().to_string()
                    } else {
                        resolve(base, uri)?
                    };
                    Some(Key {
                        uri: resolved,
                        iv: a.get("IV").and_then(|v| parse_iv(v)),
                    })
                }
                other => bail!("this stream is DRM protected ({other}) and cannot be downloaded"),
            };
        } else if let Some(attrs) = line.strip_prefix("#EXT-X-MAP:") {
            let a = parse_attrs(attrs);
            if let Some(uri) = a.get("URI") {
                pl.init_url = Some(resolve(base, uri)?);
                pl.init_range = a.get("BYTERANGE").and_then(|r| parse_byterange(r)).map(|(len, off)| (off.unwrap_or(0), len));
            }
        } else if let Some(v) = line.strip_prefix("#EXTINF:") {
            let n = v.split(',').next().unwrap_or("").trim();
            next_duration = n.parse::<f64>().ok().filter(|d| d.is_finite() && *d >= 0.0 && *d < 86_400.0).unwrap_or(0.0);
        } else if let Some(v) = line.strip_prefix("#EXT-X-BYTERANGE:") {
            next_range = Some(parse_byterange(v).ok_or_else(|| anyhow!("the stream's list has a broken byte range"))?);
        } else if line.starts_with("#EXT-X-ENDLIST") {
            pl.ended = true;
        } else if !line.starts_with('#') {
            if pl.parts.len() >= MAX_PARTS {
                bail!("the stream has too many parts");
            }
            let url = resolve(base, line)?;
            let range = next_range.take().map(|(len, off)| {
                let start = off.unwrap_or_else(|| range_end.get(&url).copied().unwrap_or(0));
                range_end.insert(url.clone(), start + len);
                (start, len)
            });
            pl.parts.push(Part {
                url,
                sequence: seq,
                key: key.clone(),
                range,
                duration: std::mem::take(&mut next_duration),
            });
            seq = seq.wrapping_add(1);
        }
    }
    Ok(pl)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_parts_of_a_clip() {
        let t = "#EXTM3U\n#EXTINF:4.0,\na.ts\n#EXTINF:4.0,\nb.ts\n#EXTINF:4.0,\nc.ts\n#EXTINF:4.0,\nd.ts\n#EXT-X-ENDLIST\n";
        let pl = parse_media("https://x.test/v/list.m3u8", t).unwrap();
        assert_eq!(pl.duration(), 16.0);
        assert_eq!(pl.parts_between(5.0, 9.0), (vec![1, 2], 4.0));
        assert_eq!(pl.parts_between(0.0, 4.0), (vec![0], 0.0));
        assert_eq!(pl.parts_between(15.0, 30.0), (vec![3], 12.0));
    }

    #[test]
    fn oversized_lists_are_refused() {
        let mut huge = String::from("#EXTM3U\n");
        for i in 0..=MAX_PARTS {
            huge.push_str(&format!("p{i}.ts\n"));
        }
        assert!(parse_media("https://x.example/a/list.m3u8", &huge).is_err());
        assert!(parse_media("https://x.example/a/list.m3u8", &"#".repeat(MAX_PLAYLIST_BYTES + 1)).is_err());
        assert!(parse_media("https://x.example/a/list.m3u8", "#EXTM3U\np1.ts\n").is_ok());
    }

    #[test]
    fn byte_ranges() {
        let t = "#EXTM3U\n#EXT-X-MAP:URI=\"all.mp4\",BYTERANGE=\"720@0\"\n#EXTINF:6,\n#EXT-X-BYTERANGE:1000@720\nall.mp4\n#EXTINF:6,\n#EXT-X-BYTERANGE:500\nall.mp4\n#EXTINF:6,\nother.ts\n#EXT-X-ENDLIST\n";
        let p = parse_media("https://cdn.x/v/list.m3u8", t).unwrap();
        assert_eq!(p.init_url.as_deref(), Some("https://cdn.x/v/all.mp4"));
        assert_eq!(p.init_range, Some((0, 720)));
        assert_eq!(p.parts[0].range, Some((720, 1000)));
        assert_eq!(p.parts[1].range, Some((1720, 500)));
        assert_eq!(p.parts[2].range, None);
    }

    #[test]
    fn attrs_with_quotes() {
        let a = parse_attrs("METHOD=AES-128,URI=\"https://k/key?a=1,2\",IV=0x00000000000000000000000000000001");
        assert_eq!(a["METHOD"], "AES-128");
        assert_eq!(a["URI"], "https://k/key?a=1,2");
        assert_eq!(parse_iv(&a["IV"]).unwrap()[15], 1);
    }

    #[test]
    fn master_picks_highest_bandwidth() {
        let m = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\nlow/index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080\nhigh/index.m3u8\n";
        let u = best_variant("https://cdn.x/v/master.m3u8", m).unwrap().unwrap();
        assert_eq!(u, "https://cdn.x/v/high/index.m3u8");
    }

    #[test]
    fn media_playlist() {
        let m = "#EXTM3U\n#EXT-X-MEDIA-SEQUENCE:7\n#EXT-X-KEY:METHOD=AES-128,URI=\"key.bin\"\n#EXTINF:4,\na.ts\n#EXTINF:4,\nb.ts\n#EXT-X-ENDLIST\n";
        let p = parse_media("https://cdn.x/v/index.m3u8", m).unwrap();
        assert!(p.ended);
        assert_eq!(p.parts.len(), 2);
        assert_eq!(p.parts[1].url, "https://cdn.x/v/b.ts");
        assert_eq!(p.parts[1].sequence, 8);
        assert_eq!(p.parts[0].key.as_ref().unwrap().uri, "https://cdn.x/v/key.bin");
    }

    #[test]
    fn drm_is_refused() {
        let m = "#EXTM3U\n#EXT-X-KEY:METHOD=SAMPLE-AES,URI=\"skd://x\"\na.ts\n#EXT-X-ENDLIST\n";
        assert!(parse_media("https://cdn.x/index.m3u8", m).is_err());
    }

    #[test]
    fn master_picks_separate_audio_and_bom_vod() {
        let m = "\u{feff}#EXTM3U\n\
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"Arabic\",DEFAULT=YES,URI=\"audio/ar.m3u8\"\n\
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"English\",URI=\"audio/en.m3u8\"\n\
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,AUDIO=\"aud\"\nlow.m3u8\n\
            #EXT-X-STREAM-INF:BANDWIDTH=4800000,AUDIO=\"aud\"\nhigh.m3u8\n";
        assert!(is_m3u8_text(m));
        let pick = best_master("https://cdn.x/v/master.m3u8", m).unwrap().unwrap();
        assert_eq!(pick.video_url, "https://cdn.x/v/high.m3u8");
        assert_eq!(pick.audio_url.as_deref(), Some("https://cdn.x/v/audio/ar.m3u8"));

        // VOD without explicit #EXT-X-ENDLIST is still treated as ended
        let vod = "\u{feff}#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:5.0,\nseg0.ts\n";
        let pl = parse_media("https://cdn.x/v/high.m3u8", vod).unwrap();
        assert!(pl.ended);
        assert_eq!(pl.parts.len(), 1);
    }
}
