//! One walk through the storages that answers what the start screen asks: how much there is of each kind, what is new, what
//! is large, and where the space goes.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::{Arc, Mutex, OnceLock};

use rayon::prelude::*;
use rf_core::entry::Entry;

use crate::kind::{self, FileKind};
use crate::{FileItem, ListOptions, SortColumn};

/// What a folder holds, everything below it included.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq, uniffi::Record)]
pub struct Contents {
    pub files: u64,
    pub folders: u64,
    pub bytes: u64,
}

impl Contents {
    fn add(&mut self, other: Contents) {
        self.files += other.files;
        self.folders += other.folders;
        self.bytes += other.bytes;
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct KindTotal {
    pub kind: FileKind,
    pub files: u64,
    pub bytes: u64,
}

pub(crate) struct Found {
    dir: Arc<Path>,
    entry: Entry,
}

impl Found {
    pub fn size(&self) -> u64 {
        self.entry.size
    }

    pub fn item(&self) -> FileItem {
        FileItem::new(&self.entry, self.dir.join(&*self.entry.name).display().to_string())
    }
}

#[derive(Default)]
struct Tree {
    /// The files somebody would look for: no hidden ones, none under a hidden folder.
    files: Vec<Found>,
    /// Every folder, hidden or not: its room is taken all the same.
    folders: HashMap<PathBuf, Contents>,
}

#[derive(Default)]
struct Shared {
    tree: OnceLock<Tree>,
    seen: AtomicU64,
    cancelled: AtomicBool,
}

/// A walk in the background. Its answers are there when it is done, all at once, and stay as they are: a new walk shows
/// what has changed since.
#[derive(uniffi::Object)]
pub struct Scan {
    shared: Arc<Shared>,
}

#[uniffi::export]
impl Scan {
    #[uniffi::constructor]
    pub fn start(roots: Vec<String>) -> Arc<Self> {
        let shared = Arc::new(Shared::default());
        let s = shared.clone();
        let thread = std::thread::Builder::new().name("rf-scan".into()).spawn(move || {
            let out = Mutex::new(Tree::default());
            for root in &roots {
                crate::walkers().install(|| walk(Path::new(root), 0, false, &out, &s));
            }
            s.tree.set(out.into_inner().unwrap()).ok();
        });
        if thread.is_err() {
            shared.tree.set(Tree::default()).ok();
        }
        Arc::new(Scan { shared })
    }

    pub fn is_done(&self) -> bool {
        self.shared.tree.get().is_some()
    }

    /// Files counted so far.
    pub fn seen(&self) -> u64 {
        self.shared.seen.load(Relaxed)
    }

    pub fn cancel(&self) {
        self.shared.cancelled.store(true, Relaxed);
    }

    /// How much there is of each kind; the kinds there is nothing of are left out.
    pub fn kinds(&self) -> Vec<KindTotal> {
        let mut totals: HashMap<FileKind, KindTotal> = HashMap::new();
        for f in self.files_found() {
            let kind = kind::of(&f.entry.ext);
            let t = totals.entry(kind).or_insert(KindTotal { kind, files: 0, bytes: 0 });
            t.files += 1;
            t.bytes += f.entry.size;
        }
        totals.into_values().collect()
    }

    /// The first `limit` files in the order of `options`, of one kind or of all.
    pub fn files(&self, kind: Option<FileKind>, options: ListOptions, limit: u32) -> Vec<FileItem> {
        let spec = options.spec();
        let mut files: Vec<&Found> = self.files_found().iter().filter(|f| kind.is_none_or(|k| kind::of(&f.entry.ext) == k)).collect();
        files.par_sort_unstable_by(|a, b| spec.compare(&a.entry, &b.entry).then_with(|| a.dir.cmp(&b.dir)));
        files.truncate(limit as usize);
        files.iter().map(|f| f.item()).collect()
    }

    /// What is in `path` now, the largest first, folders with the size the walk found for them.
    pub fn usage(&self, path: String) -> Result<Vec<FileItem>, crate::FsError> {
        let options = ListOptions { column: SortColumn::Size, ascending: false, show_hidden: true };
        let mut items = crate::list_folder(path, options)?;
        for item in items.iter_mut().filter(|i| i.is_dir) {
            item.size = self.contents(Path::new(&item.path)).bytes;
        }
        items.sort_by_key(|i| std::cmp::Reverse(i.size));
        Ok(items)
    }
}

impl Scan {
    pub(crate) fn files_found(&self) -> &[Found] {
        self.shared.tree.get().map_or(&[], |t| &t.files)
    }

    fn contents(&self, folder: &Path) -> Contents {
        self.shared.tree.get().and_then(|t| t.folders.get(folder)).copied().unwrap_or_default()
    }
}

impl Drop for Scan {
    fn drop(&mut self) {
        self.cancel();
    }
}

fn walk(dir: &Path, depth: usize, hidden: bool, out: &Mutex<Tree>, s: &Shared) -> Contents {
    let mut sum = Contents::default();
    if depth > crate::MAX_DEPTH || s.cancelled.load(Relaxed) {
        return sum;
    }
    // (what the system keeps from every app, Android/data, is missing in the sums)
    let Ok(inside) = std::fs::read_dir(dir) else { return sum };
    let paths: Vec<PathBuf> = inside.flatten().map(|e| e.path()).collect();
    let here: Arc<Path> = dir.into();
    let (mut files, mut below) = (Vec::new(), Vec::new());
    for (path, entry) in paths.par_iter().filter_map(|p| crate::entry(p).map(|e| (p, e))).collect::<Vec<_>>() {
        let hidden = hidden || entry.is_hidden();
        if entry.link {
            // it takes no room, and following it could go round in circles
        } else if entry.is_dir() {
            below.push((path, hidden));
        } else {
            sum.files += 1;
            sum.bytes += entry.size;
            if !hidden {
                files.push(Found { dir: here.clone(), entry });
            }
        }
    }
    s.seen.fetch_add(sum.files, Relaxed);
    sum.folders = below.len() as u64;
    out.lock().unwrap().files.append(&mut files);
    for c in below.par_iter().map(|(p, hidden)| walk(p, depth + 1, *hidden, out, s)).collect::<Vec<_>>() {
        sum.add(c);
    }
    out.lock().unwrap().folders.insert(dir.to_path_buf(), sum);
    sum
}

/// Counts what `paths` are and hold, for the details of a selection: the items themselves count too. Blocks.
#[uniffi::export]
pub fn measure(paths: Vec<String>) -> Contents {
    fn one(path: &Path, depth: usize) -> Contents {
        let Ok(meta) = std::fs::symlink_metadata(path) else { return Contents::default() };
        if !meta.is_dir() {
            return Contents { files: 1, folders: 0, bytes: if meta.is_file() { meta.len() } else { 0 } };
        }
        if depth > crate::MAX_DEPTH {
            return Contents { files: 0, folders: 1, bytes: 0 };
        }
        let inside: Vec<PathBuf> = std::fs::read_dir(path).map_or(Vec::new(), |d| d.flatten().map(|e| e.path()).collect());
        let mut sum = Contents { files: 0, folders: 1, bytes: 0 };
        for c in inside.par_iter().map(|p| one(p, depth + 1)).collect::<Vec<_>>() {
            sum.add(c);
        }
        sum
    }
    crate::walkers().install(|| {
        let mut sum = Contents::default();
        for p in &paths {
            sum.add(one(Path::new(p), 0));
        }
        sum
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    fn scanned(root: &Path) -> Arc<Scan> {
        let scan = Scan::start(vec![root.display().to_string()]);
        while !scan.is_done() {
            std::thread::sleep(std::time::Duration::from_millis(2));
        }
        scan
    }

    fn storage() -> tempfile::TempDir {
        let t = tempfile::tempdir().unwrap();
        for (path, size, day) in
            [("DCIM/a.jpg", 10, 3), ("DCIM/b.JPG", 30, 1), ("doc.pdf", 20, 2), (".cache/c.jpg", 500, 9), ("DCIM/.thumbs/d.jpg", 7, 8)]
        {
            let path = t.path().join(path);
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(&path, vec![0; size]).unwrap();
            let time = std::time::UNIX_EPOCH + std::time::Duration::from_secs(day * 86_400);
            fs::File::options().write(true).open(&path).unwrap().set_modified(time).unwrap();
        }
        std::os::unix::fs::symlink(t.path(), t.path().join("DCIM/loop")).unwrap();
        t
    }

    const NEWEST: ListOptions = ListOptions { column: SortColumn::Modified, ascending: false, show_hidden: false };

    #[test]
    fn a_scan_knows_the_kinds_and_leaves_hidden_files_out() {
        let t = storage();
        let scan = scanned(t.path());
        let mut kinds = scan.kinds();
        kinds.sort_by_key(|k| k.bytes);
        assert_eq!(kinds, [
            KindTotal { kind: FileKind::Document, files: 1, bytes: 20 },
            KindTotal { kind: FileKind::Image, files: 2, bytes: 40 },
        ]);
        let names = |kind, options, n| scan.files(kind, options, n).into_iter().map(|f| f.name).collect::<Vec<_>>();
        assert_eq!(names(None, NEWEST, 2), ["a.jpg", "doc.pdf"]);
        assert_eq!(names(Some(FileKind::Image), ListOptions { column: SortColumn::Size, ..NEWEST }, 9), ["b.JPG", "a.jpg"]);
        assert_eq!(scan.files(Some(FileKind::Document), NEWEST, 9)[0].path, t.path().join("doc.pdf").display().to_string());
    }

    #[test]
    fn usage_counts_hidden_files_and_puts_the_largest_first() {
        let t = storage();
        let scan = scanned(t.path());
        let usage = |p: &Path| scan.usage(p.display().to_string()).unwrap().into_iter().map(|i| (i.name, i.size)).collect::<Vec<_>>();
        assert_eq!(usage(t.path()), [(".cache".to_string(), 500), ("DCIM".into(), 47), ("doc.pdf".into(), 20)]);
        assert_eq!(usage(&t.path().join("DCIM"))[..2], [("b.JPG".to_string(), 30), ("a.jpg".into(), 10)]);
    }

    #[test]
    fn folders_deep_inside_one_another_do_not_end_the_app() {
        let t = tempfile::tempdir().unwrap();
        // (as deep as the system lets a path be, macOS' being the shorter one)
        let room = if cfg!(target_os = "macos") { 1000 } else { 4000 } - t.path().as_os_str().len();
        let deep = t.path().join(["a"; 2000][..room / 2 - 4].join("/"));
        fs::create_dir_all(&deep).unwrap();
        fs::write(t.path().join("top.txt"), "x").unwrap();
        let root = t.path().display().to_string();
        assert_eq!(scanned(t.path()).files(None, NEWEST, 9).len(), 1);
        assert!(measure(vec![root.clone()]).folders > 100);
        let to = tempfile::tempdir().unwrap();
        crate::start_copy(vec![root], to.path().display().to_string()).wait();
    }

    #[test]
    fn details_count_everything_below() {
        let t = storage();
        let paths = ["DCIM", "doc.pdf", "gone"].map(|p| t.path().join(p).display().to_string());
        // (the link is a file of no size)
        assert_eq!(measure(paths.to_vec()), Contents { files: 5, folders: 2, bytes: 67 });
    }
}
