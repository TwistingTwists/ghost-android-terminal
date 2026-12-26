const mat = @import("matrix.zig");
pub var tokens: [750]u16 = undefined;
pub var allowed: [8193]u8 = undefined;
pub fn sigmoid(x: f32) f32 {
    return 1 / (1 + @exp(@min(87, -x)));
}
fn tanh(x: f32) f32 {
    return 2 * sigmoid(2 * x) - 1;
}

const State = struct {
    h: [2][640]f32 = @splat(@splat(0)),
    c: [2][640]f32 = @splat(@splat(0)),
    prediction: [640]f32 = undefined,
    fn step(self: *State, token: usize) void {
        var input: [640]f32 = undefined;
        mat.embed(token, &input);
        for (0..2) |layer| {
            const id = 567 + 4 * layer;
            var g: [2560]f32 = undefined;
            mat.project(id, id + 2, &input, &g, false);
            mat.project(id + 1, id + 3, &self.h[layer], &g, true);
            for (0..640) |j| {
                const cell = self.c[layer][j] * sigmoid(g[j + 640]) + sigmoid(g[j]) * tanh(g[j + 1280]);
                self.c[layer][j] = cell;
                self.h[layer][j] = sigmoid(g[j + 1920]) * tanh(cell);
            }
            input = self.h[layer];
        }
        mat.project(575, 576, &input, &self.prediction, false);
    }
};

pub fn greedy(encoded: [*]const f32, frames: usize) usize {
    return greedyInto(encoded, frames, &tokens);
}
pub fn greedyInto(encoded: [*]const f32, frames: usize, dest: *[750]u16) usize {
    var state = State{};
    state.step(8192);
    var t: usize = 0;
    var count: usize = 0;
    var repeats: usize = 0;
    while (t < frames) {
        var joint: [640]f32 = undefined;
        for (&joint, 0..) |*v, i| v.* = @max(0, encoded[t * 640 + i] + state.prediction[i]);
        var logits: [8198]f32 = undefined;
        mat.project(577, 578, &joint, &logits, false);
        var best: usize = 8192;
        for (0..8192) |i| {
            if (allowed[i] != 0 and logits[i] > logits[best]) best = i;
        }
        var advance: usize = 0;
        for (1..5) |i| {
            if (logits[8193 + i] > logits[8193 + advance]) advance = i;
        }
        if (best != 8192) {
            dest[count] = @intCast(best);
            count += 1;
            repeats += 1;
            state.step(best);
        }
        if (best == 8192 or repeats >= 10) advance = @max(1, advance);
        if (advance > 0) repeats = 0;
        t += advance;
    }
    return count;
}
