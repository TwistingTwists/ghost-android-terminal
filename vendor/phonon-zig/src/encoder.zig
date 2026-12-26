const mat = @import("matrix.zig");
const w = mat.weights;
const linear = mat.linear;
const sigmoid = @import("decoder.zig").sigmoid;
const android = @import("builtin").abi == .android;
const D = 1024;
const T = 80;
var spatial: [300 * 64 * 256]f32 = undefined;
var depth: [150 * 32 * 256]f32 = undefined;
var x: [T * D]f32 = undefined;
var norm: [T * D]f32 = undefined;
var wide: [T * 4096]f32 = undefined;
var update: [T * D]f32 = undefined;
var positions: [2 * T * D]f32 = undefined;
var relative: [2 * T * D]f32 = undefined;

// Traverse channels in parallel, keeping the nine taps in their original
// order. Transpose once per stage, not once per spatial location.
fn spatialFilter(stage: usize, mel: [*]const f32, h: usize, width: usize, dst: [*]f32) void {
    var taps: [9][256]f32 = @splat(@splat(0));
    for (0..256) |ch| {
        for (0..9) |p| taps[p][ch] = w(stage * 2)[ch * 9 + p];
    }
    const cols = width / 2;
    for (0..(h + 1) / 2) |r| {
        for (0..cols) |c| {
            const row = dst[(r * cols + c) * 256 ..][0..256];
            @memcpy(row, w(stage * 2 + 1)[0..256]);
            for (0..9) |p| {
                const a = (r * 2 + p / 3) -% 1;
                const b = (c * 2 + p % 3) -% 1;
                if (a >= h or b >= width) continue;
                const j = a * width + b;
                for (0..64) |v| {
                    const ch = v * 4;
                    const src: mat.V = if (stage == 0) @splat(mel[j]) else mat.load(spatial[j * 256 + ch ..].ptr);
                    mat.store(row.ptr + ch, mat.load(row.ptr + ch) + mat.load(taps[p][ch..].ptr) * src);
                }
            }
            if (stage == 0) {
                for (row) |*value| value.* = @max(0, value.*);
            }
        }
    }
}

// Neighboring pixels reuse the same output-channel filters. Keep the four
// partial sums in each dot product intact for the original final reduction.
fn pointwise(id: usize, pixels: usize) void {
    var i: usize = 0;
    while (i < pixels) : (i += 4) {
        var ch: usize = 0;
        while (ch < 256) : (ch += 4) {
            var sums: [4][4]mat.V = @splat(@splat(@splat(0)));
            for (0..64) |j| {
                inline for (0..4) |a| {
                    const input = mat.load(depth[(i + a) * 256 + j * 4 ..].ptr);
                    inline for (0..4) |b| sums[a][b] += mat.load(w(id) + (ch + b) * 256 + j * 4) * input;
                }
            }
            inline for (0..4) |a| {
                inline for (0..4) |b| {
                    spatial[(i + a) * 256 + ch + b] = @max(0, w(id + 1)[ch + b] + @reduce(.Add, sums[a][b]));
                }
            }
        }
    }
}

fn subsample(mel: [*]const f32, frames: usize) usize {
    var h = frames;
    var width: usize = 128;
    for (0..3) |stage| {
        const rows = (h + 1) / 2;
        const cols = width / 2;
        const dst: [*]f32 = if (stage == 0) &spatial else &depth;
        if (android) {
            spatialFilter(stage, mel, h, width, dst);
        } else for (0..rows) |r| {
            for (0..cols) |c| {
                const start = (r * cols + c) * 256;
                for (0..256) |ch| {
                    var sum = w(stage * 2 + 1)[ch];
                    for (0..9) |p| {
                        const a = (r * 2 + p / 3) -% 1;
                        const b = (c * 2 + p % 3) -% 1;
                        if (a >= h or b >= width) continue;
                        const j = a * width + b;
                        sum += w(stage * 2)[ch * 9 + p] * (if (stage == 0) mel[j] else spatial[j * 256 + ch]);
                    }
                    dst[start + ch] = if (stage == 0) @max(0, sum) else sum;
                }
            }
        }
        if (stage > 0) {
            const id = 4 + 2 * stage;
            if (android) {
                pointwise(id, rows * cols);
            } else for (0..rows * cols) |i| {
                for (0..256) |ch| {
                    var acc: mat.V = @splat(0);
                    for (0..64) |j| acc += mat.load(w(id) + ch * 256 + j * 4) * mat.load(depth[i * 256 + j * 4 ..].ptr);
                    spatial[i * 256 + ch] = @max(0, w(id + 1)[ch] + @reduce(.Add, acc));
                }
            }
        }
        h = rows;
        width = cols;
    }
    for (0..h) |t| {
        for (0..4096) |i| wide[t * 4096 + i] = spatial[t * 4096 + (i % 16) * 256 + i / 16];
    }
    linear(10, &wide, &x, h, 4096, D);
    for (x[0 .. h * D], 0..) |*v, i| v.* += w(11)[i % D];
    return h;
}

fn normalize(id: usize, n: usize) void {
    for (0..n) |t| {
        const row = x[t * D ..][0..D];
        var mean: f32 = 0;
        for (row) |v| mean += v;
        mean /= D;
        var variance: f32 = 0;
        for (row) |v| variance += (v - mean) * (v - mean);
        const scale = 1 / @sqrt(variance / D + 1e-5);
        for (row, 0..) |v, i| norm[t * D + i] = (v - mean) * scale * w(id)[i] + w(id + 1)[i];
    }
}
fn residual(n: usize, scale: f32) void {
    for (x[0 .. n * D], 0..) |*v, i| v.* += scale * update[i];
}
fn feed(id: usize, n: usize) void {
    linear(id, &norm, &wide, n, D, 4096);
    for (wide[0 .. n * 4096]) |*v| v.* *= sigmoid(v.*);
    linear(id + 1, &wide, &update, n, 4096, D);
    residual(n, 0.5);
}

fn attention(id: usize, n: usize) void {
    linear(id, &norm, &wide, n, D, 3 * D);
    linear(id + 1, &positions, &relative, 2 * n - 1, D, D);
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
            if (android) {
                // Read 32 adjacent value channels on each visit to a key,
                // accumulating each channel in the original time order.
                for (0..4) |block| {
                    const base = start + block * 32;
                    var sums: [8]mat.V = @splat(@splat(0));
                    for (scores[0..n], 0..) |weight, s| {
                        const values = wide[s * 3 * D + 2 * D + base ..].ptr;
                        inline for (0..8) |v| sums[v] += @as(mat.V, @splat(weight)) * mat.load(values + v * 4);
                    }
                    inline for (0..8) |v| mat.store(norm[t * D + base + v * 4 ..].ptr, sums[v] / @as(mat.V, @splat(total)));
                }
            } else for (start..start + 128) |i| {
                var sum: f32 = 0;
                for (0..n) |s| sum += scores[s] * wide[s * 3 * D + 2 * D + i];
                norm[t * D + i] = sum / total;
            }
        }
    }
    linear(id + 2, &norm, &update, n, D, D);
    residual(n, 1);
}
fn convolution(id: usize, n: usize) void {
    linear(id, &norm, &wide, n, D, 2 * D);
    for (0..n * D) |i| {
        const j = i + i / D * D;
        norm[i] = wide[j] * sigmoid(wide[j + D]);
    }
    for (0..n * D) |i| {
        var sum = w(id + 3)[i % D];
        for (0..9) |j| {
            const t = (i / D + j) -% 4;
            if (t < n) sum += norm[t * D + i % D] * w(id + 2)[i % D * 9 + j];
        }
        wide[i] = sum * sigmoid(sum);
    }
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
    for (0..n * 640) |i| out[i] += w(565)[i % 640];
    return n;
}
