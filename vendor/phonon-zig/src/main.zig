const matrix = @import("matrix.zig");
const decoder = @import("decoder.zig");
var audio: [96000]f32 = undefined;
var features: [600 * 128]f32 = undefined;
var encoded: [80 * 640]f32 = undefined;
export fn model() usize {
    return @intFromPtr(&matrix.model);
}
export fn pcm() usize {
    return @intFromPtr(&audio);
}
export fn mask() usize {
    return @intFromPtr(&decoder.allowed);
}
export fn result() usize {
    return @intFromPtr(&decoder.tokens);
}

export fn transcribe(len: usize) usize {
    const frames = @import("mel.zig").compute(audio[0..len], &features);
    const n = @import("encoder.zig").encode(&features, frames, &encoded);
    return decoder.greedy(&encoded, n);
}
