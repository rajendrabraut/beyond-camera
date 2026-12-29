//! Splits rows of an image over the processor's cores. WebAssembly runs them one after another.

/// Calls `work(index, chunk)` for every `size`-long piece of `data`.
pub fn chunks<T: Send>(data: &mut [T], size: usize, work: impl Fn(usize, &mut [T]) + Sync) {
    let count = data.len().div_ceil(size.max(1));
    let threads = threads().min(count);
    if threads < 2 {
        data.chunks_mut(size).enumerate().for_each(|(i, c)| work(i, c));
        return;
    }
    let queue = std::sync::Mutex::new(data.chunks_mut(size).enumerate());
    std::thread::scope(|scope| {
        for _ in 0..threads {
            scope.spawn(|| {
                loop {
                    let next = queue.lock().unwrap().next();
                    let Some((i, chunk)) = next else { break };
                    work(i, chunk);
                }
            });
        }
    });
}

/// Computes `count` values, each on its own core where possible.
pub fn map<T: Send>(count: usize, work: impl Fn(usize) -> T + Sync) -> Vec<T> {
    let mut out: Vec<Option<T>> = (0..count).map(|_| None).collect();
    chunks(&mut out, 1, |i, slot| slot[0] = Some(work(i)));
    out.into_iter().flatten().collect()
}

fn threads() -> usize {
    if cfg!(target_family = "wasm") { 1 } else { std::thread::available_parallelism().map_or(1, |n| n.get()).min(8) }
}
