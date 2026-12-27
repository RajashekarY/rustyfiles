//! Archives opened like folders (ZIP, 7z, RAR, the tar family, ISO), and made, through rf-archive.

use std::collections::BTreeMap;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::Ordering::Relaxed;

use rf_core::entry::{Entry, EntryKind, attrs};

use crate::job::{Job, JobOutcome, State, failed, finished};
use crate::ops::paths;
use crate::{FileItem, ListOptions};

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum ArchiveError {
    /// The archive is encrypted and no password (or a wrong one) was given.
    #[error("password needed")]
    PasswordNeeded,
    #[error("{detail}")]
    Failed { detail: String },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ArchiveFormat {
    Zip,
    SevenZ,
    TarGz,
}

impl From<ArchiveFormat> for rf_archive::Format {
    fn from(f: ArchiveFormat) -> Self {
        match f {
            ArchiveFormat::Zip => rf_archive::Format::Zip,
            ArchiveFormat::SevenZ => rf_archive::Format::SevenZ,
            ArchiveFormat::TarGz => rf_archive::Format::TarGz,
        }
    }
}

/// Whether `path` can be opened as a folder (by its name).
#[uniffi::export]
pub fn is_archive(path: String) -> bool {
    rf_archive::is_supported(Path::new(&path))
}

/// A listed archive.
#[derive(uniffi::Object)]
pub struct Archive {
    /// Every folder inside (by its path, "" for the top) and what is directly in it. Folders the archive implies without
    /// storing them ("a/b/c.txt" alone) are made up here.
    tree: BTreeMap<String, Vec<Entry>>,
}

#[uniffi::export]
impl Archive {
    /// Lists the archive. Blocks on the disk (and, for a tar, on unpacking it).
    #[uniffi::constructor]
    pub fn open(path: String, password: Option<String>) -> Result<Arc<Self>, ArchiveError> {
        let options = rf_archive::Options { password, ..Default::default() };
        let members = rf_archive::list_with(Path::new(&path), &options).map_err(|e| {
            if e.is::<rf_archive::PasswordError>() { ArchiveError::PasswordNeeded } else { ArchiveError::Failed { detail: format!("{e:#}") } }
        })?;
        Ok(Arc::new(Archive { tree: tree(&members)? }))
    }

    /// What is in the folder `inner` ("" for the top, "a/b") of the archive.
    pub fn folder(&self, inner: String, options: ListOptions) -> Vec<FileItem> {
        let entries = self.tree.get(&inner).cloned().unwrap_or_default();
        crate::arrange(entries, options, |e| if inner.is_empty() { e.name.to_string() } else { format!("{inner}/{}", e.name) })
    }
}

/// The most folders inside one another in an archive that is shown, and the most text their paths may take together. A small
/// crafted archive can name folders whose paths, all written out, fill the memory of the phone.
const MAX_DEPTH: usize = 128;
const MAX_PATHS: usize = 32 << 20;

fn tree(members: &[rf_archive::ArchiveEntry]) -> Result<BTreeMap<String, Vec<Entry>>, ArchiveError> {
    let mut written = 0;
    let mut tree: BTreeMap<String, BTreeMap<String, Entry>> = BTreeMap::from([Default::default()]);
    for m in members {
        let path = m.path.replace('\\', "/");
        let parts: Vec<&str> = path.split('/').filter(|p| !matches!(*p, "" | "." | "..")).collect();
        if parts.len() > MAX_DEPTH {
            return Err(ArchiveError::Failed { detail: "too many folders inside one another".into() });
        }
        for (depth, name) in parts.iter().enumerate() {
            let last = depth + 1 == parts.len();
            let children = tree.entry(parts[..depth].join("/")).or_default();
            let hidden = if name.starts_with('.') { attrs::HIDDEN } else { 0 };
            if last && !m.is_dir {
                children.insert(name.to_string(), Entry::new(name, EntryKind::File, m.size, m.modified_ms, 0, hidden));
            } else {
                let dir = children
                    .entry(name.to_string())
                    .or_insert_with(|| Entry::new(name, EntryKind::Dir, 0, 0, 0, hidden | attrs::DIRECTORY));
                if last {
                    dir.modified_ms = m.modified_ms;
                }
                let path = parts[..=depth].join("/");
                if let std::collections::btree_map::Entry::Vacant(new) = tree.entry(path) {
                    written += new.key().len();
                    new.insert(Default::default());
                }
                if written > MAX_PATHS {
                    return Err(ArchiveError::Failed { detail: "too many folders".into() });
                }
            }
        }
    }
    Ok(tree.into_iter().map(|(k, v)| (k, v.into_values().collect())).collect())
}

/// Writes members of `archive` into the folder `dest`. `inner` empty: everything, into a new folder named after the archive
/// unless it holds one folder or one file anyway. Otherwise those members (a folder brings everything under it) with their
/// paths inside the archive. `max_bytes` stops a small archive that unpacks to a huge file, for a copy nobody asked for.
#[uniffi::export]
pub fn start_extract(archive: String, password: Option<String>, inner: Vec<String>, dest: String, max_bytes: Option<u64>) -> Arc<Job> {
    Job::start(move |state| {
        let (archive, dest) = (Path::new(&archive), PathBuf::from(dest));
        let options = rf_archive::Options { password, only: inner, max_bytes, ..Default::default() };
        let work = || -> anyhow::Result<PathBuf> {
            let (dest, shown) = if options.only.is_empty() {
                rf_archive::smart_dest(archive, &dest, &rf_archive::list_with(archive, &options)?)
            } else {
                (dest.clone(), dest.clone())
            };
            let stats = rf_archive::extract_with(archive, &dest, &options, &mut |p| report(state, p), &|| state.is_cancelled())?;
            if !options.only.is_empty() && stats.files + stats.dirs == 0 {
                anyhow::bail!(rf_archive::tr::tr("Öğe bulunamadı"));
            }
            Ok(shown)
        };
        outcome(archive, work())
    })
}

/// Packs `sources` into the new archive `name` (without its extension) in the folder `dest`.
#[uniffi::export]
pub fn start_compress(sources: Vec<String>, dest: String, name: String, format: ArchiveFormat, password: Option<String>) -> Arc<Job> {
    Job::start(move |state| {
        let format = rf_archive::Format::from(format);
        let target = Path::new(&dest).join(format!("{name}.{}", format.extension()));
        if let Err(e) = rf_core::rename::validate(&name) {
            return failed(&target, e);
        }
        let options = rf_archive::CompressOptions { password, ..Default::default() };
        // (5: "Normal" in the desktop app)
        let made = rf_archive::compress_with(&paths(sources), &target, format, 5, &options, &mut |p| report(state, p), &|| state.is_cancelled());
        outcome(&target, made.map(|stats| stats.path))
    })
}

fn report(state: &State, p: rf_archive::Progress) {
    state.done.store(p.done_bytes, Relaxed);
    state.total.store(p.total_bytes, Relaxed);
    state.working_on(&p.current);
}

fn outcome(archive: &Path, result: anyhow::Result<PathBuf>) -> JobOutcome {
    match result {
        Ok(made) => finished(vec![made], Vec::new()),
        Err(e) if e.is::<rf_archive::Cancelled>() => JobOutcome::Cancelled,
        Err(e) if e.is::<rf_archive::PasswordError>() => JobOutcome::PasswordNeeded,
        Err(e) => failed(archive, format!("{e:#}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::SortColumn;
    use std::fs;

    const OPTIONS: ListOptions = ListOptions { column: SortColumn::Name, ascending: true, show_hidden: true };

    fn s(p: impl AsRef<Path>) -> String {
        p.as_ref().display().to_string()
    }

    fn made(job: Arc<Job>) -> String {
        match job.wait() {
            JobOutcome::Finished { made, failures, .. } if failures.is_empty() && made.len() == 1 => made[0].clone(),
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn an_archive_is_made_browsed_and_extracted() {
        let t = tempfile::tempdir().unwrap();
        fs::create_dir_all(t.path().join("docs/sub")).unwrap();
        fs::write(t.path().join("docs/sub/b.txt"), "bbb").unwrap();
        fs::write(t.path().join("a.txt"), "a").unwrap();
        let sources = vec![s(t.path().join("docs")), s(t.path().join("a.txt"))];
        for format in [ArchiveFormat::Zip, ArchiveFormat::SevenZ, ArchiveFormat::TarGz] {
            let file = made(start_compress(sources.clone(), s(t.path()), "pack".into(), format, None));
            assert!(is_archive(file.clone()), "{file}");
            let archive = Archive::open(file.clone(), None).unwrap();
            let names = |inner: &str| archive.folder(inner.into(), OPTIONS).into_iter().map(|i| i.path).collect::<Vec<_>>();
            assert_eq!(names(""), ["docs", "a.txt"]);
            assert_eq!(names("docs/sub"), ["docs/sub/b.txt"]);
            let out = tempfile::tempdir().unwrap();
            // two things at the top: they get a folder of their own
            assert_eq!(made(start_extract(file.clone(), None, vec![], s(out.path()), None)), s(out.path().join("pack")));
            assert_eq!(fs::read_to_string(out.path().join("pack/docs/sub/b.txt")).unwrap(), "bbb");
            made(start_extract(file, None, vec!["docs/sub/b.txt".into()], s(out.path()), None));
            assert_eq!(fs::read_to_string(out.path().join("docs/sub/b.txt")).unwrap(), "bbb");
            assert!(!out.path().join("a.txt").exists());
        }
    }

    #[test]
    fn a_crafted_archive_does_not_fill_the_memory() {
        let member = |path: String| rf_archive::ArchiveEntry { path, size: 0, packed: 0, is_dir: true, modified_ms: 0, encrypted: false, is_link: false };
        assert!(tree(&[member("a/".repeat(32_000))]).is_err());
        let long = "x".repeat(400);
        let many: Vec<_> = (0..3_000).map(|i| member(format!("{i}/{}", [&*long; 100].join("/")))).collect();
        assert!(tree(&many).is_err());
        assert!(tree(&[member("a/".repeat(100))]).is_ok());
    }

    #[test]
    fn a_locked_archive_asks_for_its_password() {
        let t = tempfile::tempdir().unwrap();
        fs::write(t.path().join("a.txt"), "secret").unwrap();
        for format in [ArchiveFormat::Zip, ArchiveFormat::SevenZ] {
            let file = made(start_compress(vec![s(t.path().join("a.txt"))], s(t.path()), "locked".into(), format, Some("pw".into())));
            let out = tempfile::tempdir().unwrap();
            let extract = |pw: Option<&str>| start_extract(file.clone(), pw.map(Into::into), vec![], s(out.path()), None);
            assert_eq!(extract(None).wait(), JobOutcome::PasswordNeeded);
            assert_eq!(extract(Some("no")).wait(), JobOutcome::PasswordNeeded);
            made(extract(Some("pw")));
            assert_eq!(fs::read_to_string(out.path().join("a.txt")).unwrap(), "secret");
        }
    }

    #[test]
    fn an_archive_does_not_overwrite_and_a_name_does_not_leave_the_folder() {
        let t = tempfile::tempdir().unwrap();
        let a = s(t.path().join("a.txt"));
        fs::write(&a, "a").unwrap();
        let pack = |name: &str| start_compress(vec![a.clone()], s(t.path()), name.into(), ArchiveFormat::Zip, None);
        assert_ne!(made(pack("x")), made(pack("x")));
        assert!(matches!(pack("../x").wait(), JobOutcome::Finished { failures, .. } if failures.len() == 1));
    }
}
