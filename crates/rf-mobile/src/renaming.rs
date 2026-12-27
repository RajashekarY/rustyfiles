//! Renaming many items of one folder by a rule. The names are the desktop's (`rf_core::rename`): what a rule makes of each, and
//! the order in which two items can swap theirs.

use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::PathBuf;
use std::sync::Arc;

use rayon::prelude::*;
use rf_core::rename::{self, CaseKind, Mode, RenameItem, RenameSpec};

use crate::FsError;
use crate::job::Failure;
use crate::ops::{NAMING, move_to_free};

#[derive(Debug, Clone, Copy, uniffi::Enum)]
pub enum LetterCase {
    Lower,
    Upper,
    Title,
}

/// What the names become.
#[derive(Debug, Clone, uniffi::Enum)]
pub enum RenameRule {
    Replace { find: String, with: String, match_case: bool, regex: bool },
    /// `{n}` or `{n:03}` counts, `{name}` is the old name, `{date}` the day the item was changed.
    Pattern { pattern: String, start: i64 },
    Letters { case: LetterCase },
    Around { before: String, after: String },
}

impl From<RenameRule> for Mode {
    fn from(rule: RenameRule) -> Self {
        match rule {
            RenameRule::Replace { find, with, match_case, regex } => Mode::FindReplace { find, replace: with, case_insensitive: !match_case, regex },
            RenameRule::Pattern { pattern, start } => Mode::Pattern { pattern, start, step: 1 },
            RenameRule::Letters { case } => Mode::Case(match case {
                LetterCase::Lower => CaseKind::Lower,
                LetterCase::Upper => CaseKind::Upper,
                LetterCase::Title => CaseKind::Title,
            }),
            RenameRule::Around { before, after } => Mode::PrefixSuffix { prefix: before, suffix: after },
        }
    }
}

/// An item's name now and by the rule; `problem` says why it cannot have the new one.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NewName {
    pub old: String,
    pub new: String,
    pub problem: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct NamePair {
    pub from: String,
    pub to: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct Renamed {
    pub done: Vec<NamePair>,
    pub failures: Vec<Failure>,
}

/// The items to rename and the names beside them, read once: the preview follows every letter that is typed.
#[derive(uniffi::Object)]
pub struct Renaming {
    dir: PathBuf,
    items: Vec<RenameItem>,
    others: Vec<String>,
}

#[uniffi::export]
impl Renaming {
    /// `names` are items of the folder `dir`, in the order they are counted.
    #[uniffi::constructor]
    pub fn open(dir: String, names: Vec<String>) -> Result<Arc<Self>, FsError> {
        let dir = PathBuf::from(dir);
        let chosen: HashSet<&str> = names.iter().map(String::as_str).collect();
        let others = fs::read_dir(&dir)
            .map_err(|e| FsError::from_io(&dir, e))?
            .filter_map(|d| d.ok()?.file_name().into_string().ok())
            .filter(|n| !chosen.contains(n.as_str()))
            .collect();
        let items = names.par_iter().filter_map(|n| crate::entry(&dir.join(n))).map(|e| RenameItem::new(&*e.name, e.is_dir(), e.modified_ms)).collect();
        Ok(Arc::new(Renaming { dir, items, others }))
    }

    /// `whole`: the rule works on the extension too.
    pub fn preview(&self, rule: RenameRule, whole: bool) -> Vec<NewName> {
        let spec = RenameSpec { mode: rule.into(), include_ext: whole, existing: self.others.clone() };
        let new = rename::compute(&self.items, &spec);
        new.into_iter()
            .zip(&self.items)
            .map(|(new, item)| {
                let old = item.name.clone();
                match new {
                    Ok(new) => NewName { old, new, problem: None },
                    Err(e) => NewName { new: old.clone(), old, problem: Some(e.to_string()) },
                }
            })
            .collect()
    }

    /// Gives the names of `preview`; an item with a problem keeps its own.
    pub fn apply(&self, rule: RenameRule, whole: bool) -> Renamed {
        let new = self.preview(rule, whole).into_iter().filter(|n| n.problem.is_none());
        rename_all(self.dir.display().to_string(), new.map(|n| NamePair { from: n.old, to: n.new }).collect())
    }
}

/// Renames items of the folder `dir`; `pairs` the other way round undo it. Nothing that is there is ever replaced.
#[uniffi::export]
pub fn rename_all(dir: String, pairs: Vec<NamePair>) -> Renamed {
    let dir = PathBuf::from(dir);
    let pairs: Vec<(String, String)> = pairs.into_iter().map(|p| (p.from, p.to)).collect();
    // two items that swap their names pass through one of these
    let between = format!(".rf-rename-{}-", std::process::id());
    let steps = rename::plan(&pairs, |i| format!("{between}{i}.tmp"));

    let _naming = NAMING.lock();
    let mut waiting: HashMap<String, String> = HashMap::new();
    let mut result = Renamed { done: Vec::new(), failures: Vec::new() };
    for step in steps {
        let first = step.to.starts_with(&between);
        let second = step.from.starts_with(&between);
        let old = if second {
            // (its first half did not work: that was said already)
            let Some(old) = waiting.remove(&step.from) else { continue };
            old
        } else {
            step.from.clone()
        };
        match move_to_free(&dir.join(&step.from), &dir.join(&step.to)) {
            Ok(()) if first => drop(waiting.insert(step.to, old)),
            Ok(()) => result.done.push(NamePair { from: old, to: step.to }),
            Err(e) => {
                result.failures.push(Failure::new(&dir.join(&old), e));
                // not left under a name nobody would find it by
                if second && let Err(e) = move_to_free(&dir.join(&step.from), &dir.join(&old)) {
                    result.failures.push(Failure::new(&dir.join(&step.from), e));
                }
            }
        }
    }
    result
}

#[cfg(test)]
mod tests {
    use super::*;

    fn folder(files: &[&str]) -> tempfile::TempDir {
        let t = tempfile::tempdir().unwrap();
        for f in files {
            fs::write(t.path().join(f), f).unwrap();
        }
        t
    }

    fn open(t: &tempfile::TempDir, names: &[&str]) -> Arc<Renaming> {
        Renaming::open(t.path().display().to_string(), names.iter().map(|n| n.to_string()).collect()).unwrap()
    }

    fn content(t: &tempfile::TempDir, name: &str) -> String {
        fs::read_to_string(t.path().join(name)).unwrap()
    }

    fn pair(from: &str, to: &str) -> NamePair {
        NamePair { from: from.into(), to: to.into() }
    }

    #[test]
    fn photos_are_counted_in_their_order_and_the_way_back_works() {
        let t = folder(&["b.jpg", "a.jpg", "c.txt"]);
        let r = open(&t, &["b.jpg", "a.jpg"]);
        let rule = RenameRule::Pattern { pattern: "Trip {n:02}".into(), start: 1 };
        let done = r.apply(rule, false);
        assert!(done.failures.is_empty());
        assert_eq!(done.done, [pair("b.jpg", "Trip 01.jpg"), pair("a.jpg", "Trip 02.jpg")]);
        assert_eq!(content(&t, "Trip 01.jpg"), "b.jpg");

        let back = done.done.into_iter().map(|p| NamePair { from: p.to, to: p.from }).collect();
        assert_eq!(rename_all(t.path().display().to_string(), back).done.len(), 2);
        assert_eq!(content(&t, "a.jpg"), "a.jpg");
    }

    #[test]
    fn a_name_that_is_taken_is_a_problem_and_nothing_is_replaced() {
        let t = folder(&["a.txt", "b.txt", "x.txt"]);
        let r = open(&t, &["a.txt"]);
        let rule = || RenameRule::Replace { find: "A".into(), with: "x".into(), match_case: false, regex: false };
        assert!(r.preview(rule(), false)[0].problem.is_some());
        assert!(r.apply(rule(), false).done.is_empty());

        // also when it was taken after the names were read
        let renamed = rename_all(t.path().display().to_string(), vec![pair("a.txt", "b.txt")]);
        assert_eq!((renamed.done.len(), renamed.failures.len()), (0, 1));
        assert_eq!(content(&t, "b.txt"), "b.txt");
        assert_eq!(content(&t, "x.txt"), "x.txt");
    }

    #[test]
    fn two_items_swap_their_names() {
        let t = folder(&["a", "b"]);
        let dir = t.path().display().to_string();
        let renamed = rename_all(dir.clone(), vec![pair("a", "b"), pair("b", "a")]);
        assert!(renamed.failures.is_empty());
        assert_eq!((content(&t, "a"), content(&t, "b")), ("b".into(), "a".into()));

        // one that is gone meanwhile leaves the other where it can be found
        fs::remove_file(t.path().join("b")).unwrap();
        let renamed = rename_all(dir, vec![pair("a", "b"), pair("b", "a")]);
        assert_eq!((renamed.done, renamed.failures.len()), (vec![pair("a", "b")], 1));
        assert_eq!(fs::read_dir(t.path()).unwrap().count(), 1);
    }

    #[test]
    fn only_the_letters_change() {
        let t = folder(&["Photo.JPG"]);
        let done = open(&t, &["Photo.JPG"]).apply(RenameRule::Letters { case: LetterCase::Lower }, true);
        assert_eq!(done.done, [pair("Photo.JPG", "photo.jpg")]);
    }
}
