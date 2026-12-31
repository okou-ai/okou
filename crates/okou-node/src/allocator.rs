//! Direct `mmap`/`munmap` allocator wrapper for large allocations on macOS.
//!
//! macOS 27's `xzone_malloc` retains freed large allocations in its Deferred
//! Reclaim cache under low memory pressure and ignores
//! `malloc_zone_pressure_relief`. Routing `>= 128 KiB` Rust allocations
//! directly through anonymous `mmap`/`munmap` mirrors Linux glibc's
//! `M_MMAP_THRESHOLD = 128 KiB` in `main.rs`, releasing physical pages
//! immediately on drop while keeping small allocations on `std::alloc::System`.

use std::alloc::{GlobalAlloc, Layout, System};
use std::ptr;
use std::sync::atomic::{AtomicUsize, Ordering};

/// Allocations at or above this threshold bypass `libmalloc` when their
/// alignment fits within one OS page, matching Linux `M_MMAP_THRESHOLD`.
pub const MMAP_THRESHOLD: usize = 128 * 1024;

static PAGE_SIZE: AtomicUsize = AtomicUsize::new(0);

fn page_size() -> usize {
    let cached = PAGE_SIZE.load(Ordering::Relaxed);
    if cached != 0 {
        return cached;
    }
    // SAFETY: `sysconf(_SC_PAGESIZE)` is a read-only POSIX query that does not
    // allocate and returns a positive power-of-two OS page size.
    let raw = unsafe { libc::sysconf(libc::_SC_PAGESIZE) };
    let size = usize::try_from(raw)
        .ok()
        .filter(|&n| n.is_power_of_two())
        .unwrap_or(4096);
    PAGE_SIZE.store(size, Ordering::Relaxed);
    size
}

#[inline]
fn use_mmap(layout: Layout, page_size: usize) -> bool {
    layout.size() >= MMAP_THRESHOLD && layout.align() <= page_size
}

#[inline]
fn mapped_len(size: usize, page_size: usize) -> Option<usize> {
    debug_assert!(page_size.is_power_of_two());
    let mask = page_size - 1;
    size.checked_add(mask).map(|rounded| rounded & !mask)
}

unsafe fn mmap_anon(len: usize) -> *mut u8 {
    // SAFETY: Anonymous private mapping with `fd = -1` and `offset = 0` is
    // standard POSIX. The kernel returns a page-aligned zero-filled region or
    // `MAP_FAILED`.
    let ptr = unsafe {
        libc::mmap(
            ptr::null_mut(),
            len,
            libc::PROT_READ | libc::PROT_WRITE,
            libc::MAP_PRIVATE | libc::MAP_ANON,
            -1,
            0,
        )
    };
    if ptr == libc::MAP_FAILED {
        ptr::null_mut()
    } else {
        ptr.cast::<u8>()
    }
}

unsafe fn munmap_anon(ptr: *mut u8, len: usize) {
    // SAFETY: Callers only pass non-null pointers returned by `mmap_anon(len)`
    // for the matching `Layout`.
    unsafe {
        let _ = libc::munmap(ptr.cast::<libc::c_void>(), len);
    }
}

/// Global allocator wrapper that serves large Rust allocations via direct
/// anonymous `mmap`/`munmap` and delegates all other allocations to `System`.
pub struct MmapThresholdAllocator;

// SAFETY: Every `Layout` routes deterministically via `use_mmap(layout, page_size)`
// because `page_size()` is constant for the lifetime of the process. `mmap`
// guarantees page alignment (`>= layout.align()`), `MAP_ANON` guarantees zeroed
// pages for `alloc_zeroed`, `dealloc` matches `alloc`'s route, and `realloc`
// preserves the original allocation whenever a replacement allocation fails.
unsafe impl GlobalAlloc for MmapThresholdAllocator {
    unsafe fn alloc(&self, layout: Layout) -> *mut u8 {
        let ps = page_size();
        if !use_mmap(layout, ps) {
            // SAFETY: Forwarded with caller's invariants to `System`.
            return unsafe { System.alloc(layout) };
        }
        let Some(len) = mapped_len(layout.size(), ps) else {
            return ptr::null_mut();
        };
        // SAFETY: `len >= MMAP_THRESHOLD > 0` and is a multiple of `ps`.
        unsafe { mmap_anon(len) }
    }

    unsafe fn alloc_zeroed(&self, layout: Layout) -> *mut u8 {
        let ps = page_size();
        if !use_mmap(layout, ps) {
            // SAFETY: Forwarded with caller's invariants to `System`.
            return unsafe { System.alloc_zeroed(layout) };
        }
        let Some(len) = mapped_len(layout.size(), ps) else {
            return ptr::null_mut();
        };
        // SAFETY: `MAP_ANON` mappings are zero-filled by the kernel.
        unsafe { mmap_anon(len) }
    }

    unsafe fn dealloc(&self, ptr: *mut u8, layout: Layout) {
        let ps = page_size();
        if !use_mmap(layout, ps) {
            // SAFETY: `ptr` was allocated by `System` with `layout`.
            unsafe { System.dealloc(ptr, layout) };
            return;
        }
        if let Some(len) = mapped_len(layout.size(), ps) {
            // SAFETY: `ptr` was allocated by `mmap_anon(len)` with `layout`.
            unsafe { munmap_anon(ptr, len) };
        }
    }

    unsafe fn realloc(&self, ptr: *mut u8, layout: Layout, new_size: usize) -> *mut u8 {
        let ps = page_size();
        let old_mmap = use_mmap(layout, ps);
        let Ok(new_layout) = Layout::from_size_align(new_size, layout.align()) else {
            return ptr::null_mut();
        };
        let new_mmap = use_mmap(new_layout, ps);

        if !old_mmap && !new_mmap {
            // SAFETY: Both old and new layouts belong to `System`.
            return unsafe { System.realloc(ptr, layout, new_size) };
        }

        if old_mmap && new_mmap {
            let Some(old_len) = mapped_len(layout.size(), ps) else {
                return ptr::null_mut();
            };
            let Some(new_len) = mapped_len(new_size, ps) else {
                return ptr::null_mut();
            };
            if old_len == new_len {
                return ptr;
            }
            // SAFETY: `new_len >= MMAP_THRESHOLD > 0`.
            let new_ptr = unsafe { mmap_anon(new_len) };
            if new_ptr.is_null() {
                return ptr::null_mut();
            }
            let copy_len = layout.size().min(new_size);
            // SAFETY: `ptr` and `new_ptr` are distinct valid regions of at
            // least `copy_len` bytes.
            unsafe {
                ptr::copy_nonoverlapping(ptr, new_ptr, copy_len);
                munmap_anon(ptr, old_len);
            }
            return new_ptr;
        }

        // Crossing the threshold in either direction: allocate destination
        // first so the original pointer remains valid on OOM.
        // SAFETY: `new_layout` is valid (`new_size > 0` by `GlobalAlloc` contract).
        let new_ptr = unsafe { self.alloc(new_layout) };
        if new_ptr.is_null() {
            return ptr::null_mut();
        }
        let copy_len = layout.size().min(new_size);
        // SAFETY: `ptr` and `new_ptr` are non-overlapping valid allocations of
        // at least `copy_len` bytes; `ptr` is then freed via its original route.
        unsafe {
            ptr::copy_nonoverlapping(ptr, new_ptr, copy_len);
            self.dealloc(ptr, layout);
        }
        new_ptr
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn routing_and_page_rounding_boundaries() {
        let ps = page_size();
        assert!(ps.is_power_of_two() && ps >= 4096);

        let below = Layout::from_size_align(MMAP_THRESHOLD - 1, 8).unwrap();
        assert!(!use_mmap(below, ps));

        let at = Layout::from_size_align(MMAP_THRESHOLD, 8).unwrap();
        assert!(use_mmap(at, ps));

        let page_aligned = Layout::from_size_align(MMAP_THRESHOLD, ps).unwrap();
        assert!(use_mmap(page_aligned, ps));

        let over_aligned = Layout::from_size_align(MMAP_THRESHOLD * 2, ps * 2).unwrap();
        assert!(!use_mmap(over_aligned, ps));

        assert_eq!(mapped_len(MMAP_THRESHOLD, ps), Some(MMAP_THRESHOLD));
        assert_eq!(
            mapped_len(MMAP_THRESHOLD + 1, ps),
            Some(MMAP_THRESHOLD + ps)
        );
        assert_eq!(mapped_len(usize::MAX, ps), None);
    }

    #[test]
    fn alloc_zeroed_and_overaligned_round_trip() {
        let alloc = MmapThresholdAllocator;
        let ps = page_size();

        // Large zeroed mmap allocation.
        let large = Layout::from_size_align(MMAP_THRESHOLD + 137, 16).unwrap();
        // SAFETY: Layout is non-zero; pointer is checked non-null before slice access.
        unsafe {
            let ptr = alloc.alloc_zeroed(large);
            assert!(!ptr.is_null());
            assert_eq!((ptr as usize) % ps, 0);
            let slice = std::slice::from_raw_parts(ptr, large.size());
            assert!(slice.iter().all(|&b| b == 0));
            alloc.dealloc(ptr, large);
        }

        // Small zeroed System allocation.
        let small = Layout::from_size_align(1024, 8).unwrap();
        // SAFETY: Layout is non-zero; pointer is checked non-null before slice access.
        unsafe {
            let ptr = alloc.alloc_zeroed(small);
            assert!(!ptr.is_null());
            let slice = std::slice::from_raw_parts(ptr, small.size());
            assert!(slice.iter().all(|&b| b == 0));
            alloc.dealloc(ptr, small);
        }

        // Over-aligned allocation (> page_size) falls back to System cleanly.
        let over = Layout::from_size_align(MMAP_THRESHOLD * 2, ps * 2).unwrap();
        // SAFETY: Layout is non-zero; pointer is checked non-null before use.
        unsafe {
            let ptr = alloc.alloc(over);
            assert!(!ptr.is_null());
            assert_eq!((ptr as usize) % (ps * 2), 0);
            ptr::write_bytes(ptr, 0xAB, over.size());
            alloc.dealloc(ptr, over);
        }
    }

    #[test]
    fn realloc_preserves_bytes_across_all_threshold_transitions() {
        let alloc = MmapThresholdAllocator;
        let ps = page_size();

        // SAFETY: All layouts are non-zero, pointers are checked non-null, and
        // each allocation is freed with its current layout.
        unsafe {
            // 1. Small -> Small
            let l1 = Layout::from_size_align(16 * 1024, 8).unwrap();
            let p1 = alloc.alloc(l1);
            assert!(!p1.is_null());
            std::slice::from_raw_parts_mut(p1, l1.size())
                .iter_mut()
                .enumerate()
                .for_each(|(i, b)| *b = (i % 251) as u8);

            let l2 = Layout::from_size_align(64 * 1024, 8).unwrap();
            let p2 = alloc.realloc(p1, l1, l2.size());
            assert!(!p2.is_null());
            assert!(
                std::slice::from_raw_parts(p2, l1.size())
                    .iter()
                    .enumerate()
                    .all(|(i, &b)| b == (i % 251) as u8)
            );

            // 2. Small -> Large (crosses up into mmap)
            let l3 = Layout::from_size_align(MMAP_THRESHOLD + 123, 8).unwrap();
            let p3 = alloc.realloc(p2, l2, l3.size());
            assert!(!p3.is_null());
            assert_eq!((p3 as usize) % ps, 0);
            assert!(
                std::slice::from_raw_parts(p3, l1.size())
                    .iter()
                    .enumerate()
                    .all(|(i, &b)| b == (i % 251) as u8)
            );
            // Fill the tail with a second pattern to test large->large transitions.
            std::slice::from_raw_parts_mut(p3.add(l1.size()), l3.size() - l1.size()).fill(0x5C);

            // 3. Large -> Large within the same mapped page count (in-place no-op)
            let l4 = Layout::from_size_align(MMAP_THRESHOLD + 200, 8).unwrap();
            assert_eq!(mapped_len(l3.size(), ps), mapped_len(l4.size(), ps));
            let p4 = alloc.realloc(p3, l3, l4.size());
            assert_eq!(p4, p3);

            // 4. Large -> Large growing across pages
            let l5 = Layout::from_size_align(MMAP_THRESHOLD * 4, 8).unwrap();
            let p5 = alloc.realloc(p4, l4, l5.size());
            assert!(!p5.is_null());
            assert_eq!((p5 as usize) % ps, 0);
            assert!(
                std::slice::from_raw_parts(p5, l1.size())
                    .iter()
                    .enumerate()
                    .all(|(i, &b)| b == (i % 251) as u8)
            );
            assert!(
                std::slice::from_raw_parts(p5.add(l1.size()), l3.size() - l1.size())
                    .iter()
                    .all(|&b| b == 0x5C)
            );

            // 5. Large -> Large shrinking across pages
            let l6 = Layout::from_size_align(MMAP_THRESHOLD, 8).unwrap();
            let p6 = alloc.realloc(p5, l5, l6.size());
            assert!(!p6.is_null());
            assert!(
                std::slice::from_raw_parts(p6, l1.size())
                    .iter()
                    .enumerate()
                    .all(|(i, &b)| b == (i % 251) as u8)
            );

            // 6. Large -> Small (crosses down into System)
            let l7 = Layout::from_size_align(32 * 1024, 8).unwrap();
            let p7 = alloc.realloc(p6, l6, l7.size());
            assert!(!p7.is_null());
            assert!(
                std::slice::from_raw_parts(p7, l1.size())
                    .iter()
                    .enumerate()
                    .all(|(i, &b)| b == (i % 251) as u8)
            );
            assert!(
                std::slice::from_raw_parts(p7.add(l1.size()), l7.size() - l1.size())
                    .iter()
                    .all(|&b| b == 0x5C)
            );

            alloc.dealloc(p7, l7);
        }
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn large_mmap_allocations_release_physical_footprint_on_dealloc() {
        fn phys_footprint() -> u64 {
            let mut info: libc::rusage_info_v4 = unsafe { std::mem::zeroed() };
            // SAFETY: `info` is a properly sized `rusage_info_v4` buffer for `RUSAGE_INFO_V4`.
            let rc = unsafe {
                libc::proc_pid_rusage(
                    std::process::id() as libc::c_int,
                    libc::RUSAGE_INFO_V4,
                    (&raw mut info).cast::<libc::rusage_info_t>(),
                )
            };
            assert_eq!(rc, 0, "proc_pid_rusage failed");
            info.ri_phys_footprint
        }

        let alloc = MmapThresholdAllocator;
        let ps = page_size();
        let size = 16 * 1024 * 1024;
        let layout = Layout::from_size_align(size, 16).unwrap();

        let before = phys_footprint();
        let mut peak = before;
        for round in 0..4u8 {
            // SAFETY: Non-zero layout; pointer is checked non-null and freed with same layout.
            unsafe {
                let ptr = alloc.alloc(layout);
                assert!(!ptr.is_null());
                let mut offset = 0;
                while offset < size {
                    ptr::write_volatile(ptr.add(offset), round.wrapping_add(1));
                    offset += ps;
                }
                peak = peak.max(phys_footprint());
                alloc.dealloc(ptr, layout);
            }
        }
        let after = phys_footprint();

        assert!(
            peak >= before + 12 * 1024 * 1024,
            "expected touched 16 MiB mapping to raise physical footprint (before={before}, peak={peak})"
        );
        assert!(
            after <= before + 2 * 1024 * 1024,
            "expected munmap to release physical footprint (before={before}, after={after})"
        );
    }
}
