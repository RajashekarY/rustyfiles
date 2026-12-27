//! Turning files into another format. The formats, the encoders and the names of the results are the desktop's (`rf_convert`);
//! this is what a phone offers of them, and the order of the work. A result lies beside its source and replaces nothing.

use std::fs::File;
use std::io::BufWriter;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};
use std::sync::atomic::Ordering::Relaxed;
use std::sync::{Arc, Mutex};

use anyhow::Context;
use rayon::prelude::*;
use rf_convert::audio::{self, AudioReader, PcmSink};
use rf_convert::{
    AudioFormat, AudioOptions, DocFormat, Metadata, Picture, PictureFormat, PictureOptions, PicturePdf, TableFormat, TableOptions, TextFormat,
};

use crate::decode::{self, Decoded};
use crate::job::{Failure, Job, JobOutcome, State};

/// A format some files can be turned into.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Object)]
pub struct ConvertTarget(To);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum To {
    Picture(PictureFormat),
    /// All the pictures in one file, a page for each.
    PicturesPdf,
    Audio(AudioFormat),
    Table(TableFormat),
    Text(TextFormat),
    Document(DocFormat),
}

#[uniffi::export]
impl ConvertTarget {
    pub fn label(&self) -> String {
        match self.0 {
            To::Picture(f) => f.label(),
            To::PicturesPdf => "PDF",
            To::Audio(f) => f.label(),
            To::Table(f) => f.label(),
            To::Text(f) => f.label(),
            To::Document(f) => f.label(),
        }
        .into()
    }

    /// Does `ConvertOptions::quality` change anything?
    pub fn has_quality(&self) -> bool {
        match self.0 {
            To::Picture(f) => f.lossy(),
            To::PicturesPdf => true,
            To::Audio(f) => f.lossy(),
            _ => false,
        }
    }

    /// Does `ConvertOptions::max_side`?
    pub fn has_size(&self) -> bool {
        matches!(self.0, To::Picture(_) | To::PicturesPdf)
    }

    /// Can the result hold what is written in the source about it (`ConvertOptions::keep_details`)?
    pub fn has_details(&self) -> bool {
        matches!(self.0, To::Picture(PictureFormat::Jpeg | PictureFormat::Png | PictureFormat::Webp) | To::Audio(_))
    }
}

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum Quality {
    High,
    Medium,
    Small,
}

#[derive(Debug, Clone, Copy, uniffi::Record)]
pub struct ConvertOptions {
    pub quality: Quality,
    /// The longest side of a picture; a smaller one stays as it is.
    pub max_side: Option<u32>,
    /// The camera's notes in a picture (the day, the place), the title and the artist of a song.
    pub keep_details: bool,
}

impl ConvertOptions {
    fn picture(self) -> PictureOptions {
        let quality = match self.quality {
            Quality::High => 90,
            Quality::Medium => 78,
            Quality::Small => 60,
        };
        let metadata = if self.keep_details { Metadata::Keep } else { Metadata::Remove };
        PictureOptions { quality, max_side: self.max_side, metadata, ..Default::default() }
    }

    fn audio(self) -> AudioOptions {
        let bitrate_kbps = match self.quality {
            Quality::High => 320,
            Quality::Medium => 192,
            Quality::Small => 128,
        };
        AudioOptions { bitrate_kbps, keep_tags: self.keep_details, ..Default::default() }
    }
}

/// What all of `paths` can be turned into, the most asked for first. Nothing when one of them cannot be read here.
#[uniffi::export]
pub fn convert_targets(paths: Vec<String>) -> Vec<Arc<ConvertTarget>> {
    let exts: Vec<String> = paths.iter().map(|p| rf_convert::ext_of(Path::new(p))).collect();
    let exts = || exts.iter().map(String::as_str);
    let mut to = Vec::new();
    if exts().all(decode::reads) {
        let own = rf_convert::picture_own_format(exts());
        // (a format they are already in still makes them smaller, if it can; the ones left out are nothing a phone shows)
        let offered = [PictureFormat::Jpeg, PictureFormat::Png, PictureFormat::Webp, PictureFormat::Avif, PictureFormat::Gif];
        to.extend(offered.into_iter().filter(|f| Some(*f) != own || f.lossy()).map(To::Picture));
        to.push(To::PicturesPdf);
    }
    if exts().all(rf_convert::is_audio) {
        let own = rf_convert::audio_own_format(exts());
        // (there is no AAC encoder in Rust)
        to.extend([AudioFormat::Mp3, AudioFormat::Flac, AudioFormat::Wav].into_iter().filter(|f| Some(*f) != own || f.lossy()).map(To::Audio));
    }
    to.extend(rf_convert::document_targets(exts()).into_iter().map(To::Document));
    to.extend(rf_convert::text_targets(exts()).into_iter().map(To::Text));
    to.extend(rf_convert::table_targets(exts()).into_iter().map(To::Table));
    if paths.is_empty() { Vec::new() } else { to.into_iter().map(|t| Arc::new(ConvertTarget(t))).collect() }
}

/// Turns each of `paths` into `target`, or all of them into one (pictures into a PDF).
#[uniffi::export]
pub fn start_convert(paths: Vec<String>, target: Arc<ConvertTarget>, options: ConvertOptions) -> Arc<Job> {
    let sources = crate::ops::paths(paths);
    let to = target.0;
    Job::start(move |s| {
        s.total.store(sources.iter().map(|p| size_of(p)).sum(), Relaxed);
        match to {
            To::PicturesPdf => one_pdf(sources, options, s),
            _ => each(&sources, to, options, s),
        }
    })
}

fn size_of(path: &Path) -> u64 {
    path.metadata().map_or(0, |m| m.len())
}

/// What came of the files so far.
#[derive(Default)]
struct Results {
    made: Vec<PathBuf>,
    failures: Vec<Failure>,
    notes: Vec<String>,
}

impl Results {
    fn outcome(self, state: &State) -> JobOutcome {
        if state.is_cancelled() {
            return JobOutcome::Cancelled;
        }
        let made = self.made.iter().map(|p| p.display().to_string()).collect();
        JobOutcome::Finished { made, failures: self.failures, notes: self.notes }
    }
}

fn each(sources: &[PathBuf], to: To, options: ConvertOptions, state: &State) -> JobOutcome {
    let results = Mutex::new(Results::default());
    let work = || {
        sources.par_iter().for_each(|source| {
            if state.is_cancelled() {
                return;
            }
            state.working_on(&source.display().to_string());
            let mut counted = 0;
            let converted = guarded(|| convert(source, to, options, state, &mut counted));
            state.done.fetch_add(size_of(source).saturating_sub(counted), Relaxed);
            let mut r = results.lock().unwrap();
            match converted {
                Ok(c) => {
                    r.made.extend(c.files);
                    for note in c.notes {
                        if !r.notes.contains(&note) {
                            r.notes.push(note);
                        }
                    }
                }
                Err(e) => r.failures.push(Failure::new(source, format!("{e:#}"))),
            }
        });
    };
    match rayon::ThreadPoolBuilder::new().num_threads(at_once(sources, to)).stack_size(crate::DEEP).build() {
        Ok(pool) => pool.install(work),
        Err(e) => return crate::job::failed(Path::new(""), e),
    }
    results.into_inner().unwrap().outcome(state)
}

/// How many files are worked on side by side. A picture is in the memory as a whole, 48 MB for 12 megapixels and as much again
/// while it is written, and Android ends an app that takes too much: only the usual sizes go together.
fn at_once(sources: &[PathBuf], to: To) -> usize {
    const USUAL: u64 = 17_000_000;
    let cores = std::thread::available_parallelism().map_or(1, |n| n.get());
    match to {
        // (its encoder has threads of its own)
        To::Picture(PictureFormat::Avif) => 1,
        To::Picture(_) if sources.iter().any(|p| decode::pixels(p).is_none_or(|n| n > USUAL)) => 1,
        To::Picture(_) => cores.clamp(1, 4),
        _ => (cores / 2).clamp(1, 4),
    }
}

/// A damaged file must not take the others with it: a panic in a decoder is this file's failure.
fn guarded<T>(work: impl FnOnce() -> anyhow::Result<T>) -> anyhow::Result<T> {
    catch_unwind(AssertUnwindSafe(work)).unwrap_or_else(|_| Err(anyhow::anyhow!("the file is damaged")))
}

/// `counted`: how much of the source was added to the progress on the way.
fn convert(source: &Path, to: To, options: ConvertOptions, state: &State, counted: &mut u64) -> anyhow::Result<rf_convert::Converted> {
    let files = match to {
        To::Picture(f) => vec![picture(source, f, &options.picture())?],
        To::Audio(f) => sound(source, f, &options.audio(), state, counted)?.into_iter().collect(),
        To::Table(f) => rf_convert::convert_table_file(source, f, &TableOptions::default())?,
        To::Text(f) => vec![rf_convert::convert_text_file(source, f)?],
        To::Document(f) => return rf_convert::convert_document_file(source, f),
        To::PicturesPdf => unreachable!("one file of all"),
    };
    Ok(rf_convert::Converted { files, notes: Vec::new() })
}

fn picture(source: &Path, format: PictureFormat, options: &PictureOptions) -> anyhow::Result<PathBuf> {
    let frames = if rf_convert::holds_animation(format) { decode::animation(source)? } else { Vec::new() };
    let bytes = if frames.len() > 1 {
        rf_convert::encode_animation(&frames, format, options)?
    } else {
        let Decoded { width, height, rgba } = decode::picture(source, options.max_side)?;
        let exif = rf_convert::read_exif(source).and_then(|raw| rf_convert::prepare_exif(&raw, options.metadata));
        rf_convert::encode_picture_with(Picture { width, height, rgba: &rgba }, format, options, exif.as_deref())?
    };
    let dir = source.parent().context("no folder")?;
    let made = rf_convert::write_new(dir, &rf_convert::target_name(source, format.ext()), &bytes)?;
    // the gallery orders a picture without a date in its notes by the file's: it stays beside the one it was made from
    if let Ok(time) = source.metadata().and_then(|m| m.modified()) {
        File::options().write(true).open(&made).and_then(|f| f.set_modified(time)).ok();
    }
    Ok(made)
}

fn one_pdf(mut sources: Vec<PathBuf>, options: ConvertOptions, state: &State) -> JobOutcome {
    let name = |p: &Path| p.file_name().unwrap_or_default().to_string_lossy().into_owned();
    sources.sort_by(|a, b| rf_convert::natural_cmp(&name(a), &name(b)));
    let options = options.picture();
    let mut results = Results::default();
    let mut pdf = PicturePdf::new();
    for source in &sources {
        if state.is_cancelled() {
            return JobOutcome::Cancelled;
        }
        state.working_on(&source.display().to_string());
        let page = guarded(|| {
            let d = decode::picture(source, options.max_side)?.within(options.max_side)?;
            pdf.add(&d.rgba, d.width, d.height, false, options.quality)
        });
        if let Err(e) = page {
            results.failures.push(Failure::new(source, format!("{e:#}")));
        }
        state.done.fetch_add(size_of(source), Relaxed);
    }
    if let Some(first) = sources.first().filter(|_| !pdf.is_empty()) {
        let title = first.file_stem().unwrap_or_default().to_string_lossy().into_owned();
        let dir = first.parent().unwrap_or(Path::new("/"));
        match rf_convert::write_new(dir, &format!("{title}.pdf"), &pdf.finish(&title)) {
            Ok(path) => results.made.push(path),
            Err(e) => results.failures.push(Failure::new(first, e)),
        }
    }
    results.outcome(state)
}

/// `None` when it was cancelled.
fn sound(source: &Path, format: AudioFormat, options: &AudioOptions, state: &State, counted: &mut u64) -> anyhow::Result<Option<PathBuf>> {
    let reader = AudioReader::open(source)?;
    let (mut rate, channels) = audio::plain_output(reader.sample_rate, reader.channels, format, options);
    if format == AudioFormat::Mp3 {
        rate = rf_convert::mp3::RATES.into_iter().min_by_key(|r| r.abs_diff(rate)).unwrap_or(rate);
    }
    let bits = audio::output_bits(options, reader.bits_per_sample);
    let dir = source.parent().context("no folder")?;
    let (file, made) = audio::create_new_in(dir, &rf_convert::target_name(source, format.ext()))?;
    let out = BufWriter::new(file);

    let size = size_of(source);
    let mut count = |fraction: f32| {
        let now = ((size as f64 * f64::from(fraction)) as u64).clamp(*counted, size);
        state.done.fetch_add(now - *counted, Relaxed);
        *counted = now;
    };
    let write = || {
        let sink: Box<dyn PcmSink> = match format {
            AudioFormat::Mp3 => Box::new(audio::Mp3Sink::new(out, rate, channels, options.bitrate_kbps)?),
            AudioFormat::Flac => Box::new(audio::FlacSink::new(out, rate, channels, bits)?),
            AudioFormat::Wav => Box::new(audio::WavSink::new(out, rate, channels, bits)?),
            AudioFormat::M4a => anyhow::bail!("there is no encoder for {}", format.label()),
        };
        audio::transcode(reader, rate, channels, sink, &mut count, &|| state.is_cancelled())
    };
    // (caught here too: half a song must not stay)
    let whole = guarded(write);
    if !matches!(whole, Ok(true)) {
        std::fs::remove_file(&made).ok();
        return whole.map(|_| None);
    }
    if options.keep_tags {
        // (a song with odd tags is a song all the same)
        audio::copy_tags(source, &made, format).ok();
    }
    Ok(Some(made))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    const OPTIONS: ConvertOptions = ConvertOptions { quality: Quality::Medium, max_side: None, keep_details: true };

    fn labels(files: &[&str]) -> Vec<String> {
        convert_targets(files.iter().map(|f| f.to_string()).collect()).iter().map(|t| t.label()).collect()
    }

    /// The names that were made and those that failed.
    fn run(sources: &[&Path], to: To, options: ConvertOptions) -> (Vec<String>, Vec<String>) {
        let name = |p: &str| Path::new(p).file_name().unwrap().to_string_lossy().into_owned();
        let paths = sources.iter().map(|p| p.display().to_string()).collect();
        let job = start_convert(paths, Arc::new(ConvertTarget(to)), options);
        let JobOutcome::Finished { made, failures, .. } = job.wait() else { panic!("not finished") };
        let p = job.progress();
        assert_eq!(p.done_bytes, p.total_bytes);
        let mut made: Vec<_> = made.iter().map(|p| name(p)).collect();
        made.sort();
        (made, failures.iter().map(|f| name(&f.path)).collect())
    }

    fn png(path: &Path, w: u32, h: u32) {
        image::RgbaImage::from_fn(w, h, |x, y| image::Rgba([x as u8, y as u8, 90, 255])).save(path).unwrap();
    }

    #[test]
    fn what_is_offered_fits_every_file() {
        assert_eq!(labels(&["a.png", "b.GIF"]), ["JPEG", "PNG", "WebP", "AVIF", "GIF", "PDF"]);
        assert_eq!(labels(&["a.jpg"]), ["JPEG", "PNG", "WebP", "AVIF", "GIF", "PDF"]);
        assert_eq!(labels(&["a.flac"]), ["MP3", "WAV"]);
        assert!(labels(&["a.csv"]).contains(&"XLSX".to_string()));
        assert!(labels(&["a.docx"]).contains(&"PDF".to_string()));
        assert!(labels(&["a.md"]).contains(&"HTML".to_string()));
        assert!(labels(&["a.png", "b.mp3"]).is_empty());
        assert!(labels(&["a.mp4"]).is_empty());
        assert!(labels(&["none"]).is_empty());
        assert!(labels(&[]).is_empty());
    }

    #[test]
    fn pictures_become_smaller_ones_and_a_broken_one_does_not_stop_them() {
        let t = tempfile::tempdir().unwrap();
        let (a, broken, b) = (t.path().join("a.png"), t.path().join("broken.png"), t.path().join("b.png"));
        png(&a, 400, 200);
        png(&b, 40, 20);
        fs::write(&broken, b"no picture").unwrap();
        fs::write(t.path().join("a.jpg"), b"mine").unwrap();
        let options = ConvertOptions { max_side: Some(100), ..OPTIONS };
        let (made, failed) = run(&[&a, &broken, &b], To::Picture(PictureFormat::Jpeg), options);
        assert_eq!((made, failed), (vec!["a (2).jpg".to_string(), "b.jpg".into()], vec!["broken.png".to_string()]));
        assert_eq!(fs::read(t.path().join("a.jpg")).unwrap(), b"mine");
        assert_eq!(image::image_dimensions(t.path().join("a (2).jpg")).unwrap(), (100, 50));
        assert_eq!(image::image_dimensions(t.path().join("b.jpg")).unwrap(), (40, 20));
        let time = |n: &str| t.path().join(n).metadata().unwrap().modified().unwrap();
        assert_eq!(time("a (2).jpg"), time("a.png"));
    }

    #[test]
    fn pictures_become_the_pages_of_one_pdf() {
        let t = tempfile::tempdir().unwrap();
        let (two, ten) = (t.path().join("page 2.png"), t.path().join("page 10.png"));
        png(&two, 30, 40);
        png(&ten, 40, 30);
        assert_eq!(run(&[&ten, &two], To::PicturesPdf, OPTIONS).0, ["page 2.pdf"]);
        let pdf = fs::read(t.path().join("page 2.pdf")).unwrap();
        assert!(String::from_utf8_lossy(&pdf).contains("/Count 2"));
    }

    #[test]
    fn an_animation_keeps_moving() {
        let t = tempfile::tempdir().unwrap();
        let gif = t.path().join("a.gif");
        let frames = [0u8, 200].map(|c| rf_convert::Frame { width: 8, height: 8, rgba: [c, c, c, 255].repeat(64), delay_ms: 100 });
        fs::write(&gif, rf_convert::encode_animation(&frames, PictureFormat::Gif, &PictureOptions::default()).unwrap()).unwrap();
        assert_eq!(run(&[&gif], To::Picture(PictureFormat::Webp), OPTIONS).0, ["a.webp"]);
        assert_eq!(decode::animation(&t.path().join("a.webp")).unwrap().len(), 2);
        assert_eq!(run(&[&gif], To::Picture(PictureFormat::Jpeg), OPTIONS).0, ["a.jpg"]);
    }

    #[test]
    fn a_song_becomes_an_mp3_and_a_broken_one_leaves_nothing() {
        let t = tempfile::tempdir().unwrap();
        let (wav, broken) = (t.path().join("tone.wav"), t.path().join("broken.wav"));
        let mut sink = audio::WavSink::new(File::create(&wav).unwrap(), 22_050, 1, 16).unwrap();
        sink.write(&(0..22_050).map(|i| (i as f32 * 0.1).sin() * 0.4).collect::<Vec<_>>()).unwrap();
        Box::new(sink).finish().unwrap();
        fs::write(&broken, b"no sound").unwrap();
        let (made, failed) = run(&[&wav, &broken], To::Audio(AudioFormat::Mp3), OPTIONS);
        assert_eq!((made, failed), (vec!["tone.mp3".to_string()], vec!["broken.wav".to_string()]));
        assert_eq!(AudioReader::open(&t.path().join("tone.mp3")).unwrap().sample_rate, 32_000);
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 3);
    }

    #[test]
    fn tables_and_texts_are_written() {
        let t = tempfile::tempdir().unwrap();
        let (csv, md) = (t.path().join("t.csv"), t.path().join("n.md"));
        fs::write(&csv, "a,b\n1,2\n").unwrap();
        fs::write(&md, "# Title\n\ntext").unwrap();
        assert_eq!(run(&[&csv], To::Table(TableFormat::Xlsx), OPTIONS).0, ["t.xlsx"]);
        assert_eq!(run(&[&md], To::Text(TextFormat::Html), OPTIONS).0, ["n.html"]);
        assert_eq!(run(&[&md], To::Document(DocFormat::Docx), OPTIONS).0, ["n.docx"]);
    }
}
