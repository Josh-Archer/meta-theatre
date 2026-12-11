//! Stereoscopic format, eye-order, and projection detection.
//!
//! Shared Rust core extracted from `Stereo3D.kt`, aligned with `questkit`'s
//! `xr-video::format` and `quest-jellyfin-3d`'s `quest-jellyfin-player::format`.
//!
//! Precedence, applied independently of projection: an MV-HEVC stream/filename
//! label wins, then Jellyfin's `Video3DFormat`, then filename packing tags,
//! then mono/flat. Detection never opens the file and does not imply the
//! decoder can play the result.

/// Encoded stereo format, including the packing resolution of each eye.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum StereoFormat {
    #[default]
    Mono = 0,
    HalfSideBySide = 1,
    FullSideBySide = 2,
    HalfOverUnder = 3,
    FullOverUnder = 4,
    Mvc = 5,
    MvHevc = 6,
    /// A `3D` tag alone cannot establish packing or codec.
    Unspecified3d = 7,
}

/// Which half of a packed frame holds the left eye.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum EyeOrder {
    #[default]
    LeftRight = 0,
    RightLeft = 1,
    TopBottom = 2,
    BottomTop = 3,
}

/// Image projection, independent of stereo packing.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum StereoProjection {
    #[default]
    Flat = 0,
    Equirect180 = 1,
    Equirect360 = 2,
    Fisheye = 3,
}

/// Provenance of the detected stereo format.
#[repr(u8)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum DetectionSource {
    Jellyfin = 0,
    Filename = 1,
    Container = 2,
    #[default]
    Default = 3,
}

/// Packing, eye order, projection, and detection source for one media item.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct DetectedStereo {
    pub format: StereoFormat,
    pub eye_order: EyeOrder,
    pub projection: StereoProjection,
    pub source: DetectionSource,
}

impl DetectedStereo {
    pub const MONO: Self = Self {
        format: StereoFormat::Mono,
        eye_order: EyeOrder::LeftRight,
        projection: StereoProjection::Flat,
        source: DetectionSource::Default,
    };

    pub const fn is_stereo(self) -> bool {
        !matches!(self.format, StereoFormat::Mono)
    }

    pub const fn label(self) -> &'static str {
        match self.format {
            StereoFormat::Mono => "",
            StereoFormat::HalfSideBySide => "3D HSBS",
            StereoFormat::FullSideBySide => "3D FSBS",
            StereoFormat::HalfOverUnder => "3D HOU",
            StereoFormat::FullOverUnder => "3D FOU",
            StereoFormat::Mvc => "3D MVC",
            StereoFormat::MvHevc => "3D MV-HEVC",
            StereoFormat::Unspecified3d => "3D",
        }
    }

    /// Pack all four enum ordinals into a single 32-bit integer for zero-allocation FFI.
    ///
    /// Layout (little-endian bit fields):
    /// - bits  0..=7:  `format`
    /// - bits  8..=15: `eye_order`
    /// - bits 16..=23: `projection`
    /// - bits 24..=31: `source`
    pub const fn pack_i32(self) -> i32 {
        (self.format as i32)
            | ((self.eye_order as i32) << 8)
            | ((self.projection as i32) << 16)
            | ((self.source as i32) << 24)
    }
}

/// Map every Jellyfin `Video3DFormat` spelling; unknown or missing values return `None`.
pub fn jellyfin_stereo_format(value: Option<&str>) -> Option<StereoFormat> {
    let normalized = value?.trim().to_ascii_lowercase();
    match normalized.as_str() {
        "halfsidebyside" => Some(StereoFormat::HalfSideBySide),
        "fullsidebyside" => Some(StereoFormat::FullSideBySide),
        "fulloverunder" | "fulltopandbottom" => Some(StereoFormat::FullOverUnder),
        "halfoverunder" | "halftopandbottom" => Some(StereoFormat::HalfOverUnder),
        "mvc" => Some(StereoFormat::Mvc),
        _ => None,
    }
}

/// Detect packing, eye order, and projection for one item.
///
/// `stream_labels` are the codec/profile strings of the item's video streams,
/// used only for the MV-HEVC check (an ordinary `hevc` label never matches).
pub fn detect_stereo<S: AsRef<str>>(
    video_3d_format: Option<&str>,
    path: Option<&str>,
    stream_labels: &[S],
) -> DetectedStereo {
    let filename = filename_hints(path);
    let explicit_multiview = stream_labels
        .iter()
        .any(|label| is_mv_hevc_label(label.as_ref()));
    let filename_multiview = path.is_some_and(is_mv_hevc_filename);

    let (format, source) = if explicit_multiview {
        (StereoFormat::MvHevc, DetectionSource::Container)
    } else if filename_multiview {
        (StereoFormat::MvHevc, DetectionSource::Filename)
    } else if let Some(from_jellyfin) = jellyfin_stereo_format(video_3d_format) {
        (from_jellyfin, DetectionSource::Jellyfin)
    } else if let Some(from_filename) = filename.stereo {
        (from_filename, DetectionSource::Filename)
    } else {
        (StereoFormat::Mono, DetectionSource::Default)
    };

    let from_name = path.and_then(eye_order_from_filename);
    let eye_order = match format {
        StereoFormat::HalfOverUnder | StereoFormat::FullOverUnder => {
            if from_name == Some(EyeOrder::BottomTop) {
                EyeOrder::BottomTop
            } else {
                EyeOrder::TopBottom
            }
        }
        StereoFormat::HalfSideBySide | StereoFormat::FullSideBySide => {
            if from_name == Some(EyeOrder::RightLeft) {
                EyeOrder::RightLeft
            } else {
                EyeOrder::LeftRight
            }
        }
        _ => EyeOrder::LeftRight,
    };

    DetectedStereo {
        format,
        eye_order,
        projection: filename.projection.unwrap_or(StereoProjection::Flat),
        source,
    }
}

#[derive(Debug, Default)]
struct FilenameHints {
    stereo: Option<StereoFormat>,
    projection: Option<StereoProjection>,
}

fn filename_stem(path: &str) -> &str {
    let basename = path.rsplit(['/', '\\']).next().unwrap_or(path);
    basename.rsplit_once('.').map_or(basename, |(stem, _)| stem)
}

fn filename_hints(path: Option<&str>) -> FilenameHints {
    let Some(path) = path else {
        return FilenameHints::default();
    };
    let lower = filename_stem(path).to_ascii_lowercase();
    let bytes = lower.as_bytes();

    let mut explicit: Option<StereoFormat> = None;
    let mut generic: Option<StereoFormat> = None;
    let mut is_3d = false;
    let mut projection: Option<StereoProjection> = None;
    let mut fisheye = false;
    // Previous token, so split spellings like `Full-SBS` / `Half.OU` resolve
    // to explicit packing instead of the generic (half) fallback.
    let mut prev: &str = "";

    let mut i = 0;
    while i < bytes.len() {
        if !bytes[i].is_ascii_alphanumeric() {
            i += 1;
            continue;
        }
        let start = i;
        while i < bytes.len() && bytes[i].is_ascii_alphanumeric() {
            i += 1;
        }
        let token = &lower[start..i];
        let underscore = start > 0 && bytes[start - 1] == b'_';

        if explicit.is_none() {
            explicit = match (prev, token) {
                (_, "hsbs" | "halfsbs") | ("half", "sbs") => Some(StereoFormat::HalfSideBySide),
                (_, "fsbs" | "fullsbs") | ("full", "sbs") => Some(StereoFormat::FullSideBySide),
                (_, "hou" | "htab" | "halfou" | "halftab") | ("half", "ou" | "tab") => {
                    Some(StereoFormat::HalfOverUnder)
                }
                (_, "fou" | "ftab" | "fullou" | "fulltab") | ("full", "ou" | "tab") => {
                    Some(StereoFormat::FullOverUnder)
                }
                (_, "mvc") => Some(StereoFormat::Mvc),
                (_, "mvhevc") => Some(StereoFormat::MvHevc),
                _ => None,
            };
        }
        if generic.is_none() {
            generic = match token {
                "sbs" => Some(StereoFormat::HalfSideBySide),
                "ou" | "tab" => Some(StereoFormat::HalfOverUnder),
                "lr" if underscore => Some(StereoFormat::HalfSideBySide),
                "tb" if underscore => Some(StereoFormat::HalfOverUnder),
                _ => None,
            };
        }
        if token == "3d" {
            is_3d = true;
        }
        if token == "fisheye" {
            fisheye = true;
        }
        if projection.is_none() {
            projection = match token {
                "180" => Some(StereoProjection::Equirect180),
                "360" => Some(StereoProjection::Equirect360),
                _ => None,
            };
        }
        prev = token;
    }

    let stereo = explicit.or(generic).or(if is_3d {
        Some(StereoFormat::Unspecified3d)
    } else {
        None
    });

    FilenameHints {
        stereo,
        projection: if fisheye {
            Some(StereoProjection::Fisheye)
        } else {
            projection
        },
    }
}

fn is_mv_hevc_label(value: &str) -> bool {
    let normalized: String = value
        .chars()
        .filter(|c| c.is_alphanumeric())
        .flat_map(char::to_lowercase)
        .collect();
    matches!(
        normalized.as_str(),
        "mvhevc" | "spatialmvhevc" | "multiviewhevc" | "multiviewmain" | "multiviewmain10"
    )
}

fn is_mv_hevc_filename(path: &str) -> bool {
    let stem = filename_stem(path);
    let tokens: Vec<&str> = stem
        .split(|c: char| !c.is_ascii_alphanumeric())
        .filter(|s| !s.is_empty())
        .collect();
    if tokens.iter().any(|token| is_mv_hevc_label(token)) {
        return true;
    }
    tokens
        .windows(2)
        .any(|pair| pair[0].eq_ignore_ascii_case("mv") && pair[1].eq_ignore_ascii_case("hevc"))
}

/// `RL`/`BT` (and `LR`/`TB`) as whole tokens of the basename.
fn eye_order_from_filename(path: &str) -> Option<EyeOrder> {
    let stem = filename_stem(path);
    stem.split(|c: char| !c.is_ascii_alphanumeric())
        .find_map(|token| match token.to_ascii_lowercase().as_str() {
            "rl" => Some(EyeOrder::RightLeft),
            "lr" => Some(EyeOrder::LeftRight),
            "bt" => Some(EyeOrder::BottomTop),
            "tb" => Some(EyeOrder::TopBottom),
            _ => None,
        })
}

#[cfg(test)]
mod tests {
    use super::*;

    const NO_STREAMS: &[&str] = &[];

    #[test]
    fn every_jellyfin_value_maps_and_unknown_values_do_not() {
        assert_eq!(
            jellyfin_stereo_format(Some("HalfSideBySide")),
            Some(StereoFormat::HalfSideBySide)
        );
        assert_eq!(
            jellyfin_stereo_format(Some("FullSideBySide")),
            Some(StereoFormat::FullSideBySide)
        );
        assert_eq!(
            jellyfin_stereo_format(Some("FullTopAndBottom")),
            Some(StereoFormat::FullOverUnder)
        );
        assert_eq!(
            jellyfin_stereo_format(Some("HalfTopAndBottom")),
            Some(StereoFormat::HalfOverUnder)
        );
        assert_eq!(
            jellyfin_stereo_format(Some("FullOverUnder")),
            Some(StereoFormat::FullOverUnder)
        );
        assert_eq!(
            jellyfin_stereo_format(Some("HalfOverUnder")),
            Some(StereoFormat::HalfOverUnder)
        );
        assert_eq!(jellyfin_stereo_format(Some("MVC")), Some(StereoFormat::Mvc));
        assert_eq!(
            jellyfin_stereo_format(Some(" halfSIDEbySIDE ")),
            Some(StereoFormat::HalfSideBySide)
        );
        assert_eq!(jellyfin_stereo_format(Some("")), None);
        assert_eq!(jellyfin_stereo_format(Some("FutureFormat")), None);
        assert_eq!(jellyfin_stereo_format(None), None);
    }

    #[test]
    fn jellyfin_metadata_wins_over_filename() {
        let detected = detect_stereo(
            Some("FullTopAndBottom"),
            Some("/m/Movie.SBS.mkv"),
            NO_STREAMS,
        );
        assert_eq!(detected.format, StereoFormat::FullOverUnder);
        assert_eq!(detected.eye_order, EyeOrder::TopBottom);
        assert_eq!(detected.source, DetectionSource::Jellyfin);
    }

    #[test]
    fn filename_packing_and_eye_order() {
        let sbs = detect_stereo(None, Some("/m/Movie_3D_SBS_RL.mkv"), NO_STREAMS);
        assert_eq!(sbs.format, StereoFormat::HalfSideBySide);
        assert_eq!(sbs.eye_order, EyeOrder::RightLeft);
        assert_eq!(sbs.source, DetectionSource::Filename);

        let ou = detect_stereo(
            Some("HalfTopAndBottom"),
            Some("/m/Movie_BT.mkv"),
            NO_STREAMS,
        );
        assert_eq!(ou.eye_order, EyeOrder::BottomTop);
    }

    #[test]
    fn mismatched_eye_order_falls_back_to_packing_default() {
        let detected = detect_stereo(Some("HalfSideBySide"), Some("/m/Movie_BT.mkv"), NO_STREAMS);
        assert_eq!(detected.eye_order, EyeOrder::LeftRight);
    }

    #[test]
    fn real_world_filename_patterns() {
        let cases = [
            (
                "Avatar.2009.3D.HSBS.1080p.BluRay.x264.mkv",
                StereoFormat::HalfSideBySide,
                StereoProjection::Flat,
            ),
            (
                "Gravity (2013) [3d-fSbS].mkv",
                StereoFormat::FullSideBySide,
                StereoProjection::Flat,
            ),
            (
                "Dredd.2012.3D.SBS.1080p.mkv",
                StereoFormat::HalfSideBySide,
                StereoProjection::Flat,
            ),
            (
                "Life of Pi (2012) 3D OU.mkv",
                StereoFormat::HalfOverUnder,
                StereoProjection::Flat,
            ),
            (
                "Hugo.2011.3D.TAB.mkv",
                StereoFormat::HalfOverUnder,
                StereoProjection::Flat,
            ),
            (
                "Movie.3D.FOU.mkv",
                StereoFormat::FullOverUnder,
                StereoProjection::Flat,
            ),
            (
                "Movie.HTAB.mkv",
                StereoFormat::HalfOverUnder,
                StereoProjection::Flat,
            ),
            (
                "Movie.FTAB.mkv",
                StereoFormat::FullOverUnder,
                StereoProjection::Flat,
            ),
            (
                "Movie.HOU.mkv",
                StereoFormat::HalfOverUnder,
                StereoProjection::Flat,
            ),
            (
                "Vacation_180_LR.mp4",
                StereoFormat::HalfSideBySide,
                StereoProjection::Equirect180,
            ),
            (
                "Space_360_tB.mp4",
                StereoFormat::HalfOverUnder,
                StereoProjection::Equirect360,
            ),
            (
                "Dive.180.FishEye.3D.mp4",
                StereoFormat::Unspecified3d,
                StereoProjection::Fisheye,
            ),
            (
                "Tour.360.mp4",
                StereoFormat::Mono,
                StereoProjection::Equirect360,
            ),
            ("Movie.MVC.mkv", StereoFormat::Mvc, StereoProjection::Flat),
            (
                "Movie.3d.mkv",
                StereoFormat::Unspecified3d,
                StereoProjection::Flat,
            ),
            (
                "Movie.1080p.x360.x264.mkv",
                StereoFormat::Mono,
                StereoProjection::Flat,
            ),
            (
                "SBSpecial.OUtlander.TABle.3Days.1800.360p.mkv",
                StereoFormat::Mono,
                StereoProjection::Flat,
            ),
            (
                "Movie.LR.TB.mkv",
                StereoFormat::Mono,
                StereoProjection::Flat,
            ),
            (
                "/media/3D/360/Normal.1080p.mkv",
                StereoFormat::Mono,
                StereoProjection::Flat,
            ),
            (
                r"C:\3D\HSBS\Normal.mkv",
                StereoFormat::Mono,
                StereoProjection::Flat,
            ),
            ("Movie.hsbs", StereoFormat::Mono, StereoProjection::Flat),
            (
                "旅行—_lR_180.mp4",
                StereoFormat::HalfSideBySide,
                StereoProjection::Equirect180,
            ),
            ("HSBS", StereoFormat::HalfSideBySide, StereoProjection::Flat),
            ("", StereoFormat::Mono, StereoProjection::Flat),
        ];

        for (name, stereo, projection) in cases {
            let detected = detect_stereo(None, Some(name), NO_STREAMS);
            assert_eq!(detected.format, stereo, "{name} stereo");
            assert_eq!(detected.projection, projection, "{name} projection");
        }
    }

    #[test]
    fn multiview_is_never_mistaken_for_ordinary_hevc_or_sbs() {
        for label in ["MV-HEVC", "SpatialMvHevc", "Multiview Main 10"] {
            let detected = detect_stereo(Some("HalfSideBySide"), Some("/m/video.mkv"), &[label]);
            assert_eq!(detected.format, StereoFormat::MvHevc, "{label}");
            assert_eq!(detected.source, DetectionSource::Container, "{label}");
        }
        let from_file = detect_stereo(None, Some("/m/video.MV-HEVC.mkv"), NO_STREAMS);
        assert_eq!(from_file.format, StereoFormat::MvHevc);
        assert_eq!(from_file.source, DetectionSource::Filename);

        let regular = detect_stereo(None, Some("/m/video.hevc.mkv"), &["hevc Main 10"]);
        assert_eq!(regular.format, StereoFormat::Mono);
        assert_eq!(regular.source, DetectionSource::Default);
    }

    #[test]
    fn plain_movie_is_mono_flat() {
        let detected = detect_stereo(None, Some("/m/Movie (2020) 1080p.mkv"), NO_STREAMS);
        assert_eq!(detected, DetectedStereo::MONO);
        assert!(!detected.is_stereo());
        assert_eq!(detected.label(), "");
    }

    #[test]
    fn specificity_and_conflicts_are_deterministic() {
        for name in ["Movie.3D.SBS.FSBS.mkv", "Movie.FSBS.SBS.3D.mkv"] {
            assert_eq!(
                detect_stereo(None, Some(name), NO_STREAMS).format,
                StereoFormat::FullSideBySide
            );
        }
        assert_eq!(
            detect_stereo(None, Some("Movie.FOU.HSBS.mkv"), NO_STREAMS).format,
            StereoFormat::FullOverUnder
        );
        assert_eq!(
            detect_stereo(None, Some("Movie.HSBS.FOU.mkv"), NO_STREAMS).format,
            StereoFormat::HalfSideBySide
        );
        for name in ["Movie.180.fisheye.mp4", "Movie.fisheye.180.mp4"] {
            assert_eq!(
                detect_stereo(None, Some(name), NO_STREAMS).projection,
                StereoProjection::Fisheye
            );
        }
    }

    #[test]
    fn split_full_and_half_packing_tags_are_explicit() {
        let cases = [
            (
                "Avatar.2009.3D.Full-SBS.1080p.mkv",
                StereoFormat::FullSideBySide,
            ),
            ("Avatar.2009.3D.Full.SBS.mkv", StereoFormat::FullSideBySide),
            ("Avatar 2009 3D Full SBS.mkv", StereoFormat::FullSideBySide),
            ("Avatar_3D_Full_SBS.mkv", StereoFormat::FullSideBySide),
            ("Avatar.3D.FullSBS.mkv", StereoFormat::FullSideBySide),
            ("Avatar.3D.Half-SBS.mkv", StereoFormat::HalfSideBySide),
            ("Avatar.3D.HalfSBS.mkv", StereoFormat::HalfSideBySide),
            ("Avatar.3D.Full-OU.mkv", StereoFormat::FullOverUnder),
            ("Avatar.3D.Full.TAB.mkv", StereoFormat::FullOverUnder),
            ("Avatar.3D.FullOU.mkv", StereoFormat::FullOverUnder),
            ("Avatar.3D.FullTAB.mkv", StereoFormat::FullOverUnder),
            ("Avatar 3D Half-OU.mkv", StereoFormat::HalfOverUnder),
            ("Avatar.3D.HalfTAB.mkv", StereoFormat::HalfOverUnder),
        ];
        for (name, expected) in cases {
            let detected = detect_stereo(None, Some(name), NO_STREAMS);
            assert_eq!(detected.format, expected, "{name}");
            assert_eq!(detected.source, DetectionSource::Filename, "{name}");
        }
    }

    #[test]
    fn full_or_half_must_directly_precede_the_packing_tag() {
        // `Full` belongs to `Full HD` here, not to the packing tag.
        assert_eq!(
            detect_stereo(None, Some("Movie.Full.HD.SBS.mkv"), NO_STREAMS).format,
            StereoFormat::HalfSideBySide
        );
        assert_eq!(
            detect_stereo(None, Some("Movie.SBS.Full.mkv"), NO_STREAMS).format,
            StereoFormat::HalfSideBySide
        );
        // A word that merely starts with `full` is not a packing prefix.
        assert_eq!(
            detect_stereo(None, Some("Fullmetal.3D.mkv"), NO_STREAMS).format,
            StereoFormat::Unspecified3d
        );
    }

    #[test]
    fn split_tags_keep_eye_order_and_jellyfin_precedence() {
        let rl = detect_stereo(None, Some("/m/Movie.3D.Full-SBS.RL.mkv"), NO_STREAMS);
        assert_eq!(rl.format, StereoFormat::FullSideBySide);
        assert_eq!(rl.eye_order, EyeOrder::RightLeft);

        let bt = detect_stereo(None, Some("/m/Movie.3D.Full-OU.BT.mkv"), NO_STREAMS);
        assert_eq!(bt.format, StereoFormat::FullOverUnder);
        assert_eq!(bt.eye_order, EyeOrder::BottomTop);

        let jf = detect_stereo(
            Some("HalfSideBySide"),
            Some("/m/Movie.Full-SBS.mkv"),
            NO_STREAMS,
        );
        assert_eq!(jf.format, StereoFormat::HalfSideBySide);
        assert_eq!(jf.source, DetectionSource::Jellyfin);

        // First explicit tag still wins, split or packed.
        assert_eq!(
            detect_stereo(None, Some("Movie.Full-OU.HSBS.mkv"), NO_STREAMS).format,
            StereoFormat::FullOverUnder
        );
        assert_eq!(
            detect_stereo(None, Some("Movie.HSBS.Full-OU.mkv"), NO_STREAMS).format,
            StereoFormat::HalfSideBySide
        );
    }

    #[test]
    fn pack_i32_preserves_all_fields() {
        let detected = DetectedStereo {
            format: StereoFormat::MvHevc,
            eye_order: EyeOrder::BottomTop,
            projection: StereoProjection::Fisheye,
            source: DetectionSource::Container,
        };
        let packed = detected.pack_i32();
        assert_eq!(packed & 0xFF, StereoFormat::MvHevc as i32);
        assert_eq!((packed >> 8) & 0xFF, EyeOrder::BottomTop as i32);
        assert_eq!((packed >> 16) & 0xFF, StereoProjection::Fisheye as i32);
        assert_eq!((packed >> 24) & 0xFF, DetectionSource::Container as i32);
    }
}
