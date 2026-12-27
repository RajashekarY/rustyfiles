//! Packing the files' bytes on their way (docs/nearby-protocol.md, "Packed files"; the measurements behind the numbers here are in
//! docs/ferry-compression.md). A file travels as blocks that stand alone, each packed only if that makes it smaller: a photo or a
//! video goes as it is, and a transfer that broke off goes on at any byte.

/// What `Answer::codecs` and `FileHeader::codec` call it.
pub const CODEC: &str = "zstd";
/// The most bytes of a file in one block: what the sender reads at a time, and what the receiver sets aside for one at most.
pub const BLOCK: usize = 4 << 20;
/// Level 3 packs several times faster than Wi-Fi sends; 6 took three times as long for a few percent.
const LEVEL: i32 = 3;
/// Before a large block is packed, this much of its start, middle and end is tried.
const SAMPLE: usize = 32 << 10;
/// Shorter than this there is nothing to gain.
const SHORTEST: usize = 128;

/// At least a twentieth smaller: less is not worth the other side's work.
fn is_gain(packed: usize, plain: usize) -> bool {
    packed < plain - plain / 20
}

/// `block` packed, or `None` when it is to travel as it is.
pub fn pack(block: &[u8]) -> Option<Vec<u8>> {
    if block.len() < SHORTEST {
        return None;
    }
    // (most of what people send is pictures and video: found out from a small part, they cost next to nothing)
    if block.len() > 8 * SAMPLE {
        let last = block.len() - SAMPLE;
        let shrinks = |at: usize| zstd::bulk::compress(&block[at..at + SAMPLE], 1).is_ok_and(|p| is_gain(p.len(), SAMPLE));
        if ![0, last / 2, last].into_iter().any(shrinks) {
            return None;
        }
    }
    zstd::bulk::compress(block, LEVEL).ok().filter(|p| is_gain(p.len(), block.len()))
}

/// The lengths before each block: of what travels, and of the file's bytes it holds. The same twice: it was not packed.
pub fn head(travels: usize, plain: usize) -> [u8; 8] {
    let mut head = [0; 8];
    head[..4].copy_from_slice(&(travels as u32).to_be_bytes());
    head[4..].copy_from_slice(&(plain as u32).to_be_bytes());
    head
}

/// [`head`] read again, from a device that may say anything: no block holds more than [`BLOCK`], or travels longer than it is.
pub fn read_head(head: [u8; 8]) -> anyhow::Result<(usize, usize)> {
    let [a, b, c, d, e, f, g, h] = head;
    let (travels, plain) = (u32::from_be_bytes([a, b, c, d]) as usize, u32::from_be_bytes([e, f, g, h]) as usize);
    anyhow::ensure!(travels > 0 && travels <= plain && plain <= BLOCK, "a block of {travels} bytes for {plain}");
    Ok((travels, plain))
}

/// The file's bytes in a block. It never makes more than `plain` of them, whatever the block holds.
pub fn unpack(block: Vec<u8>, plain: usize) -> anyhow::Result<Vec<u8>> {
    if block.len() == plain {
        return Ok(block);
    }
    let out = zstd::bulk::decompress(&block, plain)?;
    anyhow::ensure!(out.len() == plain, "a block held {} bytes instead of {plain}", out.len());
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn noise(len: usize) -> Vec<u8> {
        let mut x = 88172645463325252u64;
        std::iter::repeat_with(|| {
            x ^= x << 13;
            x ^= x >> 7;
            x ^= x << 17;
            x as u8
        })
        .take(len)
        .collect()
    }

    #[test]
    fn only_what_gets_smaller_is_packed() {
        let text = b"the same words again and again, ".repeat(100_000);
        let packed = pack(&text).unwrap();
        assert!(packed.len() < text.len() / 10);
        assert_eq!(unpack(packed, text.len()).unwrap(), text);
        assert!(pack(&noise(BLOCK)).is_none());
        assert!(pack(&noise(5_000)).is_none());
        assert!(pack(b"short").is_none());
        // text behind a picture is found
        let mut mixed = noise(BLOCK / 2);
        mixed.extend(&text[..BLOCK / 2]);
        assert!(pack(&mixed).is_some());
    }

    #[test]
    fn a_block_cannot_unpack_to_more_than_it_says() {
        let bomb = zstd::bulk::compress(&vec![0; 64 << 20], 3).unwrap();
        assert!(unpack(bomb.clone(), BLOCK).is_err());
        assert!(unpack(zstd::bulk::compress(&[7; 1000], 3).unwrap(), 2000).is_err());
        assert!(unpack(noise(100), 1000).is_err());
        for (travels, plain) in [(0, 0), (0, 5), (6, 5), (5, BLOCK + 1)] {
            assert!(read_head(head(travels, plain)).is_err(), "{travels} {plain}");
        }
        assert_eq!(read_head(head(5, BLOCK)).unwrap(), (5, BLOCK));
    }
}
