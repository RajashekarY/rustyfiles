//! Reading a text file of any size and encoding, a line at a time (rf-core's textload, as on the desktop).

use std::path::Path;
use std::sync::Arc;

use rf_core::textload::TextFile;

use crate::FsError;

/// The most of one line that is shown: a file can be a single line of many megabytes.
const LONGEST: usize = 4_000;

/// The largest file that is opened here: every line's place is kept in memory. Larger ones are for another app.
const MAX_BYTES: u64 = 16 << 20;

#[derive(uniffi::Object)]
pub struct TextDoc {
    file: TextFile,
}

#[uniffi::export]
impl TextDoc {
    /// Opens the file and finds its lines. Blocks.
    #[uniffi::constructor]
    pub fn open(path: String) -> Result<Arc<Self>, FsError> {
        // (the core guesses old encodings the Turkish way unless it is told otherwise)
        rf_core::textload::set_locale_hint(None);
        let path = Path::new(&path);
        let file = TextFile::open(path).map_err(|e| FsError::from_io(path, e))?;
        if file.len() > MAX_BYTES {
            return Err(FsError::Other { path: path.display().to_string(), detail: "too large".into() });
        }
        file.index_all();
        Ok(Arc::new(TextDoc { file }))
    }

    pub fn line_count(&self) -> u32 {
        self.file.line_count().min(u32::MAX as usize) as u32
    }

    pub fn line(&self, i: u32) -> String {
        let mut line = self.file.line(i as usize).unwrap_or_default();
        if let Some((at, _)) = line.char_indices().nth(LONGEST) {
            line.truncate(at);
            line.push('…');
        }
        line
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lines_are_read_in_their_encoding_and_kept_short() {
        let t = tempfile::tempdir().unwrap();
        let path = t.path().join("a.txt");
        let open = |bytes: &[u8]| {
            std::fs::write(&path, bytes).unwrap();
            TextDoc::open(path.display().to_string()).unwrap()
        };
        let doc = open("one\r\nzwei ä\n".as_bytes());
        assert_eq!((doc.line_count(), doc.line(0), doc.line(1)), (2, "one".into(), "zwei ä".into()));
        let utf16: Vec<u8> = "\u{feff}hé\nx".encode_utf16().flat_map(u16::to_le_bytes).collect();
        assert_eq!(open(&utf16).line(0), "hé");
        assert_eq!(open("ä".repeat(10_000).as_bytes()).line(0).chars().count(), LONGEST + 1);
        assert_eq!(open(b"").line(0), "");
        std::fs::File::create(&path).unwrap().set_len(MAX_BYTES + 1).unwrap();
        assert!(TextDoc::open(path.display().to_string()).is_err());
    }
}
