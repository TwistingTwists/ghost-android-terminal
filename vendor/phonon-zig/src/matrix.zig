const offsets = @import("layout.zig").tensors;
pub var model: [255253016]u8 align(16) = undefined;
pub const V = @Vector(4, f32);
pub fn weights(id: usize) [*]const f32 {
    return plane(id, 0);
}
fn plane(id: usize, p: usize) [*]const f32 {
    return @ptrCast(@alignCast(model[offsets[id][p]..].ptr));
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

extern fn android_linear(offsets: *const [4]usize, input: [*]const f32, output: [*]f32, rows: usize, k: usize, n: usize) bool;
// Decode one narrow column panel once, then reuse it across time steps.
var panel: [4096][4]V = undefined;
pub fn linear(id: usize, x: [*]const f32, y: [*]f32, rows: usize, k: usize, n: usize) void {
    const off = offsets[id];
    if (@import("builtin").abi == .android and off[2] != 0 and android_linear(&off, x, y, rows, k, n)) return;
    var col: usize = 0;
    while (col < n) : (col += 16) {
        for (0..k) |p| {
            const base = p * n + col;
            if (off[2] == 0) {
                inline for (0..16) |j| panel[p][j / 4][j % 4] = byte(id, base + j) * plane(id, 1)[col + j];
            } else {
                const signs: u32 = @bitCast(model[off[0] + base / 4 ..][0..4].*);
                const flags: u16 = @bitCast(model[off[1] + base / 8 ..][0..2].*);
                inline for (0..16) |j| {
                    const code: i32 = @intCast((signs >> (2 * j)) & 3);
                    const scale = if (flags & (1 << j) != 0) plane(id, 3)[col + j] else plane(id, 2)[col + j];
                    panel[p][j / 4][j % 4] = @as(f32, @floatFromInt(code - 1)) * scale;
                }
            }
        }
        // Scratch buffers have three spare rows for the last tile.
        var r: usize = 0;
        while (r < rows) : (r += 4) {
            var sums: [4][4]V = @splat(@splat(@splat(0)));
            for (0..k) |p| {
                inline for (0..4) |a| {
                    const v: V = @splat(x[(@min(r + a, rows - 1)) * k + p]);
                    inline for (0..4) |b| sums[a][b] += v * panel[p][b];
                }
            }
            inline for (0..4) |a| {
                inline for (0..4) |b| store(y + (r + a) * n + col + b * 4, sums[a][b]);
            }
        }
    }
}

pub fn embed(token: usize, out: *[640]f32) void {
    for (out, 0..) |*v, i| v.* = byte(566, token * 640 + i) * plane(566, 1)[token];
}
const native_file = @import("builtin").os.tag == .macos or @import("builtin").abi == .android;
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

// Verify every packed projection against the portable reduction. Disabled
// head logits are never read by greedy() and need not be materialized.
test "native packed decoder keeps enabled and duration logits bit-identical" {
    if (!native_file) return error.SkipZigTest;
    const std = @import("std");
    const allowed = &@import("decoder.zig").allowed;
    const tables = [_]struct { id: usize, bias: usize, len: usize }{
        .{ .id = 567, .bias = 569, .len = 2560 }, .{ .id = 568, .bias = 570, .len = 2560 },
        .{ .id = 571, .bias = 573, .len = 2560 }, .{ .id = 572, .bias = 574, .len = 2560 },
        .{ .id = 575, .bias = 576, .len = 640 },  .{ .id = 577, .bias = 578, .len = 8198 },
    };
    for (tables) |t| {
        for (model[offsets[t.id][0]..][0 .. t.len * 640], 0..) |*b, i| b.* = @truncate(i * 73 + i / 7);
        @memset(std.mem.bytesAsSlice(f32, model[offsets[t.id][1]..][0 .. 4 * t.len]), 0.0125);
        @memset(std.mem.bytesAsSlice(f32, model[offsets[t.bias][0]..][0 .. 4 * t.len]), 0.007);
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
