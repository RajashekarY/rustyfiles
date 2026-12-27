//! Searching a folder and every folder under it by name: every word has to be in the name, `*` and `?` make a pattern, and
//! `ext:pdf,docx` asks for extensions (rf-core's namefilter, as on the desktop).

use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering::Relaxed};
use std::sync::{Arc, Mutex};

use rayon::prelude::*;
use rf_core::entry::{contains_ignore_case, matches_patterns};
use rf_core::namefilter::NameFilter;

use crate::FileItem;

/// The most hits a search keeps: more than anybody scrolls through on a phone.
const MAX_HITS: usize = 5_000;

#[derive(Default)]
struct Shared {
    hits: Mutex<Vec<FileItem>>,
    done: AtomicBool,
    cancelled: AtomicBool,
}

/// A search running in the background; it stops when it is cancelled.
#[derive(uniffi::Object)]
pub struct SearchJob {
    shared: Arc<Shared>,
}

#[uniffi::export]
impl SearchJob {
    /// Looks under `root` for names matching `query`; hidden items (a leading dot) only with `show_hidden`.
    #[uniffi::constructor]
    pub fn start(root: String, query: String, show_hidden: bool) -> Arc<Self> {
        let shared = Arc::new(Shared::default());
        let s = shared.clone();
        let thread = std::thread::Builder::new().name("rf-search".into()).spawn(move || {
            let filter = rf_core::namefilter::parse(&query);
            if filter != NameFilter::default() {
                crate::walkers().install(|| walk(Path::new(&root), 0, &filter, show_hidden, &s));
            }
            s.done.store(true, Relaxed);
        });
        if thread.is_err() {
            shared.done.store(true, Relaxed);
        }
        Arc::new(SearchJob { shared })
    }

    /// Everything found so far, in no order.
    pub fn hits(&self) -> Vec<FileItem> {
        self.shared.hits.lock().unwrap().clone()
    }

    pub fn is_done(&self) -> bool {
        self.shared.done.load(Relaxed)
    }

    pub fn cancel(&self) {
        self.shared.cancelled.store(true, Relaxed);
    }
}

impl Drop for SearchJob {
    fn drop(&mut self) {
        self.cancel();
    }
}

fn matches(f: &NameFilter, name: &str) -> bool {
    f.ext_ok(name)
        && if f.name.contains(['*', '?']) {
            matches_patterns(&f.name, name)
        } else {
            f.name.split_whitespace().all(|w| contains_ignore_case(name, w))
        }
}

fn walk(dir: &Path, depth: usize, filter: &NameFilter, show_hidden: bool, s: &Shared) {
    if depth > crate::MAX_DEPTH || s.cancelled.load(Relaxed) {
        return;
    }
    let Ok(inside) = std::fs::read_dir(dir) else { return };
    let mut below = Vec::new();
    for e in inside.flatten() {
        let name = e.file_name();
        let Some(name) = name.to_str() else { continue };
        if name == crate::trash::DIR || (!show_hidden && name.starts_with('.')) {
            continue;
        }
        let path = e.path();
        if matches(filter, name)
            && let Some(entry) = crate::entry(&path)
        {
            let mut hits = s.hits.lock().unwrap();
            if hits.len() >= MAX_HITS {
                s.cancelled.store(true, Relaxed);
                return;
            }
            hits.push(FileItem::new(&entry, path.display().to_string()));
        }
        // (a link to a folder is not one here: following it could go round in circles)
        if e.file_type().is_ok_and(|t| t.is_dir()) {
            below.push(path);
        }
    }
    below.par_iter().for_each(|d| walk(d, depth + 1, filter, show_hidden, s));
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn a_search_finds_words_patterns_and_extensions_below() {
        let t = tempfile::tempdir().unwrap();
        fs::create_dir_all(t.path().join("a/b")).unwrap();
        fs::create_dir_all(t.path().join(crate::trash::DIR)).unwrap();
        for f in ["Tax Report 2026.pdf", "a/report.txt", "a/b/photo.JPG", "a/.report", ".rustyfiles-trash/report"] {
            fs::write(t.path().join(f), "x").unwrap();
        }
        // round in a circle
        std::os::unix::fs::symlink(t.path(), t.path().join("a/loop")).unwrap();
        let find = |q: &str, hidden| {
            let job = SearchJob::start(t.path().display().to_string(), q.into(), hidden);
            while !job.is_done() {
                std::thread::sleep(std::time::Duration::from_millis(2));
            }
            let mut names: Vec<String> = job.hits().into_iter().map(|i| i.name).collect();
            names.sort();
            names
        };
        assert_eq!(find("report", false), ["Tax Report 2026.pdf", "report.txt"]);
        assert_eq!(find("2026 tax", false), ["Tax Report 2026.pdf"]);
        assert_eq!(find("report", true), [".report", "Tax Report 2026.pdf", "report.txt"]);
        assert_eq!(find("*.jpg", false), ["photo.JPG"]);
        assert_eq!(find("ext:jpg,txt", false), ["photo.JPG", "report.txt"]);
        assert!(find("  ", false).is_empty());
    }
}
