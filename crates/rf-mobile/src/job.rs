//! Work that takes long (copying, extracting, compressing, deleting) on a thread of its own. The app asks for the progress
//! a few times a second instead of being called for every block written.

use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering::Relaxed};
use std::sync::{Arc, Mutex};

/// An item the job could not do.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Failure {
    pub path: String,
    pub detail: String,
}

impl Failure {
    pub(crate) fn new(path: &Path, detail: impl ToString) -> Self {
        Failure { path: path.display().to_string(), detail: detail.to_string() }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum JobOutcome {
    /// Done, but for `failures`; `made` are the items that are new on the disk, `notes` what else there is to know.
    Finished { made: Vec<String>, failures: Vec<Failure>, notes: Vec<String> },
    /// Stopped by `cancel`. What was done before stays, the item in work was taken away again.
    Cancelled,
    /// The archive is encrypted and no password, or a wrong one, was given. Nothing was written.
    PasswordNeeded,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct JobProgress {
    pub done_bytes: u64,
    /// 0 as long as it is not known.
    pub total_bytes: u64,
    /// The name of the item in work.
    pub current: String,
}

#[derive(Default)]
pub(crate) struct State {
    pub done: AtomicU64,
    pub total: AtomicU64,
    current: Mutex<String>,
    cancelled: AtomicBool,
    outcome: Mutex<Option<JobOutcome>>,
}

impl State {
    pub fn is_cancelled(&self) -> bool {
        self.cancelled.load(Relaxed)
    }

    pub fn working_on(&self, name: &str) {
        name.clone_into(&mut self.current.lock().unwrap());
    }
}

#[derive(uniffi::Object)]
pub struct Job {
    pub(crate) state: Arc<State>,
}

impl Job {
    pub(crate) fn start(work: impl FnOnce(&State) -> JobOutcome + Send + 'static) -> Arc<Job> {
        let state = Arc::new(State::default());
        let on_thread = state.clone();
        let thread = std::thread::Builder::new().name("rf-job".into()).stack_size(crate::DEEP).spawn(move || {
            // a panic (a damaged archive, say) has to end the job too: without an outcome the app would wait for ever
            let outcome = catch_unwind(AssertUnwindSafe(|| work(&on_thread)))
                .unwrap_or_else(|_| failed(Path::new(""), "internal error"));
            *on_thread.outcome.lock().unwrap() = Some(outcome);
        });
        if let Err(e) = thread {
            *state.outcome.lock().unwrap() = Some(failed(Path::new(""), e));
        }
        Arc::new(Job { state })
    }
}

/// The whole job came to nothing.
pub(crate) fn failed(path: &Path, detail: impl ToString) -> JobOutcome {
    JobOutcome::Finished { made: Vec::new(), failures: vec![Failure::new(path, detail)], notes: Vec::new() }
}

pub(crate) fn finished(made: Vec<PathBuf>, failures: Vec<Failure>) -> JobOutcome {
    JobOutcome::Finished { made: made.iter().map(|p| p.display().to_string()).collect(), failures, notes: Vec::new() }
}

#[uniffi::export]
impl Job {
    pub fn progress(&self) -> JobProgress {
        JobProgress {
            done_bytes: self.state.done.load(Relaxed),
            total_bytes: self.state.total.load(Relaxed),
            current: self.state.current.lock().unwrap().clone(),
        }
    }

    /// `None` while the job runs.
    pub fn outcome(&self) -> Option<JobOutcome> {
        self.state.outcome.lock().unwrap().clone()
    }

    /// Asks the job to stop; `outcome` says when it has.
    pub fn cancel(&self) {
        self.state.cancelled.store(true, Relaxed);
    }
}

#[cfg(test)]
impl Job {
    pub(crate) fn wait(&self) -> JobOutcome {
        loop {
            if let Some(o) = self.outcome() {
                return o;
            }
            std::thread::sleep(std::time::Duration::from_millis(2));
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_panic_ends_the_job_with_a_failure() {
        let outcome = Job::start(|_| panic!("on purpose")).wait();
        assert!(matches!(outcome, JobOutcome::Finished { failures, .. } if failures.len() == 1));
    }
}
