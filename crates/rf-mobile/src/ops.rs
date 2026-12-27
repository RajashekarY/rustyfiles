//! Copying, moving, renaming and making folders.
//!
//! Two rules hold for all of it: nothing that is there is ever replaced (a name that is taken becomes "name (2)", as
//! rf-archive does when it extracts), and a source is only deleted after every byte of it was written elsewhere.

use std::fs::{self, File};
use std::io::{self, Read, Write};
use std::os::unix::fs::MetadataExt;
use std::path::{Path, PathBuf};
use std::sync::Arc;
use std::sync::atomic::Ordering::Relaxed;

use rf_core::organize::plan::numbered_name;

use crate::FsError;
use crate::job::{Failure, Job, JobOutcome, State, finished};

/// Copies `sources` into the folder `dest`.
#[uniffi::export]
pub fn start_copy(sources: Vec<String>, dest: String) -> Arc<Job> {
    Job::start(move |s| transfer(&paths(sources), Path::new(&dest), false, s))
}

/// Moves `sources` into the folder `dest`; between two storages by a copy and a delete.
#[uniffi::export]
pub fn start_move(sources: Vec<String>, dest: String) -> Arc<Job> {
    Job::start(move |s| transfer(&paths(sources), Path::new(&dest), true, s))
}

/// Makes the folder `name` in `parent` and returns its path.
#[uniffi::export]
pub fn create_folder(parent: String, name: String) -> Result<String, FsError> {
    let path = Path::new(&parent).join(valid_name(&name)?);
    fs::create_dir(&path).map_err(|e| FsError::from_io(&path, e))?;
    Ok(path.display().to_string())
}

/// Gives the item at `path` a new name in its folder and returns its new path.
#[uniffi::export]
pub fn rename(path: String, new_name: String) -> Result<String, FsError> {
    let from = PathBuf::from(path);
    let to = from.with_file_name(valid_name(&new_name)?);
    let _naming = NAMING.lock();
    move_to_free(&from, &to)?;
    Ok(to.display().to_string())
}

/// Renames `from` to `to` if nothing is there. The caller holds `NAMING`.
pub(crate) fn move_to_free(from: &Path, to: &Path) -> Result<(), FsError> {
    let old = fs::symlink_metadata(from).map_err(|e| FsError::from_io(from, e))?;
    // Shared storage does not tell upper and lower case apart: "a.txt" is there already when "A.txt" is to become it, but
    // it is the same file. Anything else there would be replaced by the rename without a word.
    if fs::symlink_metadata(to).is_ok_and(|m| !same(&m, &old)) {
        return Err(FsError::Exists { path: to.display().to_string() });
    }
    // For the same reason a change of the letters' case alone does nothing there, and says that it worked: such a name is given
    // by way of another one.
    let Some(between) = only_case_differs(from, to).then(|| free_path(to.parent().unwrap_or(to), ".rf-rename.tmp")) else {
        return fs::rename(from, to).map_err(|e| FsError::from_io(from, e));
    };
    fs::rename(from, &between).map_err(|e| FsError::from_io(from, e))?;
    fs::rename(&between, to).map_err(|e| {
        fs::rename(&between, from).ok();
        FsError::from_io(from, e)
    })
}

fn only_case_differs(from: &Path, to: &Path) -> bool {
    let lower = |p: &Path| p.to_string_lossy().to_lowercase();
    from != to && lower(from) == lower(to)
}

pub(crate) fn paths(list: Vec<String>) -> Vec<PathBuf> {
    list.into_iter().map(PathBuf::from).collect()
}

/// `name`, if a file may have it. The rules are Windows' (rf-core): shared storage refuses the same characters.
fn valid_name(name: &str) -> Result<&str, FsError> {
    rf_core::rename::validate(name).map_err(|e| FsError::InvalidName { detail: e.to_string() })?;
    if name == "." || name == ".." {
        return Err(FsError::InvalidName { detail: name.into() });
    }
    Ok(name)
}

fn same(a: &fs::Metadata, b: &fs::Metadata) -> bool {
    (a.dev(), a.ino()) == (b.dev(), b.ino())
}

pub(crate) fn is_there(path: &Path) -> bool {
    // (not `exists`: that is false for a broken link, which a rename would replace)
    fs::symlink_metadata(path).is_ok()
}

/// Held from picking a free name until something has it: a rename replaces what is there, and two jobs may run at once.
pub(crate) static NAMING: std::sync::Mutex<()> = std::sync::Mutex::new(());

/// `dir/name`, or `dir/name (2)`... when that is taken.
pub(crate) fn free_path(dir: &Path, name: &str) -> PathBuf {
    let first = dir.join(name);
    if !is_there(&first) {
        return first;
    }
    (2..).map(|n| dir.join(numbered_name(name, n))).find(|p| !is_there(p)).expect("a free number")
}

/// Is `dir` the folder `item` or anywhere under it? Asked of the disk, not of the text of the paths, which can name one
/// folder in several ways (links, upper and lower case).
fn is_within(dir: &Path, item: &fs::Metadata) -> bool {
    let Ok(real) = fs::canonicalize(dir) else { return false };
    real.ancestors().any(|a| fs::metadata(a).is_ok_and(|m| same(&m, item)))
}

enum Stop {
    Cancelled,
    Failed(Failure),
}

fn stop(path: &Path) -> impl FnOnce(io::Error) -> Stop + '_ {
    move |e| Stop::Failed(Failure::new(path, e))
}

fn transfer(sources: &[PathBuf], dest: &Path, moving: bool, state: &State) -> JobOutcome {
    let (mut made, mut failures) = (Vec::new(), Vec::new());
    if !moving {
        state.total.store(sources.iter().map(|s| size_of(s, state)).sum(), Relaxed);
    }
    for source in sources {
        if state.is_cancelled() {
            return JobOutcome::Cancelled;
        }
        match transfer_one(source, dest, moving, state, &mut failures) {
            Ok(Some(target)) => made.push(target),
            Ok(None) => {}
            Err(Stop::Cancelled) => return JobOutcome::Cancelled,
            Err(Stop::Failed(f)) => failures.push(f),
        }
    }
    finished(made, failures)
}

/// Returns where the item is now, `None` when it was there already.
fn transfer_one(source: &Path, dest: &Path, moving: bool, state: &State, failures: &mut Vec<Failure>) -> Result<Option<PathBuf>, Stop> {
    let meta = fs::symlink_metadata(source).map_err(stop(source))?;
    let name = source.file_name().and_then(|n| n.to_str()).ok_or_else(|| Stop::Failed(Failure::new(source, "no name")))?;
    if meta.is_dir() && is_within(dest, &meta) {
        // it would copy its own copy without end
        return Err(Stop::Failed(Failure::new(source, "a folder cannot go into itself")));
    }
    if moving {
        let here = source.parent().and_then(|p| fs::metadata(p).ok());
        if here.zip(fs::metadata(dest).ok()).is_some_and(|(a, b)| same(&a, &b)) {
            return Ok(None);
        }
        let naming = NAMING.lock();
        let target = free_path(dest, name);
        let moved = fs::rename(source, &target);
        drop(naming);
        match moved {
            Ok(()) => return Ok(Some(target)),
            Err(e) if e.kind() == io::ErrorKind::CrossesDevices => {}
            Err(e) => return Err(stop(source)(e)),
        }
        state.total.fetch_add(size_of(source, state), Relaxed);
    }
    let target = free_path(dest, name);
    copy_across(source, &target, moving, state, failures).map(|()| Some(target))
}

/// Copies `source` to `target`, which does not exist. With `moving` the source is deleted at the end, and only if all of it
/// was copied.
fn copy_across(source: &Path, target: &Path, moving: bool, state: &State, failures: &mut Vec<Failure>) -> Result<(), Stop> {
    let (mut copied, mut failed) = (Vec::new(), Vec::new());
    let result = copy_tree(source, target, state, &mut copied, &mut failed);
    // `copied` starts with the target itself: empty, nothing here was made by us and nothing may be taken away
    let give_up = result.is_err() || (moving && !failed.is_empty());
    if give_up && !copied.is_empty() {
        remove(target).ok();
    }
    result?;
    if moving && !failed.is_empty() {
        return Err(Stop::Failed(failed.swap_remove(0)));
    }
    failures.append(&mut failed);
    if moving {
        // Exactly what was copied, the innermost first, and not the whole folder: a file another app put into it meanwhile
        // is in no copy. Its folder is not empty then, stays, and is told.
        for (path, is_dir) in copied.iter().rev() {
            let gone = if *is_dir { fs::remove_dir(path) } else { fs::remove_file(path) };
            if let Err(e) = gone {
                failures.push(Failure::new(path, e));
            }
        }
    }
    Ok(())
}

/// `copied` gets the source of everything that was written, a folder before what is in it.
fn copy_tree(source: &Path, target: &Path, state: &State, copied: &mut Vec<(PathBuf, bool)>, failed: &mut Vec<Failure>) -> Result<(), Stop> {
    if state.is_cancelled() {
        return Err(Stop::Cancelled);
    }
    let meta = fs::symlink_metadata(source).map_err(stop(source))?;
    let kind = meta.file_type();
    if kind.is_dir() {
        fs::create_dir(target).map_err(stop(source))?;
        copied.push((source.to_path_buf(), true));
        let inside = match fs::read_dir(source) {
            Ok(inside) => inside,
            Err(e) => {
                failed.push(Failure::new(source, e));
                return Ok(());
            }
        };
        for item in inside {
            let item = match item {
                Ok(item) => item.path(),
                Err(e) => {
                    failed.push(Failure::new(source, e));
                    continue;
                }
            };
            // one file that cannot be read does not end the copy of the others
            match copy_tree(&item, &target.join(item.file_name().unwrap_or_default()), state, copied, failed) {
                Err(Stop::Failed(f)) => failed.push(f),
                other => other?,
            }
        }
        return Ok(());
    }
    if kind.is_symlink() {
        let to = fs::read_link(source).map_err(stop(source))?;
        std::os::unix::fs::symlink(to, target).map_err(stop(source))?;
    } else if kind.is_file() {
        state.working_on(&source.file_name().unwrap_or_default().to_string_lossy());
        copy_file(source, target, &meta, state)?;
    } else {
        // (a pipe or a device: reading one may never end)
        return Err(Stop::Failed(Failure::new(source, "not a file or a folder")));
    }
    copied.push((source.to_path_buf(), false));
    Ok(())
}

fn copy_file(source: &Path, target: &Path, meta: &fs::Metadata, state: &State) -> Result<(), Stop> {
    let mut from = File::open(source).map_err(stop(source))?;
    // (create_new: a file that came there since the name was picked is not replaced)
    let mut to = File::create_new(target).map_err(stop(source))?;
    let mut write = || {
        let mut block = vec![0; 1 << 20];
        loop {
            if state.is_cancelled() {
                return Err(Stop::Cancelled);
            }
            let n = match from.read(&mut block) {
                Ok(0) => break,
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(stop(source)(e)),
            };
            to.write_all(&block[..n]).map_err(stop(source))?;
            state.done.fetch_add(n as u64, Relaxed);
        }
        // the source may be deleted next, and an SD card may be pulled out
        to.sync_all().map_err(stop(source))?;
        // (some cards' file systems keep no time: the copy is good without it)
        if let Ok(t) = meta.modified() {
            to.set_modified(t).ok();
        }
        Ok(())
    };
    let written = write();
    if written.is_err() {
        // half a file under the real name would pass for the whole one
        fs::remove_file(target).ok();
    }
    written
}

/// The bytes in `path` and everything under it, for the progress.
fn size_of(path: &Path, state: &State) -> u64 {
    if state.is_cancelled() {
        return 0;
    }
    match fs::symlink_metadata(path) {
        Ok(m) if m.is_dir() => fs::read_dir(path).map_or(0, |d| d.flatten().map(|e| size_of(&e.path(), state)).sum()),
        Ok(m) if m.is_file() => m.len(),
        _ => 0,
    }
}

/// Deletes the item for good. A link is deleted, not what it leads to.
pub(crate) fn remove(path: &Path) -> io::Result<()> {
    if fs::symlink_metadata(path)?.is_dir() { fs::remove_dir_all(path) } else { fs::remove_file(path) }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn s(p: impl AsRef<Path>) -> String {
        p.as_ref().display().to_string()
    }

    /// `from/tree/{a.txt, sub/b.txt}` and an empty `to`.
    fn tree() -> (tempfile::TempDir, PathBuf, PathBuf) {
        let t = tempfile::tempdir().unwrap();
        let (tree, to) = (t.path().join("from/tree"), t.path().join("to"));
        fs::create_dir_all(tree.join("sub")).unwrap();
        fs::create_dir(&to).unwrap();
        fs::write(tree.join("a.txt"), "aa").unwrap();
        fs::write(tree.join("sub/b.txt"), "bbb").unwrap();
        (t, tree, to)
    }

    fn done(outcome: JobOutcome) -> (Vec<String>, Vec<Failure>) {
        match outcome {
            JobOutcome::Finished { made, failures, .. } => (made, failures),
            other => panic!("{other:?}"),
        }
    }

    #[test]
    fn a_copy_replaces_nothing_and_counts_its_bytes() {
        let (_t, tree, to) = tree();
        fs::create_dir(to.join("tree")).unwrap();
        fs::write(to.join("tree/mine"), "x").unwrap();
        let job = start_copy(vec![s(&tree)], s(&to));
        let (made, failures) = done(job.wait());
        assert_eq!((made, failures), (vec![s(to.join("tree (2)"))], vec![]));
        assert_eq!(fs::read_to_string(to.join("tree (2)/sub/b.txt")).unwrap(), "bbb");
        assert!(to.join("tree/mine").exists() && tree.join("a.txt").exists());
        assert_eq!((job.progress().done_bytes, job.progress().total_bytes), (5, 5));
    }

    #[test]
    fn a_copy_keeps_the_time() {
        let (_t, tree, to) = tree();
        let then = std::time::UNIX_EPOCH + std::time::Duration::from_secs(1_000_000_000);
        File::options().write(true).open(tree.join("a.txt")).unwrap().set_modified(then).unwrap();
        start_copy(vec![s(tree.join("a.txt"))], s(&to)).wait();
        assert_eq!(fs::metadata(to.join("a.txt")).unwrap().modified().unwrap(), then);
    }

    #[test]
    fn a_folder_does_not_go_into_itself() {
        let (_t, tree, _) = tree();
        for job in [start_copy, start_move] {
            for dest in [tree.clone(), tree.join("sub")] {
                let (made, failures) = done(job(vec![s(&tree)], s(dest)).wait());
                assert_eq!((made.len(), failures.len()), (0, 1));
            }
        }
        assert!(tree.join("sub/b.txt").exists());
    }

    #[test]
    fn a_move_keeps_both_and_into_the_same_folder_does_nothing() {
        let (_t, tree, to) = tree();
        fs::write(to.join("a.txt"), "mine").unwrap();
        done(start_move(vec![s(tree.join("a.txt"))], s(&to)).wait());
        assert_eq!(fs::read_to_string(to.join("a.txt")).unwrap(), "mine");
        assert_eq!(fs::read_to_string(to.join("a (2).txt")).unwrap(), "aa");
        assert!(!tree.join("a.txt").exists());
        let (made, failures) = done(start_move(vec![s(to.join("a.txt"))], s(&to)).wait());
        assert!(made.is_empty() && failures.is_empty() && to.join("a.txt").exists());
    }

    #[test]
    fn a_move_between_storages_takes_the_source_away() {
        let (_t, tree, to) = tree();
        let mut failures = Vec::new();
        assert!(copy_across(&tree, &to.join("tree"), true, &State::default(), &mut failures).is_ok());
        assert!(failures.is_empty() && !tree.exists());
        assert_eq!(fs::read_to_string(to.join("tree/sub/b.txt")).unwrap(), "bbb");
    }

    #[test]
    fn a_move_between_storages_that_fails_leaves_the_source_whole() {
        let (_t, tree, to) = tree();
        // a socket can be neither read nor copied
        let _socket = std::os::unix::net::UnixListener::bind(tree.join("sub/s")).unwrap();
        assert!(copy_across(&tree, &to.join("tree"), true, &State::default(), &mut Vec::new()).is_err());
        assert!(tree.join("a.txt").exists() && tree.join("sub/b.txt").exists() && !to.join("tree").exists());
        // a copy brings the rest and tells
        let (made, failures) = done(start_copy(vec![s(&tree)], s(&to)).wait());
        assert_eq!((made.len(), failures.len()), (1, 1));
        assert!(to.join("tree/sub/b.txt").exists());
    }

    #[test]
    fn a_target_that_is_there_already_survives_a_failed_copy() {
        let (_t, tree, to) = tree();
        for name in ["a.txt", "sub"] {
            fs::write(to.join(name), "mine").unwrap();
            assert!(copy_across(&tree.join(name), &to.join(name), true, &State::default(), &mut Vec::new()).is_err());
            assert_eq!(fs::read_to_string(to.join(name)).unwrap(), "mine");
            assert!(tree.join(name).exists());
        }
    }

    #[test]
    fn a_cancelled_copy_leaves_nothing_behind() {
        let (_t, tree, to) = tree();
        let job = Job { state: Default::default() };
        job.cancel();
        assert_eq!(transfer(std::slice::from_ref(&tree), &to, false, &job.state), JobOutcome::Cancelled);
        assert!(copy_file(&tree.join("a.txt"), &to.join("a.txt"), &fs::metadata(&tree).unwrap(), &job.state).is_err());
        assert_eq!(fs::read_dir(&to).unwrap().count(), 0);
    }

    #[test]
    fn deleting_a_link_leaves_what_it_leads_to() {
        let (t, tree, _) = tree();
        let link = t.path().join("link");
        std::os::unix::fs::symlink(&tree, &link).unwrap();
        remove(&link).unwrap();
        assert!(!is_there(&link) && tree.join("a.txt").exists());
    }

    #[test]
    fn a_new_name_is_checked_and_replaces_nothing() {
        let (_t, tree, _) = tree();
        let a = s(tree.join("a.txt"));
        assert!(matches!(rename(a.clone(), "sub".into()), Err(FsError::Exists { .. })));
        for bad in ["", "x/y", "..", "."] {
            assert!(matches!(rename(a.clone(), bad.into()), Err(FsError::InvalidName { .. })), "{bad:?}");
            assert!(matches!(create_folder(s(&tree), bad.into()), Err(FsError::InvalidName { .. })), "{bad:?}");
        }
        // only the case changes: on a disk that does not tell them apart the "other" file is this one
        assert_eq!(rename(a, "A.txt".into()).unwrap(), s(tree.join("A.txt")));
        assert!(matches!(create_folder(s(&tree), "sub".into()), Err(FsError::Exists { .. })));
    }
}
