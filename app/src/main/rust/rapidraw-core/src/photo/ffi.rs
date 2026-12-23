// SPDX-License-Identifier: AGPL-3.0-or-later
// C ABI of the photo module. Decoding runs on a thread of its own: some RAW decoders
// need more stack than an Android worker has, and a panic on a damaged file ends there.
use super::{Photo, embedded_jpeg};
use crate::render::{RapidRenderer, fail};
use rawler::rawsource::RawSource;
use std::io::Read;

fn isolated<T: Send>(work: impl FnOnce() -> Result<T, String> + Send) -> Result<T, String> {
    std::thread::scope(|scope| {
        std::thread::Builder::new()
            .name("RawPhoto".into())
            .stack_size(16 << 20)
            .spawn_scoped(scope, work)
            .map_err(|e| e.to_string())?
            .join()
            .unwrap_or_else(|_| Err("This RAW file is damaged or not supported".into()))
    })
}

/// Reads an open file, which stays the caller's. Files are mapped; pipes are read.
#[cfg(unix)]
fn source(fd: i32) -> Result<RawSource, String> {
    use std::os::fd::FromRawFd;
    let file = std::mem::ManuallyDrop::new(unsafe { std::fs::File::from_raw_fd(fd) });
    let length = file.metadata().map_err(|e| e.to_string())?;
    let path = format!("{}/{fd}", if cfg!(target_os = "macos") { "/dev/fd" } else { "/proc/self/fd" });
    let source = match length.is_file().then(|| RawSource::new(std::path::Path::new(&path))) {
        Some(Ok(source)) => source,
        _ => {
            let mut bytes = Vec::new();
            (&*file).read_to_end(&mut bytes).map_err(|e| format!("Cannot read the file: {e}"))?;
            RawSource::new_from_shared_vec(std::sync::Arc::new(bytes))
        }
    };
    if source.buf().len() < 64 { Err("This file is empty".into()) } else { Ok(source) }
}

/// Returns freed memory to the system at once; the allocator would keep it for reuse.
fn release_memory() {
    #[cfg(target_os = "android")]
    unsafe {
        unsafe extern "C" { fn mallopt(option: i32, value: i32) -> i32; }
        const M_PURGE: i32 = -101;
        mallopt(M_PURGE, 0);
    }
}

#[unsafe(no_mangle)]
pub extern "C" fn crs_photo_noise_removal(scale: u32) {
    super::hgf::set_noise_removal(scale);
}

#[unsafe(no_mangle)]
pub extern "C" fn crs_photo_open(fd: i32) -> *mut Photo {
    match isolated(|| Photo::open(&source(fd)?)) {
        Ok(photo) => Box::into_raw(Box::new(photo)),
        Err(error) => { fail(error); std::ptr::null_mut() }
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_photo_free(photo: *mut Photo) {
    if !photo.is_null() { drop(unsafe { Box::from_raw(photo) }); }
    release_memory();
}

/// [`super::Info`] as JSON; returns its length, or -1 when `capacity` is too small.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_photo_info(photo: *const Photo, output: *mut u8, capacity: usize) -> isize {
    if photo.is_null() || output.is_null() { return fail("Invalid photo".into()) as isize; }
    match serde_json::to_vec(&unsafe { &*photo }.info) {
        Ok(text) if text.len() <= capacity => {
            unsafe { std::ptr::copy_nonoverlapping(text.as_ptr(), output, text.len()); }
            text.len() as isize
        }
        Ok(_) => fail("Photo information is too long".into()) as isize,
        Err(error) => fail(error.to_string()) as isize,
    }
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_photo_size(photo: *const Photo, max_edge: u32, size: *mut u32) -> i32 {
    if photo.is_null() || size.is_null() { return fail("Invalid photo".into()); }
    let (width, height) = unsafe { &*photo }.size(max_edge as usize);
    unsafe { *size = width as u32; *size.add(1) = height as u32; }
    0
}

#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_photo_upload(photo: *const Photo, renderer: *mut RapidRenderer) -> i32 {
    if photo.is_null() || renderer.is_null() { return fail("Invalid photo".into()); }
    let (photo, renderer) = unsafe { (&*photo, &mut *renderer) };
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| renderer.upload_photo(photo)));
    match result.unwrap_or_else(|_| Err("This photo cannot be developed".into())) {
        Ok(()) => 0,
        Err(error) => fail(error),
    }
}

/// Where the camera's own JPEG is in the file: offset, width, height, EXIF orientation.
/// 1 when the file has none.
#[unsafe(no_mangle)]
pub unsafe extern "C" fn crs_photo_preview(fd: i32, min_edge: u32, output: *mut u64) -> i32 {
    if output.is_null() { return fail("Invalid preview output".into()); }
    match isolated(|| Ok(embedded_jpeg(&source(fd)?, min_edge as usize))) {
        Ok(Some(jpeg)) => {
            let values = [jpeg.offset as u64, jpeg.width as u64, jpeg.height as u64, jpeg.orientation as u64];
            unsafe { std::ptr::copy_nonoverlapping(values.as_ptr(), output, 4); }
            0
        }
        Ok(None) => 1,
        Err(error) => fail(error),
    }
}
