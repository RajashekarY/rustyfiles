//! The trash: a phone has none that a file manager could use.
//!
//! Each storage has its own, `.rustyfiles-trash` at its top, so that deleting is a rename and takes no room. An item lies in
//! `files/` under a number, and `info/` says where it came from, in the desktop's `.trashinfo` format (rf-core).

use std::fs::{self, File};
use std::io::Write;
use std::path::{Component, Path, PathBuf};
use std::sync::Arc;

use rf_core::freedesktop_trash::{deletion_date_now, deletion_date_to_unix_ms, format_trashinfo, parse_trashinfo};

use crate::job::{Failure, Job, JobOutcome, finished};
use crate::ops::{free_path, is_there, paths, remove};
use crate::FsError;

pub(crate) const DIR: &str = ".rustyfiles-trash";

#[derive(Debug, Clone, uniffi::Record)]
pub struct TrashItem {
    /// What the other functions here know it by.
    pub id: String,
    pub name: String,
    pub original_path: String,
    /// Unix time in milliseconds, 0 = unknown.
    pub deleted_ms: i64,
    pub is_dir: bool,
    /// Bytes; 0 for folders.
    pub size: u64,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct TrashResult {
    /// `trash_put`: the ids in the trash (to undo it); `trash_restore`: the paths the items are at again.
    pub done: Vec<String>,
    pub failures: Vec<Failure>,
}

struct Bin {
    files: PathBuf,
    info: PathBuf,
}

impl Bin {
    fn of(root: &str) -> Bin {
        let dir = Path::new(root).join(DIR);
        Bin { files: dir.join("files"), info: dir.join("info") }
    }

    fn info_of(&self, id: &str) -> PathBuf {
        self.info.join(format!("{id}.trashinfo"))
    }

    /// The item `id` lies at. An id is one name: anything else would lead out of the trash.
    fn item(&self, id: &str) -> Option<PathBuf> {
        let mut parts = Path::new(id).components();
        matches!((parts.next(), parts.next()), (Some(Component::Normal(n)), None) if n == id).then(|| self.files.join(id))
    }

    /// A new id, taken by its info file.
    fn take_id(&self, original: &Path) -> std::io::Result<String> {
        let ms = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map_or(0, |d| d.as_millis());
        for n in 0.. {
            let id = format!("{ms}-{n}");
            match File::create_new(self.info_of(&id)) {
                Ok(mut f) => {
                    f.write_all(format_trashinfo(original, &deletion_date_now()).as_bytes())?;
                    return Ok(id);
                }
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {}
                Err(e) => return Err(e),
            }
        }
        unreachable!()
    }
}

/// Moves `items` into the trash of the storage at `root`, which they have to be on.
#[uniffi::export]
pub fn trash_put(root: String, items: Vec<String>) -> Result<TrashResult, FsError> {
    let bin = Bin::of(&root);
    for dir in [&bin.files, &bin.info] {
        fs::create_dir_all(dir).map_err(|e| FsError::from_io(dir, e))?;
    }
    // deleted photos do not stay in the gallery
    File::create(Path::new(&root).join(DIR).join(".nomedia")).ok();
    let mut result = TrashResult { done: Vec::new(), failures: Vec::new() };
    for item in paths(items) {
        let put = || {
            // the storage itself, or the trash
            if bin.files.starts_with(&item) || item.starts_with(Path::new(&root).join(DIR)) || !item.starts_with(&root) {
                return Err(std::io::Error::from(std::io::ErrorKind::InvalidInput));
            }
            fs::symlink_metadata(&item)?;
            let id = bin.take_id(&item)?;
            fs::rename(&item, bin.files.join(&id)).inspect_err(|_| {
                fs::remove_file(bin.info_of(&id)).ok();
            })?;
            Ok(id)
        };
        match put() {
            Ok(id) => result.done.push(id),
            Err(e) => result.failures.push(Failure::new(&item, e)),
        }
    }
    Ok(result)
}

/// What is in the trash of the storage at `root`, the last deleted first.
#[uniffi::export]
pub fn trash_items(root: String) -> Vec<TrashItem> {
    let bin = Bin::of(&root);
    let Ok(files) = fs::read_dir(&bin.files) else { return Vec::new() };
    let mut items: Vec<TrashItem> = files
        .flatten()
        .filter_map(|f| {
            let id = f.file_name().into_string().ok()?;
            let meta = f.metadata().ok()?;
            // without its info file an item is still shown: it takes room, and can be deleted
            let (path, date) = origin(&bin, &id).unwrap_or_default();
            Some(TrashItem {
                name: path.file_name().map_or(id.clone(), |n| n.to_string_lossy().into_owned()),
                original_path: path.display().to_string(),
                deleted_ms: deletion_date_to_unix_ms(&date),
                is_dir: meta.is_dir(),
                size: if meta.is_dir() { 0 } else { meta.len() },
                id,
            })
        })
        .collect();
    items.sort_by(|a, b| b.deleted_ms.cmp(&a.deleted_ms).then_with(|| b.id.cmp(&a.id)));
    items
}

fn origin(bin: &Bin, id: &str) -> Option<(PathBuf, String)> {
    parse_trashinfo(&fs::read_to_string(bin.info_of(id)).ok()?)
}

/// Puts items back where they came from; beside what has their name by now.
#[uniffi::export]
pub fn trash_restore(root: String, ids: Vec<String>) -> TrashResult {
    let bin = Bin::of(&root);
    let mut result = TrashResult { done: Vec::new(), failures: Vec::new() };
    for id in ids {
        let mut name = PathBuf::from(&id);
        let mut restore = || {
            let invalid = || std::io::Error::from(std::io::ErrorKind::InvalidInput);
            let item = bin.item(&id).filter(|p| is_there(p)).ok_or_else(invalid)?;
            let (original, _) = origin(&bin, &id).ok_or_else(invalid)?;
            name.clone_from(&original);
            // Every app that may write to the storage can write the info file too: it must not send a file elsewhere.
            if !original.starts_with(&root) || original.components().any(|c| c == Component::ParentDir) {
                return Err(invalid());
            }
            let (dir, file) = original.parent().zip(original.file_name().and_then(|n| n.to_str())).ok_or_else(invalid)?;
            fs::create_dir_all(dir)?;
            let target = free_path(dir, file);
            fs::rename(item, &target)?;
            fs::remove_file(bin.info_of(&id)).ok();
            Ok(target)
        };
        match restore() {
            Ok(target) => result.done.push(target.display().to_string()),
            Err(e) => result.failures.push(Failure::new(&name, e)),
        }
    }
    result
}

/// Deletes items of the trash for good.
#[uniffi::export]
pub fn start_trash_delete(root: String, ids: Vec<String>) -> Arc<Job> {
    Job::start(move |state| {
        let bin = Bin::of(&root);
        let mut failures = Vec::new();
        for id in &ids {
            if state.is_cancelled() {
                return JobOutcome::Cancelled;
            }
            let Some(item) = bin.item(id) else { continue };
            match remove(&item) {
                Ok(()) => {
                    fs::remove_file(bin.info_of(id)).ok();
                }
                Err(e) => failures.push(Failure::new(&item, e)),
            }
        }
        finished(Vec::new(), failures)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn storage() -> (tempfile::TempDir, String) {
        let t = tempfile::tempdir().unwrap();
        fs::create_dir(t.path().join("docs")).unwrap();
        fs::write(t.path().join("docs/ä b.txt"), "one").unwrap();
        let root = t.path().display().to_string();
        (t, root)
    }

    #[test]
    fn an_item_goes_to_the_trash_and_back() {
        let (t, root) = storage();
        let file = t.path().join("docs/ä b.txt");
        let put = trash_put(root.clone(), vec![file.display().to_string()]).unwrap();
        assert!(put.failures.is_empty() && !file.exists());
        let items = trash_items(root.clone());
        assert_eq!((items.len(), &*items[0].name, items[0].size), (1, "ä b.txt", 3));
        assert_eq!(items[0].id, put.done[0]);
        // the name was taken meanwhile, and stays
        fs::write(&file, "two").unwrap();
        let back = trash_restore(root.clone(), put.done);
        assert_eq!(back.done, [t.path().join("docs/ä b (2).txt").display().to_string()]);
        assert_eq!(fs::read_to_string(&file).unwrap(), "two");
        assert!(trash_items(root).is_empty());
    }

    #[test]
    fn a_folder_that_is_gone_is_made_again() {
        let (t, root) = storage();
        let file = t.path().join("docs/ä b.txt");
        let put = trash_put(root.clone(), vec![file.display().to_string()]).unwrap();
        fs::remove_dir(t.path().join("docs")).unwrap();
        assert_eq!(trash_restore(root, put.done).done.len(), 1);
        assert_eq!(fs::read_to_string(file).unwrap(), "one");
    }

    #[test]
    fn the_storage_and_the_trash_itself_are_not_deleted() {
        let (t, root) = storage();
        let outside = tempfile::tempdir().unwrap();
        let items = [t.path(), &t.path().join(DIR), &t.path().join(DIR).join("files"), outside.path()].map(|p| p.display().to_string());
        let put = trash_put(root, items.to_vec()).unwrap();
        assert_eq!((put.done.len(), put.failures.len()), (0, 4));
        assert!(outside.path().exists());
    }

    #[test]
    fn neither_an_id_nor_an_info_file_leads_out_of_the_storage() {
        let (t, root) = storage();
        let docs = t.path().join("docs");
        for id in ["../../docs", "..", "", "/", &docs.display().to_string()] {
            start_trash_delete(root.clone(), vec![id.into()]).wait();
            assert_eq!(trash_restore(root.clone(), vec![id.into()]).failures.len(), 1);
        }
        assert!(docs.join("ä b.txt").exists());
        let put = trash_put(root.clone(), vec![docs.display().to_string()]).unwrap();
        for bad in ["/elsewhere/x".to_string(), format!("{root}/../x")] {
            fs::write(Bin::of(&root).info_of(&put.done[0]), format!("[Trash Info]\nPath={bad}\n")).unwrap();
            assert_eq!(trash_restore(root.clone(), put.done.clone()).failures.len(), 1);
        }
        assert_eq!(trash_items(root).len(), 1);
    }

    #[test]
    fn deleting_for_good_empties_the_trash() {
        let (t, root) = storage();
        let put = trash_put(root.clone(), vec![t.path().join("docs").display().to_string()]).unwrap();
        assert_eq!(start_trash_delete(root.clone(), put.done).wait(), finished(vec![], vec![]));
        assert!(trash_items(root.clone()).is_empty());
        assert_eq!(fs::read_dir(Bin::of(&root).info).unwrap().count(), 0);
    }
}
