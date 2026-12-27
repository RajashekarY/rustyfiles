//! What kind of file a name stands for: its icon, and the group it is found under on the start screen.

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, uniffi::Enum)]
pub enum FileKind {
    Image,
    Video,
    Audio,
    Document,
    Code,
    Archive,
    App,
    Other,
}

/// `ext`: lower case, without the dot.
pub(crate) fn of(ext: &str) -> FileKind {
    use FileKind::*;
    match ext {
        "jpg" | "jpeg" | "png" | "gif" | "webp" | "bmp" | "heic" | "heif" | "avif" | "svg" | "tif" | "tiff" | "dng" | "ico" | "jxl" => Image,
        "mp4" | "m4v" | "mkv" | "webm" | "3gp" | "mov" | "avi" | "ts" | "mpg" | "mpeg" | "flv" | "wmv" | "ogv" => Video,
        "mp3" | "m4a" | "aac" | "flac" | "wav" | "ogg" | "opus" | "wma" | "mid" | "amr" | "aiff" => Audio,
        "pdf" | "txt" | "md" | "log" | "doc" | "docx" | "odt" | "rtf" | "epub" | "xls" | "xlsx" | "ods" | "csv" | "ppt" | "pptx" | "odp" => Document,
        "html" | "htm" | "css" | "js" | "json" | "xml" | "yaml" | "yml" | "toml" | "ini" | "conf" | "rs" | "kt" | "java" | "py" | "c" | "cpp"
        | "h" | "sh" | "sql" | "go" | "swift" | "gradle" | "properties" => Code,
        "zip" | "7z" | "rar" | "tar" | "gz" | "tgz" | "bz2" | "xz" | "zst" | "iso" => Archive,
        "apk" | "apks" | "xapk" | "apkm" => App,
        _ => Other,
    }
}
