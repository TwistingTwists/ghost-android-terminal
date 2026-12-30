// Native file decoding packs only selected output rows once, before workers
// start. f16 tiles give single-instruction NEON fcvtl widening on ARM64 while
// keeping the four f32 accumulation chains bit-identical to matrix.project.
const mat = @import("matrix.zig");
const offsets = @import("layout.zig").tensors;
const pool = @import("pool.zig");
const V = @Vector(4, f32);
const lanes = 8;
const Tile = [160][lanes]@Vector(4, f16);
const groups = [_]struct { id: usize, rows: usize }{
    .{ .id = 567, .rows = 2560 }, .{ .id = 568, .rows = 2560 },
    .{ .id = 571, .rows = 2560 }, .{ .id = 572, .rows = 2560 },
    .{ .id = 575, .rows = 640 },  .{ .id = 577, .rows = 8198 },
};
const max_rows = 4 * 2560 + 640 + 8200;
var tiles: [max_rows / lanes]Tile align(128) = undefined;
var rows: [max_rows]u16 = undefined;
var ranges: [12]struct { start: usize, end: usize } = undefined;
pub var prepared = false;

const PackCtx = struct {
    group_id: usize,
    start: usize,
    end: usize,
};

fn packWorker(tid: usize, n_threads: usize, ctx: *const PackCtx) void {
    const total_tiles = (ctx.end - ctx.start + lanes - 1) / lanes;
    const t_start = tid * total_tiles / n_threads;
    const t_end = (tid + 1) * total_tiles / n_threads;
    const start_tile = ctx.start / lanes;
    const w_base = offsets[ctx.group_id][0];

    for (t_start..t_end) |t_rel| {
        const base = ctx.start + t_rel * lanes;
        const dst_tile = &tiles[start_tile + t_rel];
        const count = @min(lanes, ctx.end - base);
        for (0..count) |lane| {
            const row_base = w_base + 640 * @as(usize, rows[base + lane]);
            for (0..160) |i| {
                const q: @Vector(4, i8) = @bitCast(mat.model[row_base + 4 * i ..][0..4].*);
                dst_tile[i][lane] = @floatFromInt(q);
            }
        }
        if (count < lanes) {
            for (dst_tile) |*row_vec| {
                @memset(row_vec[count..], @splat(0));
            }
        }
    }
}

pub fn prepare() callconv(.c) void {
    const allowed = &@import("decoder.zig").allowed;
    var used: usize = 0;
    for (groups) |group| {
        const first = used;
        for (0..group.rows) |row| {
            if (group.id == 577 and row < 8192 and allowed[row] == 0) continue;
            rows[used] = @intCast(row);
            used += 1;
        }
        ranges[group.id - 567] = .{ .start = first, .end = used };
        const total_tiles = (used - first + lanes - 1) / lanes;
        if (total_tiles > 0) {
            const ctx = PackCtx{ .group_id = group.id, .start = first, .end = used };
            pool.parallel(PackCtx, total_tiles, &ctx, packWorker);
        }
    }
    prepared = true;
}

const RunCtx = struct {
    start: usize,
    end: usize,
    scale: [*]const f32,
    bias: [*]const f32,
    x: [*]const f32,
    y: []f32,
    add: bool,
};

fn runWorker(tid: usize, n_threads: usize, ctx: *const RunCtx) void {
    const total_tiles = (ctx.end - ctx.start + lanes - 1) / lanes;
    const t_start = tid * total_tiles / n_threads;
    const t_end = (tid + 1) * total_tiles / n_threads;
    const start_tile = ctx.start / lanes;

    for (t_start..t_end) |t_rel| {
        const base = ctx.start + t_rel * lanes;
        const tile = &tiles[start_tile + t_rel];
        var sum: [lanes]V = @splat(@splat(0));
        for (tile, 0..) |*weights, i| {
            const input: V = ctx.x[4 * i ..][0..4].*;
            inline for (0..lanes) |k| {
                sum[k] += input * @as(V, @floatCast(weights[k]));
            }
        }
        const count = @min(lanes, ctx.end - base);
        for (0..count) |k| {
            const r = rows[base + k];
            ctx.y[r] = (if (ctx.add) ctx.y[r] else 0) + ctx.bias[r] + @reduce(.Add, sum[k]) * ctx.scale[r];
        }
    }
}

pub fn run(id: usize, scale: [*]const f32, bias: [*]const f32, x: [*]const f32, y: []f32, add: bool) void {
    const range = ranges[id - 567];
    if (range.start >= range.end) return;
    const total_tiles = (range.end - range.start + lanes - 1) / lanes;
    const ctx = RunCtx{
        .start = range.start,
        .end = range.end,
        .scale = scale,
        .bias = bias,
        .x = x,
        .y = y,
        .add = add,
    };
    pool.parallel(RunCtx, total_tiles, &ctx, runWorker);
}
