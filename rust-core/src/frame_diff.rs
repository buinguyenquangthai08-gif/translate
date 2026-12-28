use crate::models::FrameDiffResult;

/// Computes a 64-bit difference hash (dHash) from a 9x8 (72-byte) row-major grayscale buffer.
/// Each row has 9 pixels giving 8 horizontal gradient comparisons -> 8 * 8 = 64 bits.
pub fn compute_dhash(grayscale_9x8: &[u8]) -> Option<u64> {
    if grayscale_9x8.len() < 72 {
        return None;
    }
    let mut hash = 0u64;
    let mut bit = 0u32;
    for row in 0..8 {
        let base = row * 9;
        for col in 0..8 {
            let left = grayscale_9x8[base + col];
            let right = grayscale_9x8[base + col + 1];
            if left > right {
                hash |= 1u64 << bit;
            }
            bit += 1;
        }
    }
    Some(hash)
}

#[inline]
pub fn hamming_distance(a: u64, b: u64) -> u32 {
    (a ^ b).count_ones()
}

pub fn check_frame_diff(
    prev_hash: Option<u64>,
    grayscale_9x8: &[u8],
    threshold: u32,
) -> Option<FrameDiffResult> {
    let hash = compute_dhash(grayscale_9x8)?;
    match prev_hash {
        Some(prev) => {
            let distance = hamming_distance(prev, hash);
            Some(FrameDiffResult {
                hash,
                distance,
                changed: distance >= threshold,
            })
        }
        None => Some(FrameDiffResult {
            hash,
            distance: 64,
            changed: true,
        }),
    }
}
