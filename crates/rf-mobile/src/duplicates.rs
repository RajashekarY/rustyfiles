//! Files with the same content. Each step looks only at what the one before left over, the cheapest first, as the desktop's
//! searches do: the size (the scan knows it, nothing is read), then a hash of the first 64 KB, then one of the whole file.
//! On a phone full of videos that is the difference between reading all of them and reading the few that can be the same.

use std::collections::HashMap;
use std::fs::File;
use std::hash::Hash;
use std::io::Read;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::{Arc, OnceLock};

use rayon::prelude::*;

use crate::scan::Scan;
use crate::{FileItem, JobProgress};

/// What the second step reads of each file.
const HEAD: u64 = 64 << 10;

/// Files with the same content, the oldest first: that one is most likely the original.
#[derive(Debug, Clone, uniffi::Record)]
pub struct DuplicateGroup {
    pub files: Vec<FileItem>,
}

#[derive(Default)]
struct Shared {
    groups: OnceLock<Vec<Vec<FileItem>>>,
    done: AtomicU64,
    total: AtomicU64,
    cancelled: AtomicBool,
}

/// A search in the background among the files a scan has found.
#[derive(uniffi::Object)]
pub struct Duplicates {
    shared: Arc<Shared>,
}

#[uniffi::export]
impl Duplicates {
    #[uniffi::constructor]
    pub fn start(scan: Arc<Scan>) -> Arc<Self> {
        let shared = Arc::new(Shared::default());
        let s = shared.clone();
        let thread = std::thread::Builder::new().name("rf-duplicates".into()).spawn(move || {
            let groups = crate::walkers().install(|| find(&scan, &s));
            s.groups.set(groups).ok();
        });
        if thread.is_err() {
            shared.groups.set(Vec::new()).ok();
        }
        Arc::new(Duplicates { shared })
    }

    pub fn is_done(&self) -> bool {
        self.shared.groups.get().is_some()
    }

    /// The bytes read, of those that have to be as far as is known: the last step adds its own.
    pub fn progress(&self) -> JobProgress {
        JobProgress { done_bytes: self.shared.done.load(Relaxed), total_bytes: self.shared.total.load(Relaxed), current: String::new() }
    }

    pub fn cancel(&self) {
        self.shared.cancelled.store(true, Relaxed);
    }

    /// The groups, those that waste the most space first. Files that were deleted or changed since are left out: what is said
    /// to be a copy here may be deleted for it. Blocks on the disk.
    pub fn groups(&self) -> Vec<DuplicateGroup> {
        let found = self.shared.groups.get().map_or(&[][..], Vec::as_slice);
        crate::walkers().install(|| {
            found
                .par_iter()
                .map(|g| g.iter().filter(|f| is_as_found(f)).cloned().collect::<Vec<_>>())
                .filter(|files| files.len() > 1)
                .map(|files| DuplicateGroup { files })
                .collect()
        })
    }
}

impl Drop for Duplicates {
    fn drop(&mut self) {
        self.cancel();
    }
}

fn is_as_found(file: &FileItem) -> bool {
    crate::entry(Path::new(&file.path)).is_some_and(|now| !now.is_dir() && now.size == file.size && now.modified_ms == file.modified_ms)
}

fn find(scan: &Scan, s: &Shared) -> Vec<Vec<FileItem>> {
    // (empty files are all the same, and waste nothing)
    let sizes = split(scan.files_found().iter().filter(|f| f.size() > 0).map(|f| (f.size(), f)));
    let same_size: Vec<Vec<FileItem>> = sizes.into_iter().map(|g| g.into_iter().map(|f| f.item()).collect()).collect();
    let same_start = narrow(same_size, HEAD, s);
    let (small, large): (Vec<_>, Vec<_>) = same_start.into_iter().partition(|g| g[0].size <= HEAD);
    let mut groups = small;
    groups.extend(narrow(large, u64::MAX, s));
    if s.cancelled.load(Relaxed) {
        return Vec::new();
    }
    for g in &mut groups {
        g.sort_by(|a, b| (a.modified_ms, a.path.len(), &a.path).cmp(&(b.modified_ms, b.path.len(), &b.path)));
    }
    groups.sort_by_cached_key(|g| (std::cmp::Reverse(g[0].size * (g.len() as u64 - 1)), g[0].path.clone()));
    groups
}

/// The groups split further by a hash of the first `limit` bytes of their files.
fn narrow(groups: Vec<Vec<FileItem>>, limit: u64, s: &Shared) -> Vec<Vec<FileItem>> {
    s.total.fetch_add(groups.iter().flatten().map(|f| f.size.min(limit)).sum(), Relaxed);
    groups
        .into_par_iter()
        .flat_map_iter(|g| {
            let hashes: Vec<_> = g.par_iter().map(|f| hash(f, limit, s)).collect();
            split(hashes.into_iter().zip(g).filter_map(|(h, f)| Some((h?, f))))
        })
        .collect()
}

/// The items with the same key together; an item alone with its key has no copy.
fn split<K: Eq + Hash, T>(keyed: impl Iterator<Item = (K, T)>) -> Vec<Vec<T>> {
    let mut groups: HashMap<K, Vec<T>> = HashMap::new();
    for (key, item) in keyed {
        groups.entry(key).or_default().push(item);
    }
    groups.into_values().filter(|g| g.len() > 1).collect()
}

/// `None` for a file that cannot be read, or that is shorter than it was: it is no copy of anything then.
fn hash(file: &FileItem, limit: u64, s: &Shared) -> Option<blake3::Hash> {
    let want = file.size.min(limit);
    let mut input = File::open(&file.path).ok()?.take(want);
    let mut hasher = blake3::Hasher::new();
    let mut buffer = vec![0; want.min(256 << 10) as usize];
    loop {
        if s.cancelled.load(Relaxed) {
            return None;
        }
        match input.read(&mut buffer).ok()? {
            0 => break,
            n => {
                hasher.update(&buffer[..n]);
                s.done.fetch_add(n as u64, Relaxed);
            }
        }
    }
    (hasher.count() == want).then(|| hasher.finalize())
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::time::Duration;

    fn wait(done: impl Fn() -> bool) {
        while !done() {
            std::thread::sleep(Duration::from_millis(2));
        }
    }

    fn write(path: &Path, bytes: &[u8], day: u64) {
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(path, bytes).unwrap();
        let time = std::time::UNIX_EPOCH + Duration::from_secs(day * 86_400);
        File::options().write(true).open(path).unwrap().set_modified(time).unwrap();
    }

    fn names(d: &Duplicates) -> Vec<Vec<String>> {
        d.groups().into_iter().map(|g| g.files.into_iter().map(|f| f.name).collect()).collect()
    }

    #[test]
    fn only_files_with_the_same_content_are_together_the_oldest_first() {
        let t = tempfile::tempdir().unwrap();
        let big = vec![7u8; 200_000];
        // the same size and the same start, but not the same end
        let mut nearly = big.clone();
        nearly[199_999] = 8;
        write(&t.path().join("copy/video.mp4"), &big, 5);
        write(&t.path().join("video (original).mp4"), &big, 2);
        write(&t.path().join("nearly.mp4"), &nearly, 1);
        write(&t.path().join("a.txt"), b"hello", 1);
        write(&t.path().join("b.txt"), b"hello", 2);
        write(&t.path().join("c.txt"), b"world", 3);
        write(&t.path().join("empty1"), b"", 1);
        write(&t.path().join("empty2"), b"", 1);
        // what is hidden, the trash above all, is nobody's copy
        write(&t.path().join(".trash/a.txt"), b"hello", 1);

        let scan = Scan::start(vec![t.path().display().to_string()]);
        wait(|| scan.is_done());
        let d = Duplicates::start(scan);
        wait(|| d.is_done());
        assert_eq!(names(&d), [["video (original).mp4", "video.mp4"], ["a.txt", "b.txt"]]);
        let p = d.progress();
        assert_eq!(p.done_bytes, p.total_bytes);

        // a copy that was changed or deleted since is none any more
        write(&t.path().join("b.txt"), b"hallo", 9);
        assert_eq!(names(&d), [["video (original).mp4", "video.mp4"]]);
        fs::remove_file(t.path().join("copy/video.mp4")).unwrap();
        assert!(names(&d).is_empty());
    }
}
