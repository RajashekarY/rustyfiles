//! The Rust side of rustyfiles on a phone. The app calls into it through UniFFI; `android/app/build.gradle.kts` builds it
//! and generates the bindings.
//!
//! Every call here that touches the disk blocks: the app makes them off its main thread. What can take long (copying,
//! extracting, searching) is a job with its own thread that the app asks for its progress.

use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use rayon::prelude::*;
use rf_core::entry::{Entry, EntryKind, attrs};
use rf_core::sort::{SortDir, SortKey, SortSpec};

uniffi::setup_scaffolding!();

mod archive;
mod convert;
mod decode;
mod duplicates;
// (the same calls for every app on UniFFI: one file, the Mac app's)
#[path = "../../rf-mac/src/ferry.rs"]
mod ferry;
mod job;
mod kind;
mod ops;
mod renaming;
mod scan;
mod search;
mod text;
mod trash;

pub use archive::{Archive, ArchiveError, ArchiveFormat, is_archive, start_compress, start_extract};
pub use convert::{ConvertOptions, ConvertTarget, Quality, convert_targets, start_convert};
pub use duplicates::{DuplicateGroup, Duplicates};
pub use job::{Failure, Job, JobOutcome, JobProgress};
pub use kind::FileKind;
pub use ops::{create_folder, rename, start_copy, start_move};
pub use renaming::{LetterCase, NamePair, NewName, RenameRule, Renamed, Renaming, rename_all};
pub use scan::{Contents, KindTotal, Scan, measure};
pub use search::SearchJob;
pub use text::TextDoc;
pub use trash::{TrashItem, TrashResult, start_trash_delete, trash_items, trash_put, trash_restore};

// (the texts are fields called `detail`: Kotlin's exceptions have a `message` of their own already)
#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum FsError {
    /// The folder is gone, or the path names something else.
    #[error("not found: {path}")]
    NotFound { path: String },
    /// No permission. On Android also `Android/data` and `Android/obb`, which the system keeps from every app.
    #[error("permission denied: {path}")]
    PermissionDenied { path: String },
    #[error("already there: {path}")]
    Exists { path: String },
    /// The name cannot be given to a file; `detail` says why, in the interface's language.
    #[error("{detail}")]
    InvalidName { detail: String },
    #[error("{path}: {detail}")]
    Other { path: String, detail: String },
}

impl FsError {
    pub(crate) fn from_io(path: &Path, e: std::io::Error) -> Self {
        use std::io::ErrorKind::*;
        let path = path.display().to_string();
        match e.kind() {
            NotFound | NotADirectory => FsError::NotFound { path },
            PermissionDenied => FsError::PermissionDenied { path },
            AlreadyExists => FsError::Exists { path },
            _ => FsError::Other { path, detail: e.to_string() },
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SortColumn {
    Name,
    Modified,
    Size,
    Kind,
}

/// How a listing is ordered and what it leaves out. Folders always come first.
#[derive(Debug, Clone, Copy, uniffi::Record)]
pub struct ListOptions {
    pub column: SortColumn,
    pub ascending: bool,
    pub show_hidden: bool,
}

impl ListOptions {
    pub(crate) fn spec(self) -> SortSpec {
        SortSpec {
            key: match self.column {
                SortColumn::Name => SortKey::Name,
                SortColumn::Modified => SortKey::Modified,
                SortColumn::Size => SortKey::Size,
                SortColumn::Kind => SortKey::Type,
            },
            dir: if self.ascending { SortDir::Asc } else { SortDir::Desc },
            dirs_first: true,
            files_first: false,
        }
    }
}

/// One row of a listing.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct FileItem {
    pub name: String,
    /// The full path; for a member of an archive, its path inside the archive.
    pub path: String,
    /// Lower-case extension without the dot ("" for none and for folders).
    pub ext: String,
    pub is_dir: bool,
    /// By the extension; says nothing for a folder.
    pub kind: FileKind,
    /// Bytes; 0 for folders (but see `Scan::usage`).
    pub size: u64,
    /// Unix time in milliseconds, 0 = unknown.
    pub modified_ms: i64,
}

impl FileItem {
    pub(crate) fn new(e: &Entry, path: String) -> Self {
        FileItem {
            name: e.name.to_string(),
            path,
            ext: e.ext.to_string(),
            is_dir: e.is_dir(),
            kind: kind::of(&e.ext),
            size: e.size,
            modified_ms: e.modified_ms,
        }
    }
}

/// Sorts `entries` and turns them into rows; `path_of` gives each one's path.
pub(crate) fn arrange(mut entries: Vec<Entry>, options: ListOptions, path_of: impl Fn(&Entry) -> String) -> Vec<FileItem> {
    let spec = options.spec();
    entries.retain(|e| options.show_hidden || !e.is_hidden());
    entries.par_sort_unstable_by(|a, b| spec.compare(a, b));
    entries.iter().map(|e| FileItem::new(e, path_of(e))).collect()
}

/// What is in the folder `path`. Blocks on the disk.
#[uniffi::export]
pub fn list_folder(path: String, options: ListOptions) -> Result<Vec<FileItem>, FsError> {
    let dir = PathBuf::from(path);
    let found: Vec<PathBuf> =
        fs::read_dir(&dir).map_err(|e| FsError::from_io(&dir, e))?.filter_map(|d| d.ok().map(|d| d.path())).collect();
    // shared storage answers each stat through a process of its own (FUSE): side by side a big folder comes up much sooner
    let entries = found.par_iter().filter_map(|p| entry(p)).collect();
    Ok(arrange(entries, options, |e| dir.join(&*e.name).display().to_string()))
}

/// The stack of the threads that go down into folders. A path can name some two thousand folders inside one another, and
/// running out of stack ends the whole app, not just the thread.
pub(crate) const DEEP: usize = 16 << 20;

/// The deepest folder the walks that only look (scan, search, details) go into. Nobody makes such folders by hand.
pub(crate) const MAX_DEPTH: usize = 500;

/// The threads those walks run on.
pub(crate) fn walkers() -> &'static rayon::ThreadPool {
    static POOL: std::sync::LazyLock<rayon::ThreadPool> = std::sync::LazyLock::new(|| {
        rayon::ThreadPoolBuilder::new().stack_size(DEEP).thread_name(|i| format!("rf-walk-{i}")).build().expect("threads")
    });
    &POOL
}

/// The entry at `path`; `None` when it is gone meanwhile or its name is not text.
pub(crate) fn entry(path: &Path) -> Option<Entry> {
    let name = path.file_name()?.to_str()?;
    let own = fs::symlink_metadata(path).ok()?;
    let link = own.file_type().is_symlink();
    // a link to a folder opens like a folder; a broken link stays a file
    let meta = if link { fs::metadata(path).unwrap_or(own) } else { own };
    let dir = meta.is_dir();
    let mut a = if dir { attrs::DIRECTORY } else { 0 };
    if name.starts_with('.') {
        a |= attrs::HIDDEN;
    }
    let modified =
        meta.modified().ok().and_then(|t| t.duration_since(std::time::UNIX_EPOCH).ok()).map_or(0, |d| d.as_millis() as i64);
    let kind = if dir { EntryKind::Dir } else { EntryKind::File };
    let mut e = Entry::new(name, kind, if dir { 0 } else { meta.len() }, modified, 0, a);
    e.link = link;
    Some(e)
}

/// The shared crates' own texts (archive errors, why a name is not possible...) in the interface's language: `texts` maps
/// each Turkish text to its translation (issue 1225). Once, at start; without it they stay in Turkish.
#[uniffi::export]
pub fn set_core_texts(texts: HashMap<String, String>) {
    let map = texts.into_iter().map(|(k, v)| (&*Box::leak(k.into_boxed_str()), &*Box::leak(v.into_boxed_str()))).collect();
    if CORE_TEXTS.set(map).is_ok() {
        rf_core::tr::set_translator(core_text);
        rf_archive::tr::set_translator(core_text);
    }
    rf_archive::set_name_guess(rf_core::legacynames::guess);
}

static CORE_TEXTS: OnceLock<HashMap<&'static str, &'static str>> = OnceLock::new();

fn core_text(text: &'static str) -> &'static str {
    CORE_TEXTS.get().and_then(|m| m.get(text).copied()).unwrap_or(text)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn names(dir: &Path, column: SortColumn, ascending: bool, show_hidden: bool) -> Vec<String> {
        let items = list_folder(dir.display().to_string(), ListOptions { column, ascending, show_hidden }).unwrap();
        items.into_iter().map(|i| i.name).collect()
    }

    #[test]
    fn a_folder_is_listed_folders_first_and_numbers_by_value() {
        let t = tempfile::tempdir().unwrap();
        for (name, size) in [("img10.jpg", 1), ("img2.jpg", 30), (".hidden", 1)] {
            fs::write(t.path().join(name), vec![0; size]).unwrap();
        }
        fs::create_dir(t.path().join("zoo")).unwrap();
        assert_eq!(names(t.path(), SortColumn::Name, true, false), ["zoo", "img2.jpg", "img10.jpg"]);
        assert_eq!(names(t.path(), SortColumn::Size, false, false), ["zoo", "img2.jpg", "img10.jpg"]);
        assert!(names(t.path(), SortColumn::Name, true, true).contains(&".hidden".to_string()));
    }

    #[test]
    fn a_folder_that_is_gone_says_so() {
        let options = ListOptions { column: SortColumn::Name, ascending: true, show_hidden: false };
        assert!(matches!(list_folder("/no/such/folder".into(), options), Err(FsError::NotFound { .. })));
    }
}
