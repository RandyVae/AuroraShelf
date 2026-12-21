use crate::engine::{InvocationBudget, RuntimeError};
use std::sync::{Condvar, LazyLock, Mutex};
use std::time::Duration;

const MAX_ACTIVE_HEAPS: usize = 6;
static POOL: LazyLock<(Mutex<usize>, Condvar)> = LazyLock::new(|| (Mutex::new(0), Condvar::new()));

/// Limits concurrent QuickJS heaps across all host threads to `MAX_ACTIVE_HEAPS` (6).
pub struct EngineLease;

impl EngineLease {
    pub fn acquire(budget: &InvocationBudget) -> Result<Self, RuntimeError> {
        let (lock, cv) = &*POOL;
        let mut used = lock.lock().map_err(|_| RuntimeError::Internal)?;
        loop {
            budget.check()?;
            if *used < MAX_ACTIVE_HEAPS {
                *used += 1;
                return Ok(Self);
            }
            used = cv
                .wait_timeout(used, Duration::from_millis(15))
                .map_err(|_| RuntimeError::Internal)?
                .0;
        }
    }
}

impl Drop for EngineLease {
    fn drop(&mut self) {
        let (lock, cv) = &*POOL;
        let mut used = lock.lock().unwrap_or_else(|e| e.into_inner());
        if *used > 0 {
            *used -= 1;
        }
        cv.notify_one();
    }
}
