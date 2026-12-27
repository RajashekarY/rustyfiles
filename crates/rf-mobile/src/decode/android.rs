//! Android's own picture decoder (`AImageDecoder` of the NDK), called from here and not through Kotlin: the pixels are written
//! straight into our memory, not into Java's, which has far less room, and copied over.
//!
//! It came with Android 11 and the app runs on Android 8, so the library is asked for its functions when it runs.

use std::ffi::{CStr, c_int, c_void};
use std::fs::File;
use std::os::fd::AsRawFd;
use std::path::Path;
use std::sync::LazyLock;

use anyhow::ensure;

use super::Decoded;

const SUCCESS: c_int = 0;
/// The end of the file is missing; what there is of the picture was decoded.
const INCOMPLETE: c_int = -1;
const UNSUPPORTED_FORMAT: c_int = -9;
const RGBA_8888: i32 = 1;
const SRGB: i32 = 142_671_872;

/// `AImageDecoder`
#[repr(C)]
struct Raw {
    _private: [u8; 0],
}

struct Api {
    create_from_fd: unsafe extern "C" fn(c_int, *mut *mut Raw) -> c_int,
    delete: unsafe extern "C" fn(*mut Raw),
    set_format: unsafe extern "C" fn(*mut Raw, i32) -> c_int,
    set_unpremultiplied: unsafe extern "C" fn(*mut Raw, bool) -> c_int,
    set_data_space: unsafe extern "C" fn(*mut Raw, i32) -> c_int,
    compute_sampled_size: unsafe extern "C" fn(*const Raw, c_int, *mut i32, *mut i32) -> c_int,
    set_target_size: unsafe extern "C" fn(*mut Raw, i32, i32) -> c_int,
    decode_image: unsafe extern "C" fn(*mut Raw, *mut c_void, usize, usize) -> c_int,
}

static API: LazyLock<Option<Api>> = LazyLock::new(|| {
    // SAFETY: the name is a C string; the handle is never closed, so what is found in it stays valid.
    let library = unsafe { libc::dlopen(c"libjnigraphics.so".as_ptr(), libc::RTLD_NOW) };
    if library.is_null() {
        return None;
    }
    let find = |name: &CStr| {
        // SAFETY: `library` is open and `name` is a C string.
        let found = unsafe { libc::dlsym(library, name.as_ptr()) };
        (!found.is_null()).then_some(found)
    };
    // SAFETY: the types above are the ones the NDK's android/imagedecoder.h declares for these names.
    unsafe {
        use std::mem::transmute;
        Some(Api {
            create_from_fd: transmute::<*mut c_void, unsafe extern "C" fn(c_int, *mut *mut Raw) -> c_int>(find(c"AImageDecoder_createFromFd")?),
            delete: transmute::<*mut c_void, unsafe extern "C" fn(*mut Raw)>(find(c"AImageDecoder_delete")?),
            set_format: transmute::<*mut c_void, unsafe extern "C" fn(*mut Raw, i32) -> c_int>(find(c"AImageDecoder_setAndroidBitmapFormat")?),
            set_unpremultiplied: transmute::<*mut c_void, unsafe extern "C" fn(*mut Raw, bool) -> c_int>(find(
                c"AImageDecoder_setUnpremultipliedRequired",
            )?),
            set_data_space: transmute::<*mut c_void, unsafe extern "C" fn(*mut Raw, i32) -> c_int>(find(c"AImageDecoder_setDataSpace")?),
            compute_sampled_size: transmute::<*mut c_void, unsafe extern "C" fn(*const Raw, c_int, *mut i32, *mut i32) -> c_int>(find(
                c"AImageDecoder_computeSampledSize",
            )?),
            set_target_size: transmute::<*mut c_void, unsafe extern "C" fn(*mut Raw, i32, i32) -> c_int>(find(c"AImageDecoder_setTargetSize")?),
            decode_image: transmute::<*mut c_void, unsafe extern "C" fn(*mut Raw, *mut c_void, usize, usize) -> c_int>(find(
                c"AImageDecoder_decodeImage",
            )?),
        })
    }
});

pub fn is_there() -> bool {
    API.is_some()
}

struct Decoder {
    api: &'static Api,
    raw: *mut Raw,
    /// It reads from here for as long as it lives.
    _file: File,
}

impl Decoder {
    /// `None` where the system has no decoder for the file.
    fn open(path: &Path) -> anyhow::Result<Option<Self>> {
        let Some(api) = API.as_ref() else { return Ok(None) };
        let file = File::open(path)?;
        let mut raw = std::ptr::null_mut();
        // SAFETY: the file is open, and `raw` is written only on success.
        match unsafe { (api.create_from_fd)(file.as_raw_fd(), &mut raw) } {
            SUCCESS => Ok(Some(Decoder { api, raw, _file: file })),
            UNSUPPORTED_FORMAT => Ok(None),
            e => anyhow::bail!("the picture cannot be read ({e})"),
        }
    }

    /// Its size, turned as it is to be seen, when only every `sample`th pixel of a row and a column is taken.
    fn size(&self, sample: u32) -> anyhow::Result<(u32, u32)> {
        let (mut w, mut h) = (0, 0);
        // SAFETY: the decoder is alive, and the two numbers are ours.
        check(unsafe { (self.api.compute_sampled_size)(self.raw, sample as c_int, &mut w, &mut h) })?;
        Ok((w.try_into()?, h.try_into()?))
    }
}

impl Drop for Decoder {
    fn drop(&mut self) {
        // SAFETY: it was made by `create_from_fd` and is deleted once.
        unsafe { (self.api.delete)(self.raw) }
    }
}

fn check(code: c_int) -> anyhow::Result<()> {
    ensure!(code == SUCCESS, "the picture cannot be read ({code})");
    Ok(())
}

pub fn size(path: &Path) -> Option<(u32, u32)> {
    Decoder::open(path).ok()??.size(1).ok()
}

/// `None` where the system cannot read this kind of picture; see [`super::picture`].
pub fn picture(path: &Path, max: Option<u32>) -> anyhow::Result<Option<Decoded>> {
    let Some(decoder) = Decoder::open(path)? else { return Ok(None) };
    let (w, h) = decoder.size(1)?;
    // (never below the size that is wanted: the last step down is made by the encoder's filter, which looks better)
    let sample = max.map_or(1, |m| w.max(h) / m.max(1)).max(1);
    let (width, height) = decoder.size(sample)?;
    let mut rgba = vec![0; super::fits(width, height)?];
    let Decoder { api, raw, .. } = &decoder;
    // SAFETY: the decoder is alive. It writes `height` rows of `width` RGBA pixels, no padding between them: the length of `rgba`.
    let done = unsafe {
        check((api.set_format)(*raw, RGBA_8888))?;
        check((api.set_unpremultiplied)(*raw, true))?;
        check((api.set_data_space)(*raw, SRGB))?;
        check((api.set_target_size)(*raw, width.try_into()?, height.try_into()?))?;
        (api.decode_image)(*raw, rgba.as_mut_ptr().cast(), width as usize * 4, rgba.len())
    };
    // (half a picture is not passed off as a whole one)
    ensure!(done != INCOMPLETE, "the end of the picture is missing");
    check(done)?;
    Ok(Some(Decoded { width, height, rgba }))
}
