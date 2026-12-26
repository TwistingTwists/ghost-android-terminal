// Native file decoding packs only selected output rows once, before workers
// start. The table stays immutable until all decodes are finished. The server
// takes arbitrary masks per request, so it keeps the unpacked path.
const mat = @import("matrix.zig");
const offsets = @import("layout.zig").tensors;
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

pub fn prepare() callconv(.c) void {
    const allowed = &@import("decoder.zig").allowed;
    var used: usize = 0;
    for (groups) |group| {
        const first = used;
        for (0..group.rows) |row| {
            if (group.id == 577 and row < 8192 and allowed[row] == 0) continue;
            rows[used] = @intCast(row);
            const base = offsets[group.id][0] + 640 * row;
            for (0..160) |i| {
                const q: @Vector(4, i8) = @bitCast(mat.model[base + 4 * i ..][0..4].*);
                // All i8 codes are representable in f16. Apply scales only after
                // reduction, keeping the four f32 accumulation chains unchanged.
                tiles[used / lanes][i][used % lanes] = @floatFromInt(q);
            }
            used += 1;
        }
        ranges[group.id - 567] = .{ .start = first, .end = used };
    }
    // Last partial head tile still runs a full-width SIMD reduction.
    if (used % lanes != 0) {
        for (&tiles[used / lanes]) |*row| {
            @memset(row[used % lanes ..], @splat(0));
        }
    }
    prepared = true;
}

pub fn run(id: usize, scale: [*]const f32, bias: [*]const f32, x: [*]const f32, y: []f32, add: bool) void {
    const range = ranges[id - 567];
    var base = range.start;
    while (base < range.end) : (base += lanes) {
        var sum: [lanes]V = @splat(@splat(0));
        const tile = &tiles[base / lanes];
        for (tile, 0..) |*weights, i| {
            const input: V = x[4 * i ..][0..4].*;
            inline for (0..lanes) |k| {
                sum[k] += input * @as(V, @floatCast(weights[k]));
            }
        }
        for (0..@min(lanes, range.end - base)) |k| {
            const r = rows[base + k];
            y[r] = (if (add) y[r] else 0) + bias[r] + @reduce(.Add, sum[k]) * scale[r];
        }
    }
}
