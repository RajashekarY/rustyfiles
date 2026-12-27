//! Reading a picture to write it anew: with the system's decoder where there is one to ask (it reads HEIC, brings wide colours
//! to sRGB, uses the processor's best instructions, and can read a huge picture small), else with the `image` crate.

use std::fs::File;
use std::io::BufReader;
use std::path::Path;

use anyhow::{Context, ensure};
use image::codecs::{gif::GifDecoder, webp::WebPDecoder};
use image::{AnimationDecoder, DynamicImage, ImageDecoder, ImageReader, RgbaImage};
use rf_convert::{Frame, PictureFormat};

#[cfg(target_os = "android")]
mod android;

/// The most a decoded picture may take. Android ends an app that takes much more.
const MAX_BYTES: u64 = 512 << 20;

/// A picture as it is to be seen (turned as its notes say): RGBA, 8 bits each, not premultiplied.
#[derive(Debug)]
pub struct Decoded {
    pub width: u32,
    pub height: u32,
    pub rgba: Vec<u8>,
}

impl Decoded {
    /// Made smaller where its longest side is above `max`.
    pub fn within(self, max: Option<u32>) -> anyhow::Result<Self> {
        let Some(max) = max.filter(|m| *m < self.width.max(self.height)) else { return Ok(self) };
        let whole = RgbaImage::from_raw(self.width, self.height, self.rgba).context("the picture's data does not fit its size")?;
        Ok(DynamicImage::from(whole).resize(max, max, image::imageops::FilterType::CatmullRom).into_rgba8().into())
    }
}

impl From<RgbaImage> for Decoded {
    fn from(image: RgbaImage) -> Self {
        Decoded { width: image.width(), height: image.height(), rgba: image.into_raw() }
    }
}

/// Can a file with this extension (lower case, no dot) be read?
pub fn reads(ext: &str) -> bool {
    use PictureFormat::*;
    match ext {
        "heic" | "heif" | "avif" => system_reads(),
        _ => matches!(PictureFormat::of_ext(ext), Some(Jpeg | Png | Webp | Gif | Bmp | Tiff | Ico | Qoi)),
    }
}

#[cfg(target_os = "android")]
fn system_reads() -> bool {
    android::is_there()
}

#[cfg(not(target_os = "android"))]
fn system_reads() -> bool {
    false
}

/// How many pixels the picture has, by its first bytes; `None` when they do not say.
pub fn pixels(path: &Path) -> Option<u64> {
    #[cfg(target_os = "android")]
    if let Some((w, h)) = android::size(path) {
        return Some(u64::from(w) * u64::from(h));
    }
    let (w, h) = ImageReader::open(path).ok()?.with_guessed_format().ok()?.into_dimensions().ok()?;
    Some(u64::from(w) * u64::from(h))
}

/// The picture at `path`. Where only `max` pixels are wanted on the longest side it may come smaller than it is, never below that.
pub fn picture(path: &Path, max: Option<u32>) -> anyhow::Result<Decoded> {
    #[cfg(target_os = "android")]
    if let Some(decoded) = android::picture(path, max)? {
        return Ok(decoded);
    }
    let _ = max;
    // (by what is in the file: a name can lie)
    let mut reader = ImageReader::open(path)?.with_guessed_format()?;
    let mut limits = image::Limits::default();
    limits.max_alloc = Some(MAX_BYTES);
    reader.limits(limits);
    let mut decoder = reader.into_decoder()?;
    let (w, h) = decoder.dimensions();
    fits(w, h)?;
    let turn = decoder.orientation()?;
    let mut image = DynamicImage::from_decoder(decoder)?;
    image.apply_orientation(turn);
    Ok(image.into_rgba8().into())
}

fn fits(w: u32, h: u32) -> anyhow::Result<usize> {
    let bytes = u64::from(w) * u64::from(h) * 4;
    ensure!(bytes <= MAX_BYTES, "the picture is too large ({w} × {h})");
    Ok(bytes as usize)
}

/// The frames of a moving GIF or WebP; none for every other picture.
pub fn animation(path: &Path) -> anyhow::Result<Vec<Frame>> {
    let open = || File::open(path).map(BufReader::new);
    let frames = match image::ImageFormat::from_path(path) {
        Ok(image::ImageFormat::Gif) => GifDecoder::new(open()?)?.into_frames(),
        Ok(image::ImageFormat::WebP) => {
            let decoder = WebPDecoder::new(open()?)?;
            if !decoder.has_animation() {
                return Ok(Vec::new());
            }
            decoder.into_frames()
        }
        _ => return Ok(Vec::new()),
    };
    let mut bytes = 0;
    frames
        .map(|frame| {
            let frame = frame?;
            let (numer, denom) = frame.delay().numer_denom_ms();
            let Decoded { width, height, rgba } = frame.into_buffer().into();
            bytes += rgba.len() as u64;
            // (the encoder holds them all once more)
            ensure!(bytes <= MAX_BYTES / 2, "the animation is too long");
            Ok(Frame { width, height, rgba, delay_ms: numer / denom.max(1) })
        })
        .collect()
}
