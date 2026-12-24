//! Lightweight persistent parallel-for pool (calling thread + worker threads).
//! Uses brief atomic spin-wait (~40us) between consecutive dispatches within one forward pass
//! to avoid Linux futex wake latency, then parks on Condvar with zero idle CPU.

use std::sync::atomic::{AtomicU64, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex, OnceLock};

struct Job {
    func: AtomicUsize,    // fn(*const (), usize, usize)
    ctx: AtomicUsize,     // *const ()
    total: AtomicUsize,
    workers: AtomicUsize,
    gen: AtomicU64,
    remaining: AtomicUsize,
    sleepers: AtomicUsize,
    mu: Mutex<()>,
    cv_start: Condvar,
    cv_done: Condvar,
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
        // Up to 4 threads (calling thread + 3 workers) — leaves cores free for foreground UI
        let num_threads = cores.clamp(1, 4);
        ParallelPool::new(num_threads)
    })
}

const WORKER_SPIN_ITERS: u32 = 3000;
const CALLER_SPIN_ITERS: u32 = 4000;

impl ParallelPool {
    fn new(num_threads: usize) -> Self {
        let job = Arc::new(Job {
            func: AtomicUsize::new(0),
            ctx: AtomicUsize::new(0),
            total: AtomicUsize::new(0),
            workers: AtomicUsize::new(1),
            gen: AtomicU64::new(0),
            remaining: AtomicUsize::new(0),
            sleepers: AtomicUsize::new(0),
            mu: Mutex::new(()),
            cv_start: Condvar::new(),
            cv_done: Condvar::new(),
        });

        for tid in 1..num_threads {
            let jb = Arc::clone(&job);
            let _ = std::thread::Builder::new()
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
                            let mut guard = jb.mu.lock().unwrap();
                            jb.sleepers.fetch_add(1, Ordering::SeqCst);
                            while {
                                cur_gen = jb.gen.load(Ordering::SeqCst);
                                cur_gen == last_gen
                            } {
                                guard = jb.cv_start.wait(guard).unwrap();
                            }
                            jb.sleepers.fetch_sub(1, Ordering::SeqCst);
                        }
                        last_gen = cur_gen;

                        let func_ptr = jb.func.load(Ordering::Relaxed);
                        let ctx_ptr = jb.ctx.load(Ordering::Relaxed);
                        let total = jb.total.load(Ordering::Relaxed);
                        let workers = jb.workers.load(Ordering::Relaxed);

                        if tid < workers && func_ptr != 0 {
                            let chunk = (total + workers - 1) / workers;
                            let start = (tid * chunk).min(total);
                            let end = ((tid + 1) * chunk).min(total);
                            if start < end {
                                // SAFETY: Caller waits until `remaining == 0` before dropping `ctx`.
                                let f: fn(*const (), usize, usize) =
                                    unsafe { std::mem::transmute(func_ptr) };
                                f(ctx_ptr as *const (), start, end);
                            }
                        }

                        if jb.remaining.fetch_sub(1, Ordering::SeqCst) == 1 {
                            let _g = jb.mu.lock().unwrap();
                            jb.cv_done.notify_one();
                        }
                    }
                });
        }

        Self {
            job,
            num_threads,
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

        let _dispatch_guard = self.dispatch_lock.lock().unwrap();
        let jb = &self.job;
        let bg_workers = self.num_threads - 1;

        jb.func.store(trampoline::<F> as *const () as usize, Ordering::Relaxed);
        jb.ctx.store((&f as *const F) as usize, Ordering::Relaxed);
        jb.total.store(total, Ordering::Relaxed);
        jb.workers.store(workers, Ordering::Relaxed);
        jb.remaining.store(bg_workers, Ordering::Release);

        // Publish generation FIRST (SeqCst), then wake sleepers only if any worker parked.
        jb.gen.fetch_add(1, Ordering::SeqCst);
        if jb.sleepers.load(Ordering::SeqCst) > 0 {
            let _g = jb.mu.lock().unwrap();
            jb.cv_start.notify_all();
        }

        // Run slice 0 on calling thread
        let chunk = (total + workers - 1) / workers;
        let end0 = chunk.min(total);
        f(0, end0);

        // Spin briefly for workers to finish before parking on Condvar
        if jb.remaining.load(Ordering::Acquire) > 0 {
            for _ in 0..CALLER_SPIN_ITERS {
                if jb.remaining.load(Ordering::Acquire) == 0 {
                    return;
                }
                std::hint::spin_loop();
            }
            if jb.remaining.load(Ordering::SeqCst) > 0 {
                let mut g = jb.mu.lock().unwrap();
                while jb.remaining.load(Ordering::SeqCst) > 0 {
                    g = jb.cv_done.wait(g).unwrap();
                }
            }
        }
    }
}
