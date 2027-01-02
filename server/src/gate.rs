//! 모델마다 슬롯 수만큼만 요청을 보낸다. 나머지는 온 순서대로 기다린다.
//! 모델을 부르는 동안만 자리를 쥐므로, 도구를 실행하거나 서브에이전트를 기다리는 세션이 남을 막지 않는다.
use std::collections::{HashMap, VecDeque};
use std::sync::{Mutex, MutexGuard};
use tokio::sync::Notify;

#[derive(Default)]
struct Line {
    busy: usize,
    wait: VecDeque<u64>,
}
#[derive(Default)]
struct State {
    next: u64,
    lines: HashMap<String, Line>,
}
#[derive(Default)]
pub struct Gate {
    st: Mutex<State>,
    moved: Notify,
}

/// 기다리는 중이거나 들어간 자리. 버리면 다음 차례가 들어간다.
pub struct Seat<'a> {
    gate: &'a Gate,
    key: String,
    ticket: u64,
    inside: bool,
}

impl Gate {
    fn lock(&self) -> MutexGuard<'_, State> {
        self.st.lock().unwrap_or_else(|e| e.into_inner())
    }
    /// 줄을 선다
    pub fn join(&self, key: &str) -> Seat<'_> {
        let mut s = self.lock();
        s.next += 1;
        let ticket = s.next;
        s.lines.entry(key.into()).or_default().wait.push_back(ticket);
        Seat { gate: self, key: key.into(), ticket, inside: false }
    }
}

impl Seat<'_> {
    /// 지금 들어갈 수 있으면 들어간다
    pub fn enter(&mut self, slots: usize) -> bool {
        let mut s = self.gate.lock();
        let Some(l) = s.lines.get_mut(&self.key) else { return false };
        if !self.inside && l.busy < slots && l.wait.front() == Some(&self.ticket) {
            l.wait.pop_front();
            l.busy += 1;
            self.inside = true;
            drop(s);
            // 자리가 더 있으면 뒷사람도 들어올 수 있다
            self.gate.moved.notify_waiters();
        }
        self.inside
    }
    /// 들어갈 때까지 기다린다. slots 는 설정이 바뀔 수 있어 그때그때 묻는다.
    pub async fn wait(&mut self, slots: impl Fn() -> usize) {
        loop {
            let moved = self.gate.moved.notified();
            tokio::pin!(moved);
            moved.as_mut().enable();
            if self.enter(slots()) {
                return;
            }
            let _ = tokio::time::timeout(std::time::Duration::from_secs(5), moved).await;
        }
    }
}
impl Drop for Seat<'_> {
    fn drop(&mut self) {
        let mut s = self.gate.lock();
        if let Some(l) = s.lines.get_mut(&self.key) {
            if self.inside {
                l.busy -= 1;
            } else {
                l.wait.retain(|t| *t != self.ticket);
            }
            if l.busy == 0 && l.wait.is_empty() {
                s.lines.remove(&self.key);
            }
        }
        drop(s);
        self.gate.moved.notify_waiters();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::atomic::{AtomicUsize, Ordering::SeqCst};
    use std::sync::Arc;

    #[tokio::test]
    async fn first_come_first_served_within_slots() {
        let g = Arc::new(Gate::default());
        let (now, peak) = (Arc::new(AtomicUsize::new(0)), Arc::new(AtomicUsize::new(0)));
        let order = Arc::new(Mutex::new(vec![]));
        let mut js = tokio::task::JoinSet::new();
        for i in 0..200 {
            let (g, now, peak, order) = (g.clone(), now.clone(), peak.clone(), order.clone());
            js.spawn(async move {
                let mut s = g.join("a");
                if i % 7 == 3 {
                    return; // 기다리다 떠난 사람이 줄을 막지 않는다
                }
                s.wait(|| 3).await;
                order.lock().unwrap().push(s.ticket);
                peak.fetch_max(now.fetch_add(1, SeqCst) + 1, SeqCst);
                tokio::time::sleep(std::time::Duration::from_millis(1)).await;
                now.fetch_sub(1, SeqCst);
            });
        }
        while js.join_next().await.is_some() {}
        assert_eq!(peak.load(SeqCst), 3);
        let o = order.lock().unwrap();
        assert!(o.len() == 171 && o.is_sorted(), "{o:?}");
        assert!(g.lock().lines.is_empty());
        // 다른 모델의 줄과는 상관없다
        let (mut a, mut b) = (g.join("a"), g.join("b"));
        assert!(a.enter(1) && b.enter(1));
    }
}
