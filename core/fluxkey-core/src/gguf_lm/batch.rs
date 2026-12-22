//! Runs the network on many tokens at once.
//!
//! The KV cache has a trunk, the text and taps so far, and `TREES` trees of tokens that branch off
//! it: candidate words, whose tokens are all known in advance. One pass computes missing trunk slots
//! and any number of tree nodes together, layer by layer. A row sees the trunk up to where its tree
//! starts, its ancestors and itself, so it gets the result it would get alone, bit for bit, while
//! the 22 MB of weights are read once instead of once per token.

use super::kernels::{self as kn, Isa, Quantised, MAX_BATCH};
use super::{dot_quant_row, read_embedding_row_into, view_bytes_raw};
use super::{GgmlType, GgufTransformerLm, Halt, Slot, TensorView};

/// Number of independent trees.
pub(crate) const TREES: usize = 2;
/// Nodes a tree can hold. Memory is only used for nodes that were filled.
pub(crate) const TREE_SLOTS: usize = 256;

/// What a tree node follows.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) enum After {
    /// The first so many trunk slots. Only for the first node of a tree, its root.
    Trunk(usize),
    /// An earlier node of the same tree.
    Node(usize),
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub(crate) struct Branch {
    pub tree: usize,
    pub after: After,
    pub token: usize,
}

#[derive(Clone, Copy)]
struct Node {
    parent: Option<usize>,
    token: usize,
    /// `ln` of the sum of `e^logit` over the vocabulary and over the marked tokens.
    sums: Option<(f32, f32)>,
}

#[derive(Default)]
pub(super) struct Tree {
    /// Trunk slots the root follows.
    prefix: usize,
    nodes: Vec<Node>,
    /// Final normalised state per node, `dim` values each.
    hidden: Vec<f32>,
}

/// The nodes from the root to `node`.
fn ancestors(nodes: &[Node], node: usize) -> Vec<usize> {
    let mut path: Vec<_> = std::iter::successors(Some(node), |&n| nodes[n].parent).collect();
    path.reverse();
    path
}

/// Buffers for one pass; `n` rows each.
#[derive(Default)]
pub(super) struct Scratch {
    x: Vec<f32>,
    normed: Vec<f32>,
    q: Vec<f32>,
    k: Vec<f32>,
    v: Vec<f32>,
    attended: Vec<f32>,
    projected: Vec<f32>,
    gate: Vec<f32>,
    up: Vec<f32>,
    rounded: Quantised,
    /// Keys and values of one head for all slots in use, as f32.
    head_k: Vec<f32>,
    head_v: Vec<f32>,
    weights: Vec<f32>,
    logits: Vec<f32>,
}

/// One token of a pass.
#[derive(Default)]
struct Row {
    /// Trunk slots it sees.
    prefix: usize,
    /// Cache slots it sees beyond those, itself last unless it is on the trunk.
    path: Vec<usize>,
    /// Where its keys and values go.
    slot: usize,
    pos: usize,
    needs_output: bool,
}

struct Weights<'a> {
    data: &'a [u8],
    base: usize,
    isa: Isa,
}

impl Weights<'_> {
    /// `x` holds inputs of `cols` values; `rounded` their 8-bit version if `m` is `Packed8`.
    fn mul(&self, m: &TensorView, x: &[f32], cols: usize, rounded: &Quantised, out: &mut [f32]) {
        self.mul_rows(m, 0, x, cols, rounded, out);
    }

    /// Matrix rows from `first` on, as many as `out` has room for. `first` is a multiple of 4, and so
    /// is their number unless they are the last ones.
    fn mul_rows(
        &self,
        m: &TensorView,
        first: usize,
        x: &[f32],
        cols: usize,
        rounded: &Quantised,
        out: &mut [f32],
    ) {
        let row_bytes = m.ggml_type.byte_size(cols);
        let bytes = &view_bytes_raw(self.data, self.base, m)[first * row_bytes..];
        if m.ggml_type == GgmlType::Packed8 {
            return kn::matmul_q8(self.isa, bytes, rounded, out);
        }
        let rows = out.len() / (x.len() / cols).max(1);
        for (x, out) in x.chunks_exact(cols).zip(out.chunks_exact_mut(rows)) {
            for (o, w) in out.iter_mut().zip(bytes.chunks_exact(row_bytes)) {
                *o = dot_quant_row(m.ggml_type, w, x);
            }
        }
    }

    /// The given rows of `m` times `x`; 0 for rows that do not exist.
    fn some_rows(
        &self,
        m: &TensorView,
        rows: &[usize],
        x: &[f32],
        rounded: &mut Quantised,
    ) -> Vec<f32> {
        self.round(&[m], x, x.len(), rounded);
        let mut out = vec![0.0; rows.len()];
        for (o, &row) in out.iter_mut().zip(rows).filter(|e| *e.1 < m.dims[1]) {
            // Rows are stored in groups of four.
            let first = row / 4 * 4;
            let mut four = [0.0; 4];
            let four = &mut four[..(m.dims[1] - first).min(4)];
            self.mul_rows(m, first, x, x.len(), rounded, four);
            *o = four[row - first];
        }
        out
    }

    fn round(&self, matrices: &[&TensorView], x: &[f32], cols: usize, to: &mut Quantised) {
        if matrices.iter().any(|m| m.ggml_type == GgmlType::Packed8) {
            to.set(self.isa, x, cols);
        }
    }
}

fn sized(v: &mut Vec<f32>, len: usize) -> &mut [f32] {
    if v.len() < len {
        v.resize(len, 0.0);
    }
    &mut v[..len]
}

impl GgufTransformerLm {
    /// Index of the node of `tree` that follows `parent` with `token`.
    pub(crate) fn find_node(&self, tree: usize, parent: Option<usize>, token: usize) -> Option<usize> {
        let mut nodes = self.trees[tree].nodes.iter();
        nodes.position(|n| n.token == token && n.parent == parent)
    }

    /// Nodes in `tree`. Zero also after the trunk changed below the tree.
    pub(crate) fn tree_len(&self, tree: usize) -> usize {
        self.trees[tree].nodes.len()
    }

    pub(super) fn check_tree(&mut self, tree: usize) {
        if self.trees[tree].prefix > self.cached.len() {
            self.clear_tree(tree);
        }
    }

    pub(crate) fn clear_tree(&mut self, tree: usize) {
        self.trees[tree].nodes.clear();
        self.trees[tree].hidden.clear();
    }

    /// Passes over the weights since load. `forward_count` counts tokens.
    pub fn pass_count(&self) -> u64 {
        self.passes
    }

    /// Make the trunk start with `trunk` and append `branches` to their trees, in one pass if they
    /// fit one batch. Trunk slots beyond `trunk` survive if nothing before them changed. The first
    /// new node of a tree gets the index `tree_len` had; a branch may follow one listed before it.
    ///
    /// `stop` is polled before every layer. Whole batches finished before it fires are kept.
    pub(crate) fn extend(
        &mut self,
        trunk: &[Slot],
        branches: &[Branch],
        stop: &dyn Fn() -> bool,
    ) -> Result<(), Halt> {
        let common = self.shared_slots(trunk);
        if common < trunk.len() {
            self.truncate_slots(common);
        }
        self.run_batches(&trunk[common..], branches, false, stop)
    }

    pub(super) fn shared_slots(&self, want: &[Slot]) -> usize {
        self.cached.iter().zip(want).take_while(|(a, b)| a == b).count()
    }

    /// Append `slots` to the trunk and `branches` to their trees. With `need_hidden`, leave the
    /// state after the last slot in `cached_hidden`.
    pub(super) fn run_batches(
        &mut self,
        slots: &[Slot],
        branches: &[Branch],
        need_hidden: bool,
        stop: &dyn Fn() -> bool,
    ) -> Result<(), Halt> {
        let total = slots.len() + branches.len();
        let mut done = 0;
        while done < total {
            let end = total.min(done + MAX_BATCH);
            let on_trunk = slots.len().min(end).saturating_sub(done);
            let slots_now = &slots[done.min(slots.len())..][..on_trunk];
            let first = (done + on_trunk).saturating_sub(slots.len());
            let branches_now = &branches[first..first + end - done - on_trunk];
            let last = need_hidden && done + on_trunk == slots.len() && on_trunk > 0;
            self.run_batch(slots_now, branches_now, last, stop)?;
            done = end;
        }
        Ok(())
    }

    fn run_batch(
        &mut self,
        slots: &[Slot],
        branches: &[Branch],
        need_hidden: bool,
        stop: &dyn Fn() -> bool,
    ) -> Result<(), Halt> {
        const FULL: Halt = Halt::Failed("invalid slot or KV cache full");
        let (dim, max) = (self.cfg.dim, self.cfg.max_seq_len);
        let first = self.cached.len();
        if first + slots.len() > max {
            return Err(FULL);
        }
        if !slots.is_empty() {
            self.forget_hidden();
        }
        let mut x = std::mem::take(&mut self.scratch.x);
        x.clear();
        x.resize((slots.len() + branches.len()) * dim, 0.0);
        let (trunk_x, branch_x) = x.split_at_mut(slots.len() * dim);
        let mut ok = slots.iter().zip(trunk_x.chunks_exact_mut(dim)).all(|(s, x)| match s {
            Slot::Token(t) => self.embed(*t, x),
            Slot::Mix(m) => self.embed_mix(m, x),
        });
        let mut rows: Vec<Row> = (first..first + slots.len())
            .map(|slot| Row { prefix: slot + 1, slot, pos: slot, ..Row::default() })
            .collect();
        if let (true, Some(row)) = (need_hidden, rows.last_mut()) {
            row.needs_output = true;
        }

        // The trees change only once the pass is complete: `stop` may fire, or panic.
        let mut trees: [Vec<Node>; TREES] =
            std::array::from_fn(|t| self.trees[t].nodes.clone());
        let mut prefixes: [usize; TREES] = std::array::from_fn(|t| self.trees[t].prefix);
        for (b, x) in branches.iter().zip(branch_x.chunks_exact_mut(dim)) {
            ok = ok && self.embed(b.token, x);
            let trunk_len = first + slots.len();
            let (nodes, tree_start) = (&mut trees[b.tree], &mut prefixes[b.tree]);
            let index = nodes.len();
            let parent = match b.after {
                After::Trunk(prefix) if index == 0 && prefix <= trunk_len => {
                    *tree_start = prefix;
                    None
                }
                After::Node(p) if p < index => Some(p),
                _ => {
                    ok = false;
                    break;
                }
            };
            nodes.push(Node { parent, token: b.token, sums: None });
            let at = |node: usize| max + b.tree * TREE_SLOTS + node;
            let path: Vec<usize> = ancestors(nodes, index).into_iter().map(at).collect();
            let pos = *tree_start + path.len() - 1;
            ok = ok && index < TREE_SLOTS && pos < max;
            rows.push(Row { prefix: *tree_start, path, slot: at(index), pos, needs_output: true });
        }

        self.scratch.x = x;
        if !ok {
            return Err(FULL);
        }
        self.run_layers(&mut rows, stop)?;
        // `run_layers` leaves the final states of the rows with output in `x`.
        let mut states = self.scratch.x.chunks_exact(dim);
        if need_hidden {
            self.cached_hidden.copy_from_slice(states.next().unwrap());
            self.has_cached_hidden = true;
        }
        for (b, state) in branches.iter().zip(states) {
            self.trees[b.tree].hidden.extend_from_slice(state);
        }
        for (tree, (nodes, prefix)) in self.trees.iter_mut().zip(trees.into_iter().zip(prefixes)) {
            (tree.nodes, tree.prefix) = (nodes, prefix);
        }
        self.cached.extend_from_slice(slots);
        Ok(())
    }

    fn embed(&self, token: usize, x: &mut [f32]) -> bool {
        read_embedding_row_into(&self.data, self.tensor_data_offset, &self.token_embd, token, x)
    }

    /// One token at `pos`, seeing the trunk slots before it. Its slot does not become part of the
    /// trunk; its final state goes to `cached_hidden`.
    pub(super) fn forward_one_token_into_cached(&mut self, token: usize, pos: usize) -> bool {
        let mut x = std::mem::take(&mut self.scratch.x);
        x.clear();
        x.resize(self.cfg.dim, 0.0);
        let known = self.embed(token, &mut x);
        self.scratch.x = x;
        let row = Row { prefix: pos + 1, slot: pos, pos, needs_output: true, ..Row::default() };
        let ok = known && pos < self.cfg.max_seq_len && self.run_layers(&mut vec![row], &|| false).is_ok();
        if ok {
            self.cached_hidden.copy_from_slice(&self.scratch.x[..self.cfg.dim]);
        }
        ok
    }

    /// Run all layers on the embeddings in `scratch.x`. Afterwards it holds the normalised final
    /// states of the rows that need output, in order. The last layer computes nothing but keys and
    /// values for the others.
    fn run_layers(&mut self, rows: &mut Vec<Row>, stop: &dyn Fn() -> bool) -> Result<(), Halt> {
        let cfg = &self.cfg;
        let (dim, hidden_dim, heads) = (cfg.dim, cfg.hidden_dim, cfg.n_heads);
        let head_dim = dim / heads;
        let kv_dim = head_dim * cfg.n_kv_heads;
        let shared_by = heads / cfg.n_kv_heads;
        let half = head_dim / 2;
        let scale = 1.0 / (head_dim as f32).sqrt();
        let isa = self.isa;
        let w = Weights { data: &self.data, base: self.tensor_data_offset, isa };
        let (all_cos, all_sin) = (&self.rope_cos, &self.rope_sin);
        let rope = |v: &mut [f32], width: usize, rows: &[Row]| {
            for (v, row) in v.chunks_exact_mut(width).zip(rows) {
                let angles = row.pos * half..(row.pos + 1) * half;
                kn::rope(isa, v, &all_cos[angles.clone()], &all_sin[angles]);
            }
        };

        // The cache slots any row sees: a stretch of the trunk, then tree nodes.
        let trunk = rows.iter().map(|r| r.prefix).max().unwrap_or(0);
        let mut slots: Vec<usize> = (0..trunk).collect();
        let mut seen: Vec<Vec<u32>> = Vec::with_capacity(rows.len());
        for row in rows.iter() {
            let mut list: Vec<u32> = (0..row.prefix as u32).collect();
            for &slot in &row.path {
                let at = slots[trunk..].iter().position(|&s| s == slot);
                let at = at.map_or(slots.len(), |i| trunk + i);
                if at == slots.len() {
                    slots.push(slot);
                }
                list.push(at as u32);
            }
            seen.push(list);
        }

        let s = &mut self.scratch;
        self.passes += 1;
        self.forwards += rows.len() as u64;
        for (l, layer) in self.layers.iter().enumerate() {
            if stop() {
                return Err(Halt::Stopped);
            }
            let mut n = rows.len();
            let normed = sized(&mut s.normed, n * dim);
            for (o, x) in normed.chunks_exact_mut(dim).zip(s.x.chunks_exact(dim)) {
                kn::rmsnorm(isa, o, x, &layer.attn_norm, cfg.rms_eps);
            }
            w.round(&[&layer.attn_q, &layer.attn_k, &layer.attn_v], normed, dim, &mut s.rounded);
            let k = sized(&mut s.k, n * kv_dim);
            w.mul(&layer.attn_k, normed, dim, &s.rounded, k);
            rope(k, kv_dim, rows);
            let v = sized(&mut s.v, n * kv_dim);
            w.mul(&layer.attn_v, normed, dim, &s.rounded, v);
            let (k_cache, v_cache) = (&mut self.k_cache[l], &mut self.v_cache[l]);
            for (i, row) in rows.iter().enumerate() {
                let (at, from) = (row.slot * kv_dim, i * kv_dim);
                kn::narrow(isa, &k[from..from + kv_dim], &mut k_cache[at..at + kv_dim]);
                kn::narrow(isa, &v[from..from + kv_dim], &mut v_cache[at..at + kv_dim]);
            }

            if l + 1 == cfg.n_layers && rows.iter().any(|r| !r.needs_output) {
                // Close the gaps left by rows that are finished.
                let kept: Vec<usize> = (0..n).filter(|&i| rows[i].needs_output).collect();
                for (to, &from) in kept.iter().enumerate() {
                    s.x.copy_within(from * dim..(from + 1) * dim, to * dim);
                    normed.copy_within(from * dim..(from + 1) * dim, to * dim);
                    seen.swap(to, from);
                    rows.swap(to, from);
                }
                n = kept.len();
                rows.truncate(n);
                if n == 0 {
                    return Ok(());
                }
                w.round(&[&layer.attn_q], &normed[..n * dim], dim, &mut s.rounded);
            }
            s.x.truncate(n * dim);
            let normed = &mut s.normed[..n * dim];
            let q = sized(&mut s.q, n * dim);
            w.mul(&layer.attn_q, normed, dim, &s.rounded, q);
            rope(q, dim, rows);

            let attended = sized(&mut s.attended, n * dim);
            let head_k = sized(&mut s.head_k, slots.len() * head_dim);
            let head_v = sized(&mut s.head_v, slots.len() * head_dim);
            for h in 0..heads {
                if h % shared_by == 0 {
                    let head = h / shared_by * head_dim;
                    for (i, slot) in slots.iter().enumerate() {
                        let from = slot * kv_dim + head;
                        let to = i * head_dim..(i + 1) * head_dim;
                        kn::widen(isa, &k_cache[from..from + head_dim], &mut head_k[to.clone()]);
                        kn::widen(isa, &v_cache[from..from + head_dim], &mut head_v[to]);
                    }
                }
                for (i, (row, seen)) in rows.iter().zip(&seen).enumerate() {
                    let at = i * dim + h * head_dim..i * dim + (h + 1) * head_dim;
                    let q = &q[at.clone()];
                    let weights = sized(&mut s.weights, seen.len());
                    kn::dot_rows(isa, q, head_k, scale, &mut weights[..row.prefix]);
                    for (o, &t) in weights.iter_mut().zip(seen).skip(row.prefix) {
                        let k = &head_k[t as usize * head_dim..];
                        kn::dot_rows(isa, q, k, scale, std::slice::from_mut(o));
                    }
                    kn::softmax(isa, weights);
                    kn::weighted_sum(isa, weights, head_v, seen, &mut attended[at]);
                }
            }
            w.round(&[&layer.attn_output], attended, dim, &mut s.rounded);
            let projected = sized(&mut s.projected, n * dim);
            w.mul(&layer.attn_output, attended, dim, &s.rounded, projected);
            kn::add_assign(isa, &mut s.x, projected);

            for (o, x) in normed.chunks_exact_mut(dim).zip(s.x.chunks_exact(dim)) {
                kn::rmsnorm(isa, o, x, &layer.ffn_norm, cfg.rms_eps);
            }
            w.round(&[&layer.ffn_gate, &layer.ffn_up], normed, dim, &mut s.rounded);
            let gate = sized(&mut s.gate, n * hidden_dim);
            let up = sized(&mut s.up, n * hidden_dim);
            w.mul(&layer.ffn_gate, normed, dim, &s.rounded, gate);
            w.mul(&layer.ffn_up, normed, dim, &s.rounded, up);
            kn::silu_mul(isa, gate, up);
            w.round(&[&layer.ffn_down], gate, hidden_dim, &mut s.rounded);
            w.mul(&layer.ffn_down, gate, hidden_dim, &s.rounded, projected);
            kn::add_assign(isa, &mut s.x, projected);
        }
        let normed = sized(&mut s.normed, rows.len() * dim);
        for (o, x) in normed.chunks_exact_mut(dim).zip(s.x.chunks_exact(dim)) {
            kn::rmsnorm(isa, o, x, &self.output_norm, cfg.rms_eps);
        }
        s.x.copy_from_slice(normed);
        // Damaged weights; rounding to 8 bits would hide them from here on.
        if s.x.iter().any(|v| !v.is_finite()) {
            return Err(Halt::Failed("states are not finite"));
        }
        Ok(())
    }

    /// Tokens whose joint probability `node_sums` gives as well.
    pub(crate) fn mark_tokens(&mut self, mut tokens: Vec<usize>) {
        tokens.sort_unstable();
        self.marked = tokens;
        (0..TREES).for_each(|t| self.clear_tree(t));
    }

    /// `ln` of the sum of `e^logit` over the vocabulary and over the marked tokens after `node`.
    /// `None` before `finish_nodes`.
    pub(crate) fn node_sums(&self, tree: usize, node: usize) -> Option<(f32, f32)> {
        self.trees[tree].nodes[node].sums
    }

    /// Logits of `tokens` after `node`.
    pub(crate) fn node_logits(&mut self, tree: usize, node: usize, tokens: &[usize]) -> Vec<f32> {
        let dim = self.cfg.dim;
        let w = Weights { data: &self.data, base: self.tensor_data_offset, isa: self.isa };
        let state = &self.trees[tree].hidden[node * dim..(node + 1) * dim];
        w.some_rows(&self.output_weight, tokens, state, &mut self.scratch.rounded)
    }

    /// Logits of `tokens` after the last trunk slot whose state is in `cached_hidden`.
    #[allow(dead_code)] // only used on ARM
    pub(super) fn trunk_logits(&mut self, tokens: &[usize]) -> Vec<f32> {
        let w = Weights { data: &self.data, base: self.tensor_data_offset, isa: self.isa };
        let state = &self.cached_hidden;
        w.some_rows(&self.output_weight, tokens, state, &mut self.scratch.rounded)
    }

    /// Compute `node_sums` for the given nodes, `(tree, node)`, reading the output matrix once. Their
    /// logits, `n_logits` each, are appended to `keep`.
    pub(crate) fn finish_nodes(
        &mut self,
        nodes: &[(usize, usize)],
        mut keep: Option<&mut Vec<f32>>,
        stop: &dyn Fn() -> bool,
    ) -> Result<(), Halt> {
        /// Matrix rows whose logits are summed up while they are in the L1 cache.
        const CHUNK: usize = 256;
        let (dim, vocab) = (self.cfg.dim, self.n_logits());
        let kept = keep.as_ref().map_or(0, |k| k.len());
        if let Some(keep) = keep.as_deref_mut() {
            keep.resize(kept + nodes.len() * vocab, 0.0);
        }
        let w = Weights { data: &self.data, base: self.tensor_data_offset, isa: self.isa };
        let s = &mut self.scratch;
        for (part, nodes) in nodes.chunks(MAX_BATCH).enumerate() {
            s.x.clear();
            for &(tree, n) in nodes {
                s.x.extend_from_slice(&self.trees[tree].hidden[n * dim..(n + 1) * dim]);
            }
            w.round(&[&self.output_weight], &s.x, dim, &mut s.rounded);
            let mut sums = vec![[LogSum::default(); 2]; nodes.len()];
            let mut marked = &self.marked[..];
            for from in (0..vocab).step_by(CHUNK) {
                if stop() {
                    return Err(Halt::Stopped);
                }
                let len = CHUNK.min(vocab - from);
                let logits = sized(&mut s.logits, nodes.len() * len);
                w.mul_rows(&self.output_weight, from, &s.x, dim, &s.rounded, logits);
                let here = marked.partition_point(|&t| t < from + len);
                for (i, l) in logits.chunks_exact(len).enumerate() {
                    sums[i][0].add(self.isa, l);
                    // Marked tokens are few: one buffer on the stack is enough.
                    let mut some = [0.0; 16];
                    for ids in marked[..here].chunks(16) {
                        some.iter_mut().zip(ids).for_each(|(o, &t)| *o = l[t - from]);
                        sums[i][1].add(self.isa, &some[..ids.len()]);
                    }
                    if let Some(keep) = keep.as_deref_mut() {
                        let at = kept + (part * MAX_BATCH + i) * vocab + from;
                        keep[at..at + len].copy_from_slice(l);
                    }
                }
                marked = &marked[here..];
            }
            for (&(tree, n), [all, some]) in nodes.iter().zip(sums) {
                if !all.ln().is_finite() {
                    return Err(Halt::Failed("logits are not finite"));
                }
                self.trees[tree].nodes[n].sums = Some((all.ln(), some.ln()));
            }
        }
        Ok(())
    }

    /// Logits over the whole vocabulary after the last trunk slot. `out` must hold `n_logits()`.
    pub fn logits_into(&mut self, out: &mut [f32]) -> bool {
        if !self.has_cached_hidden || out.len() != self.n_logits() {
            return false;
        }
        let w = Weights { data: &self.data, base: self.tensor_data_offset, isa: self.isa };
        let (m, x, dim) = (&self.output_weight, &self.cached_hidden, self.cfg.dim);
        w.round(&[m], x, dim, &mut self.scratch.rounded);
        w.mul(m, x, dim, &self.scratch.rounded, out);
        true
    }
}

/// `ln` of a sum of exponentials, fed in chunks.
#[derive(Clone, Copy, Default)]
struct LogSum {
    /// `e^offset` is factored out.
    offset: f32,
    sum: f64,
}

impl LogSum {
    fn add(&mut self, isa: Isa, l: &[f32]) {
        let max = kn::max(isa, l);
        // One value 40 above the offset still leaves room for 2^70 of them in an f32.
        if self.sum == 0.0 {
            self.offset = max;
        } else if max > self.offset + 40.0 {
            self.sum *= f64::from(self.offset - max).exp();
            self.offset = max;
        }
        self.sum += f64::from(kn::exp_sum(isa, l, self.offset));
    }

    fn ln(self) -> f32 {
        self.offset + self.sum.ln() as f32
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::gguf_lm::CharMix;
    use std::cell::Cell;

    const GO: &dyn Fn() -> bool = &|| false;

    fn model(isa: Isa) -> GgufTransformerLm {
        let file = include_bytes!("../../tests/data/tap_tiny_q8.bin").to_vec();
        let mut lm = GgufTransformerLm::from_bytes(file).unwrap();
        lm.isa = isa;
        lm.mark_tokens(vec![9, 40, 41, 77]);
        lm
    }

    fn trunk(n: usize) -> Vec<Slot> {
        let slot = |i: usize| match i % 3 {
            0 => Slot::Token(1 + i * 7 % 90),
            _ => Slot::Mix(CharMix { letters: [i as u8 % 26, 3, 0, 0], weights: [0.7, 0.3, 0.0, 0.0] }),
        };
        (0..n).map(slot).collect()
    }

    /// Parent and token of a bushy tree.
    const TREE: [(usize, usize); 9] =
        [(0, 30), (0, 31), (1, 32), (1, 33), (2, 32), (3, 34), (6, 35), (7, 36), (0, 37)];

    fn branches(tree: usize, prefix: usize) -> Vec<Branch> {
        let root = Branch { tree, after: After::Trunk(prefix), token: 5 };
        let rest = TREE.map(|(p, token)| Branch { tree, after: After::Node(p), token });
        std::iter::once(root).chain(rest).collect()
    }

    fn all_logits(lm: &mut GgufTransformerLm, tree: usize) -> Vec<f32> {
        let nodes: Vec<_> = (0..lm.tree_len(tree)).map(|n| (tree, n)).collect();
        let mut logits = Vec::new();
        lm.finish_nodes(&nodes, Some(&mut logits), GO).unwrap();
        logits
    }

    /// One pass for everything, one pass per token, and a trunk per path give the same bits, with
    /// every instruction set.
    #[test]
    fn batches_equal_single_steps() {
        let slots = trunk(45); // more than one batch
        for isa in Isa::available() {
            let mut together = model(isa);
            // The second tree starts further up the trunk.
            let both = [branches(1, 45), branches(0, 20)].concat();
            together.extend(&slots, &both, GO).unwrap();
            assert_eq!((together.pass_count(), together.forward_count()), (3, 65));

            let mut single = model(isa);
            for i in 1..=slots.len() {
                single.extend(&slots[..i], &[], GO).unwrap();
            }
            for b in &both {
                single.extend(&slots, &[*b], GO).unwrap();
            }
            assert_eq!(single.pass_count(), 65);
            assert!(together.k_cache == single.k_cache && together.v_cache == single.v_cache);

            let mut alone = model(isa);
            let mut logits = vec![0.0; alone.n_logits()];
            for (tree, prefix) in [(1, 45), (0, 20)] {
                let got = all_logits(&mut together, tree);
                assert_eq!(got, all_logits(&mut single, tree));
                for (node, got) in got.chunks_exact(logits.len()).enumerate() {
                    let path = ancestors(&together.trees[tree].nodes, node);
                    let mut want = slots[..prefix].to_vec();
                    want.extend(path.iter().map(|&n| Slot::Token(together.trees[tree].nodes[n].token)));
                    alone.sync_slots(&want, true, GO).unwrap();
                    assert!(alone.logits_into(&mut logits));
                    assert_eq!(got, logits, "{isa:?} node {node}");
                    assert_eq!(together.node_logits(tree, node, &[3, 88])[..], [got[3], got[88]]);

                    let sum = |ids: &mut dyn Iterator<Item = usize>| {
                        ids.map(|i| f64::from(got[i]).exp()).sum::<f64>().ln() as f32
                    };
                    let (all, marked) = together.node_sums(tree, node).unwrap();
                    assert!((all - sum(&mut (0..got.len()))).abs() < 2e-6 * all.abs().max(1.0));
                    let want = sum(&mut [9, 40, 41, 77].into_iter());
                    assert!((marked - want).abs() < 2e-6 * want.abs().max(1.0));
                }
            }
        }
    }

    #[test]
    fn instruction_sets_agree() {
        let run = |isa| {
            let mut lm = model(isa);
            lm.extend(&trunk(12), &branches(0, 12), GO).unwrap();
            all_logits(&mut lm, 0)
        };
        let want = run(Isa::Scalar);
        for isa in Isa::available() {
            assert!(run(isa) == want, "{isa:?}");
        }
    }

    /// NaN and infinity in the weights are reported, with every instruction set: rounding to 8 bits
    /// must not turn them into plain zeros.
    #[test]
    fn damaged_weights_are_noticed() {
        for isa in Isa::available() {
            for bad in [0x7C00u16, 0xFC00, 0x7E00] {
                for (i, name) in ["k", "q", "ffn_up", "output"].into_iter().enumerate() {
                    let mut lm = model(isa);
                    let last = lm.layers.len() - 1;
                    let m = match name {
                        "k" => &lm.layers[0].attn_k,
                        "q" => &lm.layers[last].attn_q,
                        "ffn_up" => &lm.layers[last].ffn_up,
                        _ => &lm.output_weight,
                    };
                    // The scale of a block in the third row.
                    let at = lm.tensor_data_offset + m.offset + 4;
                    let crate::mmap::MappedBytes::Owned(data) = &mut lm.data else { unreachable!() };
                    data[at..at + 2].copy_from_slice(&bad.to_le_bytes());
                    let run = lm.extend(&trunk(5), &branches(0, 5), GO);
                    // The output matrix comes after the states. A logit of -infinity in it is only a
                    // token that never follows.
                    let run = match run {
                        Ok(()) if i == 3 => lm.finish_nodes(&[(0, 0), (0, 1)], None, GO),
                        early => early.map_err(|_| Halt::Failed("early")),
                    };
                    let want = if i == 3 { "logits are not finite" } else { "early" };
                    if i < 3 || bad == 0x7E00 {
                        assert_eq!(run, Err(Halt::Failed(want)), "{isa:?} {name} {bad:x}");
                    }
                }
            }
        }
    }

    /// Wherever `stop` fires, going on afterwards ends at the same place.
    #[test]
    fn a_stop_leaves_whole_batches() {
        let slots = trunk(40);
        let mut lm = model(Isa::detect());
        lm.extend(&slots, &branches(1, 40), GO).unwrap();
        let want = all_logits(&mut lm, 1);
        for polls in 0..8usize {
            let mut lm = model(Isa::detect());
            let left = Cell::new(polls);
            let stop = || left.replace(left.get().saturating_sub(1)) == 0;
            let first = lm.extend(&slots, &branches(1, 40), &stop);
            assert!(matches!(first, Err(Halt::Stopped)) || polls > 2 * lm.layers.len() - 1);
            assert!([0, 32, 40].contains(&lm.cached.len()));
            if lm.tree_len(1) == 0 {
                lm.extend(&slots, &branches(1, 40), GO).unwrap();
            }
            assert_eq!(all_logits(&mut lm, 1), want);
        }
    }

    #[test]
    fn trees_follow_the_trunk() {
        let mut lm = model(Isa::detect());
        lm.extend(&trunk(10), &[branches(0, 4), branches(1, 10)].concat(), GO).unwrap();
        lm.truncate_slots(6);
        assert_eq!((lm.tree_len(0), lm.tree_len(1)), (10, 0));
        lm.extend(&trunk(9), &[], GO).unwrap();
        assert_eq!(lm.find_node(0, Some(3), 34), Some(6));
        lm.truncate_slots(3);
        assert_eq!(lm.tree_len(0), 0);
        // Bad requests change nothing.
        let after = After::Node(7);
        for bad in [
            Branch { tree: 0, after, token: 1 },
            Branch { tree: 0, after: After::Trunk(99), token: 1 },
            Branch { tree: 0, after: After::Trunk(1), token: 1 << 20 },
        ] {
            assert!(matches!(lm.extend(&trunk(3), &[bad], GO), Err(Halt::Failed(_))));
            assert_eq!(lm.tree_len(0), 0);
        }
        lm.extend(&trunk(3), &branches(0, 3), GO).unwrap();
        assert_eq!(lm.tree_len(0), 10);
    }
}
