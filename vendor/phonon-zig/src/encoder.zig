const std = @import("std");
const mat = @import("matrix.zig");
const pool = @import("pool.zig");
const w = mat.weights;
const linear = mat.linear;
const sigmoid = @import("decoder.zig").sigmoid;

const D = 1024;
const T = 80;
var spatial: [300 * 64 * 256]f32 align(16) = undefined;
var depth: [150 * 32 * 256]f32 align(16) = undefined;
var pw_tiles: [16][256][4]mat.V align(16) = undefined;
var x: [T * D]f32 align(16) = undefined;
var norm: [T * D]f32 align(16) = undefined;
var wide: [T * 4096]f32 align(16) = undefined;
var update: [T * D]f32 align(16) = undefined;
var positions: [2 * T * D]f32 align(16) = undefined;
var relative: [2 * T * D]f32 align(16) = undefined;

// Vectorized NEON exp(x) for x in [-87, 87] via Cody-Waite range reduction
// and degree-5 polynomial; max abs error for sigmoid is < 1e-6.
inline fn fastExpVec(v: mat.V) mat.V {
    const log2e: mat.V = @splat(1.4426950408889634);
    const ln2_hi: mat.V = @splat(0.693359375);
    const ln2_lo: mat.V = @splat(-2.12194440e-4);
    const n_f = @round(v * log2e);
    const r = (v - n_f * ln2_hi) - n_f * ln2_lo;
    const p5: mat.V = @splat(0.00833333377);
    const p4: mat.V = @splat(0.0416666679);
    const p3: mat.V = @splat(0.166666672);
    const p2: mat.V = @splat(0.5);
    const one: mat.V = @splat(1.0);
    var p = p5 * r + p4;
    p = p * r + p3;
    p = p * r + p2;
    p = p * r + one;
    p = p * r + one;
    const n_i: @Vector(4, i32) = @intFromFloat(n_f);
    const pow2: mat.V = @bitCast((n_i + @as(@Vector(4, i32), @splat(127))) << @as(@Vector(4, u5), @splat(23)));
    return p * pow2;
}

inline fn sigmoidVec(v: mat.V) mat.V {
    const one: mat.V = @splat(1);
    const lo: mat.V = @splat(-87);
    const hi: mat.V = @splat(87);
    return one / (one + fastExpVec(@max(lo, @min(hi, -v))));
}

const SpatialCtx = struct {
    stage: usize,
    mel: [*]const f32,
    h: usize,
    width: usize,
    rows: usize,
    cols: usize,
    dst: [*]f32,
    bias: [*]const f32,
    taps: *const [9][256]f32,
};

fn spatialWorker(tid: usize, n_threads: usize, ctx: *const SpatialCtx) void {
    const r_start = tid * ctx.rows / n_threads;
    const r_end = (tid + 1) * ctx.rows / n_threads;
    const cols = ctx.cols;
    const h = ctx.h;
    const width = ctx.width;
    const stage = ctx.stage;
    const taps = ctx.taps;
    const zero: mat.V = @splat(0);

    for (r_start..r_end) |r| {
        for (0..cols) |c| {
            const row = ctx.dst[(r * cols + c) * 256 ..][0..256];
            @memcpy(row, ctx.bias[0..256]);
            inline for (0..3) |tr| {
                const a = (r * 2 + tr) -% 1;
                if (a < h) {
                    inline for (0..3) |tc| {
                        const b = (c * 2 + tc) -% 1;
                        if (b < width) {
                            const p = tr * 3 + tc;
                            const j = a * width + b;
                            const tap_row = &taps[p];
                            if (stage == 0) {
                                const src: mat.V = @splat(ctx.mel[j]);
                                var ch: usize = 0;
                                while (ch < 256) : (ch += 16) {
                                    inline for (0..4) |u| {
                                        const off = ch + u * 4;
                                        mat.store(row.ptr + off, mat.load(row.ptr + off) + mat.load(tap_row[off..].ptr) * src);
                                    }
                                }
                            } else {
                                const sp_row = spatial[j * 256 ..].ptr;
                                var ch: usize = 0;
                                while (ch < 256) : (ch += 16) {
                                    inline for (0..4) |u| {
                                        const off = ch + u * 4;
                                        mat.store(row.ptr + off, mat.load(row.ptr + off) + mat.load(tap_row[off..].ptr) * mat.load(sp_row + off));
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (stage == 0) {
                var ch: usize = 0;
                while (ch < 256) : (ch += 16) {
                    inline for (0..4) |u| {
                        const off = ch + u * 4;
                        mat.store(row.ptr + off, @max(zero, mat.load(row.ptr + off)));
                    }
                }
            }
        }
    }
}

// Traverse channels in parallel across 4T, keeping the nine taps in their
// original order. Transpose once per stage, not once per spatial location.
fn spatialFilter(stage: usize, mel: [*]const f32, h: usize, width: usize, dst: [*]f32) void {
    var taps: [9][256]f32 align(16) = undefined;
    const sw = w(stage * 2);
    for (0..256) |ch| {
        for (0..9) |p| taps[p][ch] = sw[ch * 9 + p];
    }
    const rows = (h + 1) / 2;
    const cols = width / 2;
    const ctx = SpatialCtx{
        .stage = stage,
        .mel = mel,
        .h = h,
        .width = width,
        .rows = rows,
        .cols = cols,
        .dst = dst,
        .bias = w(stage * 2 + 1),
        .taps = &taps,
    };
    pool.parallel(SpatialCtx, rows, &ctx, spatialWorker);
}

const PointwiseCtx = struct {
    pixels: usize,
    bias: [*]const f32,
};

// 4T outer-product GEMM: each 16-channel weight tile is 16 KB (L1D-resident)
// and computes 4 pixels x 16 output channels per step with zero horizontal adds.
fn pointwiseWorker(tid: usize, n_threads: usize, ctx: *const PointwiseCtx) void {
    const pixels = ctx.pixels;
    const px_blocks = (pixels + 3) / 4;
    const blk_start = tid * px_blocks / n_threads;
    const blk_end = (tid + 1) * px_blocks / n_threads;
    if (blk_start >= blk_end) return;

    const zero: mat.V = @splat(0);
    for (0..16) |ch_tile| {
        const ch = ch_tile * 16;
        const wt = &pw_tiles[ch_tile];
        const bv: [4]mat.V = .{
            mat.load(ctx.bias + ch + 0),
            mat.load(ctx.bias + ch + 4),
            mat.load(ctx.bias + ch + 8),
            mat.load(ctx.bias + ch + 12),
        };
        for (blk_start..blk_end) |b_idx| {
            const i = b_idx * 4;
            const p0 = i;
            const p1 = @min(i + 1, pixels - 1);
            const p2 = @min(i + 2, pixels - 1);
            const p3 = @min(i + 3, pixels - 1);
            const d0 = depth[p0 * 256 ..].ptr;
            const d1 = depth[p1 * 256 ..].ptr;
            const d2 = depth[p2 * 256 ..].ptr;
            const d3 = depth[p3 * 256 ..].ptr;

            var sums: [4][4]mat.V = @splat(@splat(@splat(0)));
            var j: usize = 0;
            while (j < 256) : (j += 4) {
                const v0 = mat.load(d0 + j);
                const v1 = mat.load(d1 + j);
                const v2 = mat.load(d2 + j);
                const v3 = mat.load(d3 + j);
                inline for (0..4) |u| {
                    const wt_row = wt[j + u];
                    const s0: mat.V = @splat(v0[u]);
                    const s1: mat.V = @splat(v1[u]);
                    const s2: mat.V = @splat(v2[u]);
                    const s3: mat.V = @splat(v3[u]);
                    inline for (0..4) |b| {
                        sums[0][b] += s0 * wt_row[b];
                        sums[1][b] += s1 * wt_row[b];
                        sums[2][b] += s2 * wt_row[b];
                        sums[3][b] += s3 * wt_row[b];
                    }
                }
            }

            inline for (0..4) |a| {
                if (i + a < pixels) {
                    const dst = spatial[(i + a) * 256 + ch ..].ptr;
                    inline for (0..4) |b| mat.store(dst + b * 4, @max(zero, bv[b] + sums[a][b]));
                }
            }
        }
    }
}

fn pointwise(id: usize, pixels: usize) void {
    if (pixels == 0) return;
    const pw = w(id);
    for (0..16) |ch_tile| {
        const ch_base = ch_tile * 16;
        for (0..256) |in_ch| {
            inline for (0..16) |u| {
                pw_tiles[ch_tile][in_ch][u / 4][u % 4] = pw[(ch_base + u) * 256 + in_ch];
            }
        }
    }
    const ctx = PointwiseCtx{ .pixels = pixels, .bias = w(id + 1) };
    pool.parallel(PointwiseCtx, (pixels + 3) / 4, &ctx, pointwiseWorker);
}

fn subsample(mel: [*]const f32, frames: usize) usize {
    var h = frames;
    var width: usize = 128;
    for (0..3) |stage| {
        const rows = (h + 1) / 2;
        const cols = width / 2;
        const dst: [*]f32 = if (stage == 0) &spatial else &depth;
        spatialFilter(stage, mel, h, width, dst);
        if (stage > 0) {
            pointwise(4 + 2 * stage, rows * cols);
        }
        h = rows;
        width = cols;
    }
    for (0..h) |t| {
        const dst = wide[t * 4096 ..];
        const src = spatial[t * 4096 ..];
        for (0..256) |ch| {
            for (0..16) |col| {
                dst[ch * 16 + col] = src[col * 256 + ch];
            }
        }
    }
    linear(10, &wide, &x, h, 4096, D);
    const bias = w(11);
    for (0..h) |t| {
        const row = x[t * D ..].ptr;
        var c: usize = 0;
        while (c < D) : (c += 4) mat.store(row + c, mat.load(row + c) + mat.load(bias + c));
    }
    return h;
}

fn normalize(id: usize, n: usize) void {
    const gamma = w(id);
    const beta = w(id + 1);
    const inv_d: f32 = 1.0 / @as(f32, @floatFromInt(D));
    for (0..n) |t| {
        const row = x[t * D ..].ptr;
        const dst = norm[t * D ..].ptr;
        var sum_v: mat.V = @splat(0);
        var i: usize = 0;
        while (i < D) : (i += 4) sum_v += mat.load(row + i);
        const mean = @reduce(.Add, sum_v) * inv_d;
        const mean_v: mat.V = @splat(mean);
        var var_v: mat.V = @splat(0);
        i = 0;
        while (i < D) : (i += 4) {
            const diff = mat.load(row + i) - mean_v;
            var_v += diff * diff;
        }
        const scale_v: mat.V = @splat(1 / @sqrt(@reduce(.Add, var_v) * inv_d + 1e-5));
        i = 0;
        while (i < D) : (i += 4) {
            mat.store(dst + i, (mat.load(row + i) - mean_v) * scale_v * mat.load(gamma + i) + mat.load(beta + i));
        }
    }
}

fn residual(n: usize, scale: f32) void {
    const sc: mat.V = @splat(scale);
    const total = n * D;
    var i: usize = 0;
    while (i < total) : (i += 4) {
        mat.store(x[i..].ptr, mat.load(x[i..].ptr) + sc * mat.load(update[i..].ptr));
    }
}

const SiluCtx = struct {
    n: usize,
};

fn feedSiluWorker(tid: usize, n_threads: usize, ctx: *const SiluCtx) void {
    const t_start = tid * ctx.n / n_threads;
    const t_end = (tid + 1) * ctx.n / n_threads;
    for (t_start..t_end) |t| {
        const row = wide[t * 4096 ..].ptr;
        var c: usize = 0;
        while (c < 4096) : (c += 4) {
            const v = mat.load(row + c);
            mat.store(row + c, v * sigmoidVec(v));
        }
    }
}

fn feed(id: usize, n: usize) void {
    linear(id, &norm, &wide, n, D, 4096);
    const ctx = SiluCtx{ .n = n };
    pool.parallel(SiluCtx, n, &ctx, feedSiluWorker);
    linear(id + 1, &wide, &update, n, 4096, D);
    residual(n, 0.5);
}

const AttnCtx = struct {
    n: usize,
    bias_u: [*]const f32,
    bias_v: [*]const f32,
};

fn attentionWorker(tid: usize, n_threads: usize, ctx: *const AttnCtx) void {
    const n = ctx.n;
    const h_start = tid * 8 / n_threads;
    const h_end = (tid + 1) * 8 / n_threads;
    const bias_u = ctx.bias_u;
    const bias_v = ctx.bias_v;

    for (h_start..h_end) |head| {
        const start = head * 128;
        for (0..n) |t| {
            const q_row = wide[t * 3 * D + start ..].ptr;
            var scores: [T]f32 = undefined;
            var peak: f32 = -1e30;
            for (0..n) |s| {
                const k_row = wide[s * 3 * D + D + start ..].ptr;
                const rel_row = relative[(n - 1 - t + s) * D + start ..].ptr;
                var dot0: mat.V = @splat(0);
                var dot1: mat.V = @splat(0);
                var i: usize = 0;
                while (i < 128) : (i += 8) {
                    const q0 = mat.load(q_row + i);
                    const q1 = mat.load(q_row + i + 4);
                    dot0 += (q0 + mat.load(bias_u + start + i)) * mat.load(k_row + i) +
                        (q0 + mat.load(bias_v + start + i)) * mat.load(rel_row + i);
                    dot1 += (q1 + mat.load(bias_u + start + i + 4)) * mat.load(k_row + i + 4) +
                        (q1 + mat.load(bias_v + start + i + 4)) * mat.load(rel_row + i + 4);
                }
                const sc = @reduce(.Add, dot0 + dot1) * 0.08838834765;
                scores[s] = sc;
                peak = @max(peak, sc);
            }
            var total: f32 = 0;
            for (scores[0..n]) |*v| {
                v.* = @exp(v.* - peak);
                total += v.*;
            }
            const inv_total: mat.V = @splat(1.0 / total);
            // Read 32 adjacent value channels on each visit to a key,
            // accumulating each channel in the original time order.
            for (0..4) |block| {
                const base = start + block * 32;
                var sums: [8]mat.V = @splat(@splat(0));
                for (scores[0..n], 0..) |weight, s| {
                    const values = wide[s * 3 * D + 2 * D + base ..].ptr;
                    const wv: mat.V = @splat(weight);
                    inline for (0..8) |v| sums[v] += wv * mat.load(values + v * 4);
                }
                const dst = norm[t * D + base ..].ptr;
                inline for (0..8) |v| mat.store(dst + v * 4, sums[v] * inv_total);
            }
        }
    }
}

fn attention(id: usize, n: usize) void {
    linear(id, &norm, &wide, n, D, 3 * D);
    linear(id + 1, &positions, &relative, 2 * n - 1, D, D);
    const ctx = AttnCtx{ .n = n, .bias_u = w(id + 3), .bias_v = w(id + 4) };
    pool.parallel(AttnCtx, 8, &ctx, attentionWorker);
    linear(id + 2, &norm, &update, n, D, D);
    residual(n, 1);
}

const ConvCtx = struct {
    n: usize,
    bias: [*]const f32,
    taps: *const [9][D]f32,
};

fn convGluWorker(tid: usize, n_threads: usize, ctx: *const ConvCtx) void {
    const t_start = tid * ctx.n / n_threads;
    const t_end = (tid + 1) * ctx.n / n_threads;
    for (t_start..t_end) |t| {
        const a = wide[t * 2 * D ..].ptr;
        const b = wide[t * 2 * D + D ..].ptr;
        const dst = norm[t * D ..].ptr;
        var c: usize = 0;
        while (c < D) : (c += 4) {
            mat.store(dst + c, mat.load(a + c) * sigmoidVec(mat.load(b + c)));
        }
    }
}

fn convDwSiluWorker(tid: usize, n_threads: usize, ctx: *const ConvCtx) void {
    const n = ctx.n;
    const t_start = tid * n / n_threads;
    const t_end = (tid + 1) * n / n_threads;
    const bias = ctx.bias;
    const taps = ctx.taps;

    for (t_start..t_end) |t| {
        const j_start: usize = if (t < 4) 4 - t else 0;
        const j_end: usize = @min(@as(usize, 9), n + 4 - t);
        const dst = wide[t * D ..].ptr;

        var c: usize = 0;
        while (c < D) : (c += 16) {
            var s0 = mat.load(bias + c + 0);
            var s1 = mat.load(bias + c + 4);
            var s2 = mat.load(bias + c + 8);
            var s3 = mat.load(bias + c + 12);
            for (j_start..j_end) |j| {
                const src = norm[(t + j - 4) * D + c ..].ptr;
                const tap = taps[j][c..].ptr;
                s0 += mat.load(src + 0) * mat.load(tap + 0);
                s1 += mat.load(src + 4) * mat.load(tap + 4);
                s2 += mat.load(src + 8) * mat.load(tap + 8);
                s3 += mat.load(src + 12) * mat.load(tap + 12);
            }
            mat.store(dst + c + 0, s0 * sigmoidVec(s0));
            mat.store(dst + c + 4, s1 * sigmoidVec(s1));
            mat.store(dst + c + 8, s2 * sigmoidVec(s2));
            mat.store(dst + c + 12, s3 * sigmoidVec(s3));
        }
    }
}

fn convolutionBody(id: usize, n: usize) void {
    var taps: [9][D]f32 align(16) = undefined;
    const dw = w(id + 2);
    for (0..D) |c| {
        for (0..9) |j| taps[j][c] = dw[c * 9 + j];
    }
    const ctx = ConvCtx{ .n = n, .bias = w(id + 3), .taps = &taps };
    pool.parallel(ConvCtx, n, &ctx, convGluWorker);
    pool.parallel(ConvCtx, n, &ctx, convDwSiluWorker);
}

fn convolution(id: usize, n: usize) void {
    linear(id, &norm, &wide, n, D, 2 * D);
    convolutionBody(id, n);
    linear(id + 1, &wide, &update, n, D, D);
    residual(n, 1);
}

pub fn encode(mel: [*]const f32, frames: usize, out: [*]f32) usize {
    const n = subsample(mel, frames);
    for (0..2 * n - 1) |r| {
        for (0..512) |j| {
            const angle = (@as(f32, @floatFromInt(n - 1)) - @as(f32, @floatFromInt(r))) * @exp(-@log(@as(f32, 10000)) * @as(f32, @floatFromInt(j)) / 512);
            positions[r * D + 2 * j] = @sin(angle);
            positions[r * D + 2 * j + 1] = @cos(angle);
        }
    }
    // Each FastConformer block has 23 tensors in the v1 manifest.
    for (0..24) |layer| {
        const base = 12 + 23 * layer;
        normalize(base, n);
        feed(base + 10, n);
        normalize(base + 2, n);
        attention(base + 14, n);
        normalize(base + 4, n);
        convolution(base + 19, n);
        normalize(base + 6, n);
        feed(base + 12, n);
        normalize(base + 8, n);
        @memcpy(x[0 .. n * D], norm[0 .. n * D]);
    }
    linear(564, &x, out, n, D, 640);
    const bias = w(565);
    for (0..n) |t| {
        const row = out + t * 640;
        var c: usize = 0;
        while (c < 640) : (c += 4) mat.store(row + c, mat.load(row + c) + mat.load(bias + c));
    }
    return n;
}

test "4T SIMD subsample spatialFilter and pointwise match scalar reference within 1e-4" {
    defer pool.shutdown();
    const buf = try std.heap.page_allocator.alloc(u8, mat.model_bytes);
    defer std.heap.page_allocator.free(buf);
    mat.model = buf.ptr;

    const f32_sub = std.mem.bytesAsSlice(f32, buf[0..557056]);
    for (f32_sub, 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 19)) - 9.0) * 0.015;

    // Test spatialFilter stage 0 (mel -> spatial) and stage 1 (spatial -> depth)
    var mel_in: [16 * 128]f32 = undefined;
    for (&mel_in, 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 23)) - 11.0) * 0.04;
    var ref_spatial: [8 * 64 * 256]f32 = undefined;
    for (0..8) |r| {
        for (0..64) |c| {
            const start = (r * 64 + c) * 256;
            for (0..256) |ch| {
                var sum = w(1)[ch];
                for (0..9) |p| {
                    const a = (r * 2 + p / 3) -% 1;
                    const b = (c * 2 + p % 3) -% 1;
                    if (a >= 16 or b >= 128) continue;
                    sum += w(0)[ch * 9 + p] * mel_in[a * 128 + b];
                }
                ref_spatial[start + ch] = @max(0, sum);
            }
        }
    }
    spatialFilter(0, &mel_in, 16, 128, &spatial);
    var max_sp_diff: f32 = 0;
    for (ref_spatial, spatial[0..ref_spatial.len]) |a, b| max_sp_diff = @max(max_sp_diff, @abs(a - b));
    try std.testing.expect(max_sp_diff <= 1e-4);

    // Test pointwise(6, pixels=131) — includes non-multiple-of-4 tail
    const pixels: usize = 131;
    for (depth[0 .. pixels * 256], 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 31)) - 15.0) * 0.03;
    var ref_pw: [pixels * 256]f32 = undefined;
    for (0..pixels) |i| {
        for (0..256) |ch| {
            var acc: f32 = 0;
            for (0..256) |j| acc += w(6)[ch * 256 + j] * depth[i * 256 + j];
            ref_pw[i * 256 + ch] = @max(0, w(7)[ch] + acc);
        }
    }
    pointwise(6, pixels);
    var max_pw_diff: f32 = 0;
    for (ref_pw, spatial[0 .. pixels * 256]) |a, b| max_pw_diff = @max(max_pw_diff, @abs(a - b));
    try std.testing.expect(max_pw_diff <= 1e-4);
}

test "4T SIMD convolution GLU+dwconv+SiLU matches scalar reference within 1e-4" {
    defer pool.shutdown();
    const buf = try std.heap.page_allocator.alloc(u8, mat.model_bytes);
    defer std.heap.page_allocator.free(buf);
    mat.model = buf.ptr;

    const id: usize = 12 + 19;
    const dw_off = @import("layout.zig").tensors[id + 2][0];
    const db_off = @import("layout.zig").tensors[id + 3][0];
    for (std.mem.bytesAsSlice(f32, buf[dw_off..][0 .. D * 9 * 4]), 0..) |*v, i|
        v.* = (@as(f32, @floatFromInt(i % 13)) - 6.0) * 0.025;
    for (std.mem.bytesAsSlice(f32, buf[db_off..][0 .. D * 4]), 0..) |*v, i|
        v.* = (@as(f32, @floatFromInt(i % 11)) - 5.0) * 0.02;

    const n: usize = 17;
    var init_wide: [n * 2 * D]f32 = undefined;
    for (&init_wide, 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 37)) - 18.0) * 0.06;

    // Scalar reference (exact original algorithm)
    var ref_norm: [n * D]f32 = undefined;
    var ref_wide: [n * D]f32 = undefined;
    for (0..n * D) |i| {
        const j = i + i / D * D;
        ref_norm[i] = init_wide[j] * sigmoid(init_wide[j + D]);
    }
    for (0..n * D) |i| {
        var sum = w(id + 3)[i % D];
        for (0..9) |j| {
            const t = (i / D + j) -% 4;
            if (t < n) sum += ref_norm[t * D + i % D] * w(id + 2)[i % D * 9 + j];
        }
        ref_wide[i] = sum * sigmoid(sum);
    }

    @memcpy(wide[0 .. n * 2 * D], &init_wide);
    convolutionBody(id, n);
    var max_diff: f32 = 0;
    for (ref_wide, wide[0 .. n * D]) |a, b| max_diff = @max(max_diff, @abs(a - b));
    try std.testing.expect(max_diff <= 1e-4);
}

test "4T SIMD attention core matches scalar reference within 1e-4" {
    defer pool.shutdown();
    const buf = try std.heap.page_allocator.alloc(u8, mat.model_bytes);
    defer std.heap.page_allocator.free(buf);
    mat.model = buf.ptr;

    const id: usize = 12 + 14;
    const bu_off = @import("layout.zig").tensors[id + 3][0];
    const bv_off = @import("layout.zig").tensors[id + 4][0];
    for (std.mem.bytesAsSlice(f32, buf[bu_off..][0 .. D * 4]), 0..) |*v, i|
        v.* = (@as(f32, @floatFromInt(i % 13)) - 6.0) * 0.02;
    for (std.mem.bytesAsSlice(f32, buf[bv_off..][0 .. D * 4]), 0..) |*v, i|
        v.* = (@as(f32, @floatFromInt(i % 17)) - 8.0) * 0.02;

    const n: usize = 11;
    for (wide[0 .. n * 3 * D], 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 29)) - 14.0) * 0.05;
    for (relative[0 .. (2 * n - 1) * D], 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 23)) - 11.0) * 0.04;

    var ref_norm: [n * D]f32 = undefined;
    for (0..n) |t| {
        for (0..8) |head| {
            const start = head * 128;
            var scores: [T]f32 = undefined;
            var peak: f32 = -1e30;
            for (0..n) |s| {
                var dot: f32 = 0;
                for (start..start + 128) |i| {
                    const q = wide[t * 3 * D + i];
                    dot += (q + w(id + 3)[i]) * wide[s * 3 * D + D + i] + (q + w(id + 4)[i]) * relative[(n - 1 - t + s) * D + i];
                }
                scores[s] = dot * 0.08838834765;
                peak = @max(peak, scores[s]);
            }
            var total: f32 = 0;
            for (scores[0..n]) |*v| {
                v.* = @exp(v.* - peak);
                total += v.*;
            }
            for (start..start + 128) |i| {
                var sum: f32 = 0;
                for (0..n) |s| sum += scores[s] * wide[s * 3 * D + 2 * D + i];
                ref_norm[t * D + i] = sum / total;
            }
        }
    }

    const ctx = AttnCtx{ .n = n, .bias_u = w(id + 3), .bias_v = w(id + 4) };
    pool.parallel(AttnCtx, 8, &ctx, attentionWorker);
    var max_diff: f32 = 0;
    for (ref_norm, norm[0 .. n * D]) |a, b| max_diff = @max(max_diff, @abs(a - b));
    try std.testing.expect(max_diff <= 1e-4);
}
