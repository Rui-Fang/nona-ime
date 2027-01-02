//! Lightweight persistent parallel-for pool (calling thread + worker threads).
//! Uses brief atomic spin-wait (~40us) between consecutive dispatches within one forward pass
//! to avoid Linux futex wake latency, then parks on Condvar with zero idle CPU.

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::atomic::{AtomicBool, AtomicPtr, AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};

struct Job {
    func: AtomicPtr<()>, // fn(*const (), usize, usize)
    ctx: AtomicPtr<()>,  // *const ()
    total: AtomicUsize,
    workers: AtomicUsize,
    gen: AtomicU64,
    remaining: AtomicUsize,
    sleepers: AtomicUsize,
    panicked: AtomicBool,
    mu: Mutex<()>,
    cv_start: Condvar,
    cv_done: Condvar,
}

struct JoinGuard<'a>(&'a Job);

impl Drop for JoinGuard<'_> {
    fn drop(&mut self) {
        let jb = self.0;
        if jb.remaining.load(Ordering::Acquire) == 0 {
            return;
        }
        for _ in 0..CALLER_SPIN_ITERS {
            if jb.remaining.load(Ordering::Acquire) == 0 {
                return;
            }
            std::hint::spin_loop();
        }
        if jb.remaining.load(Ordering::SeqCst) > 0 {
            let mut g = jb.mu.lock().unwrap_or_else(|e| e.into_inner());
            while jb.remaining.load(Ordering::SeqCst) > 0 {
                g = jb.cv_done.wait(g).unwrap_or_else(|e| e.into_inner());
            }
        }
    }
}

pub struct ParallelPool {
    job: Arc<Job>,
    num_threads: usize,
    dispatch_lock: Mutex<()>,
}

static GLOBAL_POOL: OnceLock<ParallelPool> = OnceLock::new();

pub fn global_pool() -> &'static ParallelPool {
    GLOBAL_POOL.get_or_init(|| {
        let cores = std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4);
        #[cfg(target_os = "android")]
        let num_threads = cores.clamp(1, 3);
        #[cfg(not(target_os = "android"))]
        let num_threads = cores.clamp(1, 4);
        ParallelPool::new(num_threads)
    })
}

#[cfg(target_os = "android")]
const WORKER_SPIN_ITERS: u32 = 400;
#[cfg(target_os = "android")]
const CALLER_SPIN_ITERS: u32 = 600;
#[cfg(not(target_os = "android"))]
const WORKER_SPIN_ITERS: u32 = 3000;
#[cfg(not(target_os = "android"))]
const CALLER_SPIN_ITERS: u32 = 4000;

impl ParallelPool {
    fn new(num_threads: usize) -> Self {
        let job = Arc::new(Job {
            func: AtomicPtr::new(std::ptr::null_mut()),
            ctx: AtomicPtr::new(std::ptr::null_mut()),
            total: AtomicUsize::new(0),
            workers: AtomicUsize::new(1),
            gen: AtomicU64::new(0),
            remaining: AtomicUsize::new(0),
            sleepers: AtomicUsize::new(0),
            panicked: AtomicBool::new(false),
            mu: Mutex::new(()),
            cv_start: Condvar::new(),
            cv_done: Condvar::new(),
        });

        let mut spawned = 1usize;
        for tid in 1..num_threads {
            let jb = Arc::clone(&job);
            let res = std::thread::Builder::new()
                .name(format!("nona-nn-{tid}"))
                .spawn(move || {
                    let mut last_gen = 0u64;
                    loop {
                        // Brief spin to catch the next GEMM dispatch in the same forward pass without futex syscall
                        let mut cur_gen = jb.gen.load(Ordering::Acquire);
                        if cur_gen == last_gen {
                            for _ in 0..WORKER_SPIN_ITERS {
                                std::hint::spin_loop();
                                cur_gen = jb.gen.load(Ordering::Acquire);
                                if cur_gen != last_gen {
                                    break;
                                }
                            }
                        }
                        if cur_gen == last_gen {
                            let mut guard = jb.mu.lock().unwrap_or_else(|e| e.into_inner());
                            jb.sleepers.fetch_add(1, Ordering::SeqCst);
                            while {
                                cur_gen = jb.gen.load(Ordering::SeqCst);
                                cur_gen == last_gen
                            } {
                                guard = jb.cv_start.wait(guard).unwrap_or_else(|e| e.into_inner());
                            }
                            jb.sleepers.fetch_sub(1, Ordering::SeqCst);
                        }
                        last_gen = cur_gen;

                        let func_ptr = jb.func.load(Ordering::Relaxed);
                        let ctx_ptr = jb.ctx.load(Ordering::Relaxed);
                        let total = jb.total.load(Ordering::Relaxed);
                        let workers = jb.workers.load(Ordering::Relaxed);

                        if tid < workers && !func_ptr.is_null() {
                            let chunk = (total + workers - 1) / workers;
                            let start = (tid * chunk).min(total);
                            let end = ((tid + 1) * chunk).min(total);
                            if start < end {
                                // SAFETY: Caller's `JoinGuard` waits until `remaining == 0` before dropping `ctx`,
                                // even on unwind. Catch worker panics so the worker never dies and deadlocks the pool.
                                let f: fn(*const (), usize, usize) =
                                    unsafe { std::mem::transmute(func_ptr) };
                                if catch_unwind(AssertUnwindSafe(|| f(ctx_ptr as *const (), start, end))).is_err() {
                                    jb.panicked.store(true, Ordering::Release);
                                }
                            }
                        }

                        if jb.remaining.fetch_sub(1, Ordering::SeqCst) == 1 {
                            let _g = jb.mu.lock().unwrap_or_else(|e| e.into_inner());
                            jb.cv_done.notify_one();
                        }
                    }
                });
            if res.is_ok() {
                spawned += 1;
            } else {
                // Stop spawning further workers so `tid` stays contiguous `1..spawned`
                break;
            }
        }

        Self {
            job,
            num_threads: spawned,
            dispatch_lock: Mutex::new(()),
        }
    }

    #[inline]
    pub fn num_threads(&self) -> usize {
        self.num_threads
    }

    /// Execute `f(start_idx, end_idx)` partitioned across up to `self.num_threads` threads.
    pub fn parallel_range<F: Fn(usize, usize) + Sync>(&self, total: usize, f: F) {
        if total == 0 {
            return;
        }
        let workers = self.num_threads.min(total);
        if workers <= 1 {
            f(0, total);
            return;
        }

        fn trampoline<F: Fn(usize, usize) + Sync>(ctx: *const (), start: usize, end: usize) {
            // SAFETY: `ctx` points to live `&F` on caller stack for the entire duration of `parallel_range`.
            let func = unsafe { &*(ctx as *const F) };
            func(start, end);
        }

        let _dispatch_guard = self.dispatch_lock.lock().unwrap_or_else(|e| e.into_inner());
        let jb = &self.job;
        let bg_workers = self.num_threads - 1;

        jb.func.store(trampoline::<F> as *const () as *mut (), Ordering::Relaxed);
        jb.ctx.store((&f as *const F) as *mut (), Ordering::Relaxed);
        jb.total.store(total, Ordering::Relaxed);
        jb.workers.store(workers, Ordering::Relaxed);
        jb.panicked.store(false, Ordering::Relaxed);
        jb.remaining.store(bg_workers, Ordering::Release);

        // Arm JoinGuard BEFORE publishing generation so even if `f(0, end0)` panics,
        // `JoinGuard::drop` waits for all workers to finish before `f` leaves the stack.
        {
            let _join = JoinGuard(jb);

            // Publish generation FIRST (SeqCst), then wake sleepers only if any worker parked.
            jb.gen.fetch_add(1, Ordering::SeqCst);
            if jb.sleepers.load(Ordering::SeqCst) > 0 {
                let _g = jb.mu.lock().unwrap_or_else(|e| e.into_inner());
                jb.cv_start.notify_all();
            }

            // Run slice 0 on calling thread
            let chunk = (total + workers - 1) / workers;
            let end0 = chunk.min(total);
            f(0, end0);
        }

        if jb.panicked.swap(false, Ordering::AcqRel) {
            panic!("nona-nn parallel worker panicked");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::AtomicUsize;

    #[test]
    fn test_pool_panic_recovery_without_deadlock() {
        let pool = ParallelPool::new(4);

        // 1. Caller slice 0 panics: JoinGuard must wait for workers before stack frame unwinds
        let res_caller = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let local = AtomicUsize::new(0);
            pool.parallel_range(16, |start, end| {
                if start == 0 {
                    panic!("simulated caller slice panic");
                }
                for _ in start..end {
                    local.fetch_add(1, Ordering::Relaxed);
                }
            });
        }));
        assert!(res_caller.is_err());

        // 2. Worker slice panics: catch_unwind in worker prevents remaining deadlock and propagates panic
        let res_worker = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            pool.parallel_range(16, |start, _end| {
                if start > 0 {
                    panic!("simulated worker slice panic");
                }
            });
        }));
        assert!(res_worker.is_err());

        // 3. Pool remains usable after both panic modes
        let sum = AtomicUsize::new(0);
        pool.parallel_range(100, |start, end| {
            for i in start..end {
                sum.fetch_add(i, Ordering::Relaxed);
            }
        });
        assert_eq!(sum.load(Ordering::SeqCst), (0..100).sum());
    }
}
