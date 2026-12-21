//! Integer kernels shared by acquisition and the recording comparison service.
#![forbid(unsafe_code)]

use pyo3::exceptions::PyValueError;
use pyo3::prelude::*;

/// Signed little-endian PCM. Like array('h'), reject an incomplete sample,
/// but leave a partial final frame out of the analysis.
#[pyfunction]
fn frame_energies(py: Python<'_>, pcm: &[u8], samples: usize) -> PyResult<Vec<u64>> {
    if pcm.len() % 2 != 0 || !(1..=65536).contains(&samples) {
        return Err(PyValueError::new_err("invalid PCM frame"));
    }
    Ok(py.detach(|| {
        pcm.chunks_exact(2 * samples)
            .map(|frame| {
                frame
                    .chunks_exact(2)
                    .map(|p| {
                        let x = i32::from(i16::from_le_bytes([p[0], p[1]]));
                        (x * x) as u64
                    })
                    .sum()
            })
            .collect()
    }))
}

/// Sum Hamming distances on equal-length windows, choosing the first
/// minimum in ascending shift order. Keep the final score in Python.
#[pyfunction]
fn best_shift(py: Python<'_>, left: Vec<u32>, right: Vec<u32>, radius: i32) -> PyResult<i32> {
    let n = left.len().min(right.len());
    if !(0..=128).contains(&radius) || n <= radius as usize || left.len().max(right.len()) > 60000 {
        return Err(PyValueError::new_err("invalid fingerprint window"));
    }
    let width = n - radius as usize;
    Ok(py.detach(|| {
        let mut best = -radius;
        let mut minimum = u32::MAX;
        for shift in -radius..=radius {
            let i = shift.max(0) as usize;
            let j = (-shift).max(0) as usize;
            let cost: u32 = left[i..i + width]
                .iter()
                .zip(&right[j..j + width])
                .map(|(&a, &b)| (a ^ b).count_ones())
                .sum();
            if cost < minimum {
                minimum = cost;
                best = shift;
            }
        }
        best
    }))
}

/// Count unequal direction bits over exactly 'width' samples for every candidate lag.
/// Bit zero is the first analysed change (the caller already removed the edge).
#[pyfunction]
fn best_lag(
    py: Python<'_>,
    bits: &[u8],
    width: usize,
    first: usize,
    last: usize,
) -> PyResult<(usize, usize)> {
    let n = bits.len() * 8;
    if width == 0 || first > last || last > n || width > n - last {
        return Err(PyValueError::new_err("invalid lag window"));
    }
    Ok(py.detach(|| {
        let mut words = Vec::with_capacity(bits.len().div_ceil(8) + 1);
        for block in bits.chunks(8) {
            let mut word = [0; 8];
            word[..block.len()].copy_from_slice(block);
            words.push(u64::from_le_bytes(word));
        }
        words.push(0); // lookahead for a shift across the final word
        let full = width / 64;
        let mask = (1_u64 << (width % 64)) - 1;
        let mut best = (usize::MAX, first);
        for lag in first..=last {
            let shifted = &words[lag / 64..];
            let skip = lag % 64;
            let differences = |i: usize| {
                let b = if skip == 0 {
                    shifted[i]
                } else {
                    (shifted[i] >> skip) | (shifted[i + 1] << (64 - skip))
                };
                words[i] ^ b
            };
            let mut distance: usize = (0..full)
                .map(|i| differences(i).count_ones() as usize)
                .sum();
            if mask != 0 {
                distance += (differences(full) & mask).count_ones() as usize;
            }
            best = best.min((distance, lag));
        }
        best
    }))
}

/// Decode the two bit streams after the Chromaprint header. The Python side
/// checks the algorithm, declared length, diversity and recording policy.
#[pyfunction]
fn decode_words(py: Python<'_>, packed: &[u8], count: usize) -> PyResult<Vec<u32>> {
    let invalid = || PyValueError::new_err("invalid fingerprint");
    if !(320..=60000).contains(&count) || packed.len() > 256 * 1024 {
        return Err(invalid());
    }
    py.detach(|| {
        // Three-bit deltas end each word with zero. Every seven consumes
        // a further five bits from a byte-aligned stream after the deltas.
        let mut deltas = Vec::new();
        let mut zeros = 0;
        let mut extra_count = 0;
        let mut bits = 0_u16;
        let mut available = 0;
        'input: for &byte in packed {
            bits |= u16::from(byte) << available;
            available += 8;
            while available >= 3 {
                let delta = (bits & 7) as u8;
                deltas.push(delta);
                bits >>= 3;
                available -= 3;
                if delta == 0 {
                    zeros += 1;
                    if zeros == count {
                        break 'input;
                    }
                } else if delta == 7 {
                    extra_count += 1_usize;
                }
            }
        }
        let boundary = (3 * deltas.len()).div_ceil(8);
        if zeros != count || packed.len() != boundary + (5 * extra_count).div_ceil(8) {
            return Err(invalid());
        }
        let mut extra = packed[boundary..].iter();
        let mut result = Vec::with_capacity(count);
        let mut word = 0_u32;
        let mut bit = 0_u32;
        bits = 0;
        available = 0;
        for delta in deltas {
            if delta == 0 {
                result.push(word);
                bit = 0;
                continue;
            }
            bit += u32::from(delta);
            if delta == 7 {
                if available < 5 {
                    bits |= u16::from(*extra.next().ok_or_else(invalid)?) << available;
                    available += 8;
                }
                bit += u32::from(bits & 31);
                bits >>= 5;
                available -= 5;
            }
            if bit > 32 {
                return Err(invalid());
            }
            word ^= 1 << (bit - 1);
        }
        Ok(result)
    })
}

#[pymodule]
fn autplay_audio_native(module: &Bound<'_, PyModule>) -> PyResult<()> {
    module.add_function(wrap_pyfunction!(best_lag, module)?)?;
    module.add_function(wrap_pyfunction!(decode_words, module)?)?;
    module.add_function(wrap_pyfunction!(frame_energies, module)?)?;
    module.add_function(wrap_pyfunction!(best_shift, module)?)?;
    Ok(())
}
