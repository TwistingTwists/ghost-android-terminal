const std = @import("std");
const builtin = @import("builtin");
const offsets = @import("layout.zig").tensors;
const pool = @import("pool.zig");

pub const model_bytes: usize = 255253016;
pub const gpu_base: usize = 4800512;
pub const gpu_end: usize = 236912640;

pub var model: [*]const u8 = undefined;
pub const V = @Vector(4, f32);

pub fn weights(id: usize) [*]const f32 {
    return plane(id, 0);
}

fn plane(id: usize, p: usize) [*]const f32 {
    return @ptrCast(@alignCast(model + offsets[id][p]));
}

pub inline fn load(x: [*]const f32) V {
    return x[0..4].*;
}

pub inline fn store(x: [*]f32, v: V) void {
    x[0..4].* = v;
}

fn byte(id: usize, i: usize) f32 {
    return @floatFromInt(@as(i8, @bitCast(model[offsets[id][0] + i])));
}

pub fn gpuOffsets(off: [4]usize) [4]u32 {
    return .{
        @intCast((off[0] - gpu_base) / 4),
        @intCast((off[1] - gpu_base) / 4),
        @intCast((off[2] - gpu_base) / 4),
        @intCast((off[3] - gpu_base) / 4),
    };
}

extern fn android_linear(offsets: *const [4]usize, input: [*]const f32, output: [*]f32, rows: usize, k: usize, n: usize) bool;

const LinearCtx = struct {
    id: usize,
    off: [4]usize,
    x: [*]const f32,
    y: [*]f32,
    rows: usize,
    k: usize,
    n: usize,
};

// 4T column-sharded, L1-blocked NEON matmul for int8 projections (and CPU
// ternary fallback when Vulkan is unavailable). Keeps each thread's panel
// (~16 KB) and row accumulators (~5 KB) completely inside L1D cache.
fn linearInt8Worker(tid: usize, n_threads: usize, ctx: *const LinearCtx) void {
    const k_blk: usize = 256;
    const r_blk: usize = 80;
    const tiles = ctx.n / 16;
    const tile_start = tid * tiles / n_threads;
    const tile_end = (tid + 1) * tiles / n_threads;
    if (tile_start >= tile_end) return;

    const w_bytes = model + ctx.off[0];
    const scales = plane(ctx.id, 1);
    const rows = ctx.rows;
    const k = ctx.k;
    const n = ctx.n;

    var panel_blk: [k_blk][4]V align(16) = undefined;
    var acc: [r_blk][4]V align(16) = undefined;

    for (tile_start..tile_end) |tile_idx| {
        const col = tile_idx * 16;
        const sc: [4]V = .{
            load(scales + col + 0),
            load(scales + col + 4),
            load(scales + col + 8),
            load(scales + col + 12),
        };
        var r_base: usize = 0;
        while (r_base < rows) : (r_base += r_blk) {
            const r_len = @min(rows - r_base, r_blk);
            @memset(acc[0..r_len], @splat(@splat(0)));

            var p0: usize = 0;
            while (p0 < k) : (p0 += k_blk) {
                const p_len = @min(k - p0, k_blk);
                for (0..p_len) |dp| {
                    const row_ptr = w_bytes + (p0 + dp) * n + col;
                    const q0: @Vector(4, i8) = @bitCast(row_ptr[0..4].*);
                    const q1: @Vector(4, i8) = @bitCast(row_ptr[4..8].*);
                    const q2: @Vector(4, i8) = @bitCast(row_ptr[8..12].*);
                    const q3: @Vector(4, i8) = @bitCast(row_ptr[12..16].*);
                    panel_blk[dp] = .{
                        @floatFromInt(q0),
                        @floatFromInt(q1),
                        @floatFromInt(q2),
                        @floatFromInt(q3),
                    };
                }

                var r: usize = 0;
                while (r < r_len) : (r += 4) {
                    const r0 = r;
                    const r1 = @min(r + 1, r_len - 1);
                    const r2 = @min(r + 2, r_len - 1);
                    const r3 = @min(r + 3, r_len - 1);
                    var sums: [4][4]V = .{ acc[r0], acc[r1], acc[r2], acc[r3] };
                    const x0 = ctx.x + (r_base + r0) * k + p0;
                    const x1 = ctx.x + (r_base + r1) * k + p0;
                    const x2 = ctx.x + (r_base + r2) * k + p0;
                    const x3 = ctx.x + (r_base + r3) * k + p0;

                    var dp: usize = 0;
                    while (dp + 4 <= p_len) : (dp += 4) {
                        const xv0 = load(x0 + dp);
                        const xv1 = load(x1 + dp);
                        const xv2 = load(x2 + dp);
                        const xv3 = load(x3 + dp);
                        inline for (0..4) |u| {
                            const w = panel_blk[dp + u];
                            const s0: V = @splat(xv0[u]);
                            const s1: V = @splat(xv1[u]);
                            const s2: V = @splat(xv2[u]);
                            const s3: V = @splat(xv3[u]);
                            inline for (0..4) |b| {
                                sums[0][b] += s0 * w[b];
                                sums[1][b] += s1 * w[b];
                                sums[2][b] += s2 * w[b];
                                sums[3][b] += s3 * w[b];
                            }
                        }
                    }
                    while (dp < p_len) : (dp += 1) {
                        const w = panel_blk[dp];
                        const s0: V = @splat(x0[dp]);
                        const s1: V = @splat(x1[dp]);
                        const s2: V = @splat(x2[dp]);
                        const s3: V = @splat(x3[dp]);
                        inline for (0..4) |b| {
                            sums[0][b] += s0 * w[b];
                            sums[1][b] += s1 * w[b];
                            sums[2][b] += s2 * w[b];
                            sums[3][b] += s3 * w[b];
                        }
                    }

                    acc[r0] = sums[0];
                    if (r + 1 < r_len) acc[r + 1] = sums[1];
                    if (r + 2 < r_len) acc[r + 2] = sums[2];
                    if (r + 3 < r_len) acc[r + 3] = sums[3];
                }
            }

            for (0..r_len) |r| {
                const dst = ctx.y + (r_base + r) * n + col;
                inline for (0..4) |b| store(dst + b * 4, acc[r][b] * sc[b]);
            }
        }
    }
}

fn linearTernaryWorker(tid: usize, n_threads: usize, ctx: *const LinearCtx) void {
    const k_blk: usize = 256;
    const r_blk: usize = 80;
    const tiles = ctx.n / 16;
    const tile_start = tid * tiles / n_threads;
    const tile_end = (tid + 1) * tiles / n_threads;
    if (tile_start >= tile_end) return;

    const off = ctx.off;
    const lo = plane(ctx.id, 2);
    const hi = plane(ctx.id, 3);
    const rows = ctx.rows;
    const k = ctx.k;
    const n = ctx.n;

    var panel_blk: [k_blk][4]V align(16) = undefined;
    var acc: [r_blk][4]V align(16) = undefined;

    for (tile_start..tile_end) |tile_idx| {
        const col = tile_idx * 16;
        var r_base: usize = 0;
        while (r_base < rows) : (r_base += r_blk) {
            const r_len = @min(rows - r_base, r_blk);
            @memset(acc[0..r_len], @splat(@splat(0)));

            var p0: usize = 0;
            while (p0 < k) : (p0 += k_blk) {
                const p_len = @min(k - p0, k_blk);
                for (0..p_len) |dp| {
                    const base = (p0 + dp) * n + col;
                    const signs: u32 = @bitCast(model[off[0] + base / 4 ..][0..4].*);
                    const flags: u16 = @bitCast(model[off[1] + base / 8 ..][0..2].*);
                    inline for (0..16) |j| {
                        const code: i32 = @intCast((signs >> (2 * j)) & 3);
                        const scale = if (flags & (@as(u16, 1) << j) != 0) hi[col + j] else lo[col + j];
                        panel_blk[dp][j / 4][j % 4] = @as(f32, @floatFromInt(code - 1)) * scale;
                    }
                }

                var r: usize = 0;
                while (r < r_len) : (r += 4) {
                    const r0 = r;
                    const r1 = @min(r + 1, r_len - 1);
                    const r2 = @min(r + 2, r_len - 1);
                    const r3 = @min(r + 3, r_len - 1);
                    var sums: [4][4]V = .{ acc[r0], acc[r1], acc[r2], acc[r3] };
                    const x0 = ctx.x + (r_base + r0) * k + p0;
                    const x1 = ctx.x + (r_base + r1) * k + p0;
                    const x2 = ctx.x + (r_base + r2) * k + p0;
                    const x3 = ctx.x + (r_base + r3) * k + p0;

                    for (0..p_len) |dp| {
                        const w = panel_blk[dp];
                        const s0: V = @splat(x0[dp]);
                        const s1: V = @splat(x1[dp]);
                        const s2: V = @splat(x2[dp]);
                        const s3: V = @splat(x3[dp]);
                        inline for (0..4) |b| {
                            sums[0][b] += s0 * w[b];
                            sums[1][b] += s1 * w[b];
                            sums[2][b] += s2 * w[b];
                            sums[3][b] += s3 * w[b];
                        }
                    }

                    acc[r0] = sums[0];
                    if (r + 1 < r_len) acc[r + 1] = sums[1];
                    if (r + 2 < r_len) acc[r + 2] = sums[2];
                    if (r + 3 < r_len) acc[r + 3] = sums[3];
                }
            }

            for (0..r_len) |r| {
                const dst = ctx.y + (r_base + r) * n + col;
                inline for (0..4) |b| store(dst + b * 4, acc[r][b]);
            }
        }
    }
}

pub fn linear(id: usize, x: [*]const f32, y: [*]f32, rows: usize, k: usize, n: usize) void {
    const off = offsets[id];
    if (builtin.abi == .android and off[2] != 0 and android_linear(&off, x, y, rows, k, n)) return;
    if (rows == 0 or n == 0) return;
    const ctx = LinearCtx{ .id = id, .off = off, .x = x, .y = y, .rows = rows, .k = k, .n = n };
    if (off[2] == 0) {
        pool.parallel(LinearCtx, n / 16, &ctx, linearInt8Worker);
    } else {
        pool.parallel(LinearCtx, n / 16, &ctx, linearTernaryWorker);
    }
}

pub fn embed(token: usize, out: *[640]f32) void {
    const sc: V = @splat(plane(566, 1)[token]);
    const src = model + offsets[566][0] + token * 640;
    var i: usize = 0;
    while (i < 640) : (i += 4) {
        const q: @Vector(4, i8) = @bitCast(src[i..][0..4].*);
        store(out[i..].ptr, @as(V, @floatFromInt(q)) * sc);
    }
}

const native_file = builtin.os.tag == .macos or builtin.abi == .android;
const projection = @import("packed_decoder.zig");
comptime {
    if (native_file) @export(&projection.prepare, .{ .name = "prepare_decoder" });
}

pub fn project(id: usize, bias: usize, x: [*]const f32, y: []f32, add: bool) void {
    if (native_file and projection.prepared) return projection.run(id, plane(id, 1), weights(bias), x, y, add);
    for (y, 0..) |*v, r| {
        var sum: V = @splat(0);
        for (0..160) |i| {
            const q: @Vector(4, i8) = @bitCast(model[offsets[id][0] + r * 640 + 4 * i ..][0..4].*);
            sum += @as(V, @floatFromInt(q)) * load(x + 4 * i);
        }
        v.* = (if (add) v.* else 0) + weights(bias)[r] + @reduce(.Add, sum) * plane(id, 1)[r];
    }
}

fn scalarLinearRef(id: usize, x: [*]const f32, y: [*]f32, rows: usize, k: usize, n: usize) void {
    const off = offsets[id];
    for (0..rows) |r| {
        for (0..n) |c| {
            var sum: f32 = 0;
            for (0..k) |p| {
                const base = p * n + c;
                if (off[2] == 0) {
                    sum += x[r * k + p] * (byte(id, base) * plane(id, 1)[c]);
                } else {
                    const signs: u32 = @bitCast(model[off[0] + (base / 16) * 4 ..][0..4].*);
                    const flags: u16 = @bitCast(model[off[1] + (base / 16) * 2 ..][0..2].*);
                    const bit: u4 = @intCast(base % 16);
                    const code: i32 = @intCast((signs >> (@as(u5, bit) * 2)) & 3);
                    const scale = if (flags & (@as(u16, 1) << bit) != 0) plane(id, 3)[c] else plane(id, 2)[c];
                    sum += x[r * k + p] * (@as(f32, @floatFromInt(code - 1)) * scale);
                }
            }
            y[r * n + c] = sum;
        }
    }
}

// Verify every packed projection against the portable reduction. Disabled
// head logits are never read by greedy() and need not be materialized.
test "native packed decoder keeps enabled and duration logits bit-identical" {
    if (!native_file) return error.SkipZigTest;
    defer pool.shutdown();
    const buf = try std.heap.page_allocator.alloc(u8, model_bytes);
    defer std.heap.page_allocator.free(buf);
    model = buf.ptr;

    const allowed = &@import("decoder.zig").allowed;
    const tables = [_]struct { id: usize, bias: usize, len: usize }{
        .{ .id = 567, .bias = 569, .len = 2560 }, .{ .id = 568, .bias = 570, .len = 2560 },
        .{ .id = 571, .bias = 573, .len = 2560 }, .{ .id = 572, .bias = 574, .len = 2560 },
        .{ .id = 575, .bias = 576, .len = 640 },  .{ .id = 577, .bias = 578, .len = 8198 },
    };
    for (tables) |t| {
        for (buf[offsets[t.id][0]..][0 .. t.len * 640], 0..) |*b, i| b.* = @truncate(i * 73 + i / 7);
        @memset(std.mem.bytesAsSlice(f32, buf[offsets[t.id][1]..][0 .. 4 * t.len]), 0.0125);
        @memset(std.mem.bytesAsSlice(f32, buf[offsets[t.bias][0]..][0 .. 4 * t.len]), 0.007);
    }
    var input: [640]f32 = undefined;
    for (&input, 0..) |*v, i| v.* = @as(f32, @floatFromInt(i % 53)) / 52 - 0.5;
    defer projection.prepared = false;
    for ([_]usize{ 1, 3, 8193 }) |stride| {
        for (allowed, 0..) |*v, i| v.* = @intFromBool(i % stride == 0);
        projection.prepare();
        for (tables) |t| {
            var reference: [8198]f32 = @splat(0.03);
            var actual = reference;
            const add = t.id == 568 or t.id == 572;
            projection.prepared = false;
            project(t.id, t.bias, &input, reference[0..t.len], add);
            projection.prepared = true;
            project(t.id, t.bias, &input, actual[0..t.len], add);
            for (0..t.len) |r| {
                if (t.id == 577 and r < 8192 and allowed[r] == 0) continue;
                try std.testing.expectEqual(reference[r], actual[r]);
            }
        }
    }
}

test "4T SIMD int8 and ternary linear match scalar reference within 1e-4" {
    defer pool.shutdown();
    const buf = try std.heap.page_allocator.alloc(u8, model_bytes);
    defer std.heap.page_allocator.free(buf);
    model = buf.ptr;

    // Test int8 linear(10) [rows=9, k=4096, n=1024] and linear(564) [rows=13, k=1024, n=640]
    for (buf[offsets[10][0]..][0 .. 4096 * 1024], 0..) |*b, i| b.* = @truncate(i * 31 + i / 17);
    const sc10 = std.mem.bytesAsSlice(f32, buf[offsets[10][1]..][0 .. 1024 * 4]);
    for (sc10, 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 19)) - 9.0) * 0.0005;

    for (buf[offsets[564][0]..][0 .. 1024 * 640], 0..) |*b, i| b.* = @truncate(i * 29 + i / 13);
    const sc564 = std.mem.bytesAsSlice(f32, buf[offsets[564][1]..][0 .. 640 * 4]);
    for (sc564, 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 23)) - 11.0) * 0.0007;

    var x10: [9 * 4096]f32 = undefined;
    for (&x10, 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 41)) - 20.0) * 0.025;
    var y10_ref: [9 * 1024]f32 = undefined;
    var y10_opt: [9 * 1024]f32 = undefined;
    scalarLinearRef(10, &x10, &y10_ref, 9, 4096, 1024);
    linear(10, &x10, &y10_opt, 9, 4096, 1024);
    var max_diff10: f32 = 0;
    for (y10_ref, y10_opt) |a, b| max_diff10 = @max(max_diff10, @abs(a - b));
    try std.testing.expect(max_diff10 <= 1e-4);

    var x564: [13 * 1024]f32 = undefined;
    for (&x564, 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 37)) - 18.0) * 0.03;
    var y564_ref: [13 * 640]f32 = undefined;
    var y564_opt: [13 * 640]f32 = undefined;
    scalarLinearRef(564, &x564, &y564_ref, 13, 1024, 640);
    linear(564, &x564, &y564_opt, 13, 1024, 640);
    var max_diff564: f32 = 0;
    for (y564_ref, y564_opt) |a, b| max_diff564 = @max(max_diff564, @abs(a - b));
    try std.testing.expect(max_diff564 <= 1e-4);

    // Test ternary CPU fallback on tensor 27 (relative_k_proj, k=1024, n=1024)
    const tid: usize = 27;
    const toff = offsets[tid];
    for (buf[toff[0]..toff[1]], 0..) |*b, i| b.* = @truncate((i * 19 + 5) & 0xFF);
    for (buf[toff[1]..toff[2]], 0..) |*b, i| b.* = @truncate((i * 11 + 3) & 0xFF);
    const lo = std.mem.bytesAsSlice(f32, buf[toff[2]..][0 .. 1024 * 4]);
    const hi = std.mem.bytesAsSlice(f32, buf[toff[3]..][0 .. 1024 * 4]);
    for (lo, hi, 0..) |*a, *b, i| {
        a.* = (@as(f32, @floatFromInt(i % 13)) + 1.0) * 0.001;
        b.* = (@as(f32, @floatFromInt(i % 17)) + 1.0) * 0.002;
    }
    var xt: [5 * 1024]f32 = undefined;
    for (&xt, 0..) |*v, i| v.* = (@as(f32, @floatFromInt(i % 31)) - 15.0) * 0.02;
    var yt_ref: [5 * 1024]f32 = undefined;
    var yt_opt: [5 * 1024]f32 = undefined;
    scalarLinearRef(tid, &xt, &yt_ref, 5, 1024, 1024);
    linear(tid, &xt, &yt_opt, 5, 1024, 1024);
    var max_difft: f32 = 0;
    for (yt_ref, yt_opt) |a, b| max_difft = @max(max_difft, @abs(a - b));
    try std.testing.expect(max_difft <= 1e-4);
}

test "gpu_base subtraction maps all 216 ternary tensors identically into GPU buffer slice" {
    try std.testing.expectEqual(@as(usize, 0), gpu_base % 16384);
    try std.testing.expectEqual(@as(usize, 0), gpu_end % 16384);
    const buf = try std.heap.page_allocator.alloc(u8, model_bytes);
    defer std.heap.page_allocator.free(buf);
    const gpu_slice = buf[gpu_base..gpu_end];
    const gpu_words = std.mem.bytesAsSlice(u32, gpu_slice);
    const full_words = std.mem.bytesAsSlice(u32, buf);

    var ternary_count: usize = 0;
    for (offsets, 0..) |off, idx| {
        if (off[2] == 0) continue;
        ternary_count += 1;
        try std.testing.expect(off[0] >= gpu_base);
        try std.testing.expect(off[1] > off[0]);
        try std.testing.expect(off[2] > off[1]);
        try std.testing.expect(off[3] > off[2]);
        try std.testing.expect(off[3] + 4096 <= gpu_end);
        for (off) |o| try std.testing.expectEqual(@as(usize, 0), o % 4);
        const rel = gpuOffsets(off);
        // Write distinct sentinel words at each tensor's 4 planes and verify
        // GPU relative word indexing reads the exact same word as full-file indexing.
        for (0..4) |p| {
            const sentinel: u32 = @intCast((idx << 4) | p);
            full_words[off[p] / 4] = sentinel;
            try std.testing.expectEqual(sentinel, gpu_words[rel[p]]);
        }
    }
    try std.testing.expectEqual(@as(usize, 216), ternary_count);
}
