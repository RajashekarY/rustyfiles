# Ferry: packing files on their way

Why Ferry packs what it sends, how, and what was measured. The wire format is in [nearby-protocol.md](nearby-protocol.md)
("Packed files"); the code is `crates/rf-nearby/src/pack.rs`.

## Why

Over Wi-Fi the network is the slow part: 20 to 50 MB/s, against about 300 MB/s for the rest of Ferry (reading, hashing,
encrypting and writing, on an Apple silicon Mac). Every byte that need not travel is time saved, as long as packing keeps up.

## What is done

1. **zstd, level 3.** It keeps up with any Wi-Fi and packs nearly as well as far slower levels.
2. **Only what gets smaller.** A sender tries 32 KiB at the start, the middle and the end of each large block (at level 1).
   When none gets at least 5 % smaller the block goes as it is, so photos, video, music and zip files cost next to nothing. It
   goes by the bytes and not by the file's extension: an APK holds parts that pack well and parts that do not.
3. **Blocks of at most 4 MiB that stand alone.** A transfer that broke off goes on at any byte, a damaged file is found by the
   same BLAKE3 of the plain bytes, and neither side holds more than a few blocks.
4. **On the thread that reads the file**, a few blocks ahead of the network, up to four files at once.
5. **Old versions are left alone.** The receiver says in its answer that it can unpack. A version from before this does not, and
   gets plain files; what it sends is taken plain. The protocol's version stays 1.
6. **The speed that is kept for a device counts the bytes that travelled**, not the files' sizes: a folder of text would
   otherwise promise a speed that a video never reaches.

## Safety

The other device may say anything. A block that claims more than 4 MiB, or that travels longer than it is, is refused; unpacking
writes into a buffer of the size claimed and stops there, so a small block cannot fill the memory; and the size offered
still bounds the file. The files are hashed after unpacking. Packing happens before encryption, so the amount of
traffic hints at how well a file packs; the content stays secret, and nothing secret of Ferry's shares a block with a file.

## Measured (2026-12-27, Apple silicon Mac, release build)

One thread, blocks of 4 MiB. Ratio, and MB/s of packing:

| | lz4 | zstd 1 | **zstd 3** | zstd 6 |
|---|---|---|---|---|
| source code (tar) | 1.94, 904 | 2.47, 836 | **2.74, 574** | 2.89, 215 |
| JSON | 1.99, 677 | 2.92, 628 | **3.82, 490** | 4.14, 175 |
| a native library | 1.89, 1122 | 2.46, 937 | **2.68, 617** | 2.81, 210 |
| an APK | 1.28, 1622 | 1.41, 1320 | **1.47, 730** | 1.49, 295 |
| pictures | 1.01 | 1.01 | **1.02** | 1.02 |
| WAV | 1.00 | 1.03 | **1.03** | 1.03 |

Whole transfers between two Ferry devices on that Mac, the median of three, through a relay that lets 35 MB/s pass (as Wi-Fi
would), and without it:

| | plain | packed | faster | faster with no limit |
|---|---|---|---|---|
| source code (68 MB tar) | 2.04 s | 0.76 s | **2.7 x** | 1.3 x |
| 1,697 source files (50 MB) | 1.58 s | 0.67 s | **2.4 x** | 1.2 x |
| JSON (13 MB) | 0.40 s | 0.12 s | **3.4 x** | 1.1 x |
| an APK (26 MB) | 0.77 s | 0.53 s | **1.5 x** | 1.4 x |
| pictures (6 MB) | 0.18 s | 0.18 s | 1.0 x | 1.0 x |

On a real network: from the same Mac to a Motorola Edge 50 Pro (Android 16), both on one home Wi-Fi that Ferry's speed test put at
27 to 30 MB/s:

| | plain | packed | |
|---|---|---|---|
| source code (68 MB tar), 3 runs each | 2.68, 2.28, 2.49 s | 1.02, 5.71, 1.10 s | **2.3 x** by the median |
| an APK (26 MB), once | 1.04 s | 0.82 s | 1.3 x |
| bytes that do not pack, as in a video (200 MB), once | 7.22 s | 6.61 s | the same, within what Wi-Fi varies |
| 1,697 source files (50 MB), once | 22.6 s | 22.9 s | nothing: see below |

The 5.71 s was one run of three and was not looked into; Wi-Fi varies that much at times.

## Many small files on a phone

There the network is not the slow part, and packing cannot help. Android's shared storage takes milliseconds for every question about a
file: the phone's own `cp -r` of those 1,697 files took 27 s. So the receiver asks as little as it can (`receive` in `transfer.rs`):

- A file's time is set while it is still open, not by opening each once more at the end (that was about 10 s of the 23).
- What an earlier attempt left is looked for only where one left something, not for every file.
- A folder is made once, not asked for with each of its files. No permission bits are set on Android: its shared storage has none.

On an Android 15 emulator the same folder went from 4.2 to 3.0 s. It was not measured again on the phone. A great many small files
still go faster as one archive.

## Looked at and left out

- **lz4**: packs faster than any network here needs, and less.
- **zstd 6 and up**: three times the work for a few percent, on a phone's battery.
- **One zstd stream for a whole file**: a little smaller, but a broken transfer could not go on in its middle.
- **Making photos or video smaller**: that would change the files. Ferry delivers what was sent, byte for byte.
- **A filter for WAV and other raw sound**: would help those alone, and few people send them.

## Changing something here

Measure again with real files, over a link as slow as Wi-Fi as well as without a limit, and keep three things true: photos do not
get slower, a version without packing still sends and receives, and a transfer goes on after breaking off
(`packed_files_arrive_whole_and_older_versions_get_them_plain` in `crates/rf-nearby/tests/loopback.rs`). Another way of packing gets
another name in `codecs`; the meaning of `zstd` stays as it is.
