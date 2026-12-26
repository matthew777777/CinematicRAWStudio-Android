# Same-directory lossless CRAW conversion

This document describes the Android app's source-preserving conversion of an existing capture to CRAW Dense (codec 5). It is a file-conversion workflow, not a camera recording mode and not a creative render/export. The operation creates a new file beside the source and leaves the original intact.

Captures that are already Dense or Dense+ are not offered. Releases before 0.3.0 wrote Compact (codec 4); those files still open, but codec 4 is deprecated in the shared format registry. For current codec recommendations, consult the [Spec codec guide](https://github.com/matthew777777/CinematicRAWStudio-Spec/blob/main/BENCHMARKS.md).

The vendored Encoder and Decoder commits are listed in [`third_party/craw/SOURCE.md`](../third_party/craw/SOURCE.md). `python3 tools/verify_craw_sources.py` checks the file hashes; `tools/sync_craw.sh DECODER ENCODER` refreshes the snapshot.

## User flow

Long-press a Library capture → **Convert to CRAW Dense**, or Library Options → **Convert Captures to CRAW Dense** for multiple captures.

The conversion writes a unique temporary sibling and publishes a `take.dense.craw` file in the same source directory. Existing outputs get a numeric suffix; source files are not overwritten. If source-folder write permission is missing, the app requests that folder and checks it actually contains the source document. It never silently exports to a different directory. A provider must support seekable files and renaming the temporary sibling.

The job runs in the existing foreground export queue, supports cancellation, persists partial-output locations, and appears in Exports. Grades and timeline trims are not baked into the RAW copy. Saved per-source grades are copied to the new URI.

The native adapter follows the container algorithm of the CRAW libraries. It encodes codec 5 and retains original lossless frame payloads when those are already smaller. Therefore a Dense archive can contain mixed codecs, intentionally, and may not shrink every capture. Already-Dense frames are copied. The original META/frame JSON, indices/timestamps, opaque chunk flags, audio, IMU, lens shading and unknown ancillary payloads are preserved; the container index/trailer is rebuilt.

## Verification and optional original removal

Before declaring success the app reopens the published file, checks the complete container/index/trailer and CRCs, compares every decoded RAW sample and frame format, compares frame metadata/prefixes/timestamps, and compares every ancillary chunk byte-for-byte. Recovered/incomplete sources, corrupt data, existing non-empty destinations and source/output aliases are rejected.

A completed verification record is persisted. When the queue is idle the app asks whether to **Keep Original** or **Delete Original Balanced/Live/etc.** There is no automatic source deletion. Dismissal keeps the original. The dialog reports both file sizes, including cases with no size reduction.

After explicit deletion confirmation the app rechecks the actual original and Dense files again. Only then does it preserve grade data, record durable source-URI/document-ID replacement mappings and remove the original. Existing saved/in-memory project links resolve to the Dense copy. Canceled/failed verification keeps the original; failed deletion keeps both files. Restarting the app retains a pending decision. Completed outputs are not deleted by clearing/removing export history.

SAF content URIs are normalized through the granted parent for background/restarted access. The deletion operation uses the original file, not its replacement alias. Publication and original removal refresh the Library.

## RAW Lite captures

RAW Lite (`..._LITE.craw`, [SPEC section 2.3](https://github.com/matthew777777/CinematicRAWStudio-Spec/blob/main/SPEC.md)) holds HEVC pictures instead of CRAW frames. Opening such a capture, or converting it from the menu, runs the same job with one difference: the phone's HEVC decoder unpacks each picture (10-bit output is required) and the native code turns it back into RAW before encoding Dense. Metadata, audio, motion and lens data are copied exactly.

- The first decoder that supports the picture size in 10 bit is used, the video chip's before Android's own.
- A missing or late picture stops the job, because every later frame would be shifted.
- Each Dense frame is decoded again and compared, and the finished file's index and checksums are checked.
- The app never offers to delete a RAW Lite original: it is several times smaller than the converted file and the only exact copy of the recording.

`RawLiteDeviceTest` converts `Android/data/<app>/files/rawlite/take_LITE.craw` on a phone.

## Local checks

`python3 tests/compact/run.py` compiles the actual Android conversion adapter against the vendored encoder/decoder and tests all Bayer phases plus recorded RGB at 10/12/16-bit, source codecs 1–4, full RAW equality, preserved audio/IMU/shading/opaque chunks, corruption, valid-CRC sample/audio changes, recovered sources and overwrite/self-verification rejection. The source files must remain byte-identical.

JVM checks cover deletion eligibility, persistent verification records with >4 GB sizes, rejection of incomplete native reports, and replacement chains/cycles. Android test and release APKs are built locally; the SAF dialogs/background notification/deletion flow has not been manually exercised on a phone in this task. No user capture was converted or deleted by the development checks.
