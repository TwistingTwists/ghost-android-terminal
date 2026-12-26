const pi = @import("std").math.pi;
fn float(x: usize) f32 {
    return @floatFromInt(x);
}
fn edge(i: usize) f32 {
    const m = float(i) * (15 + 27 * @log(@as(f32, 8)) / @log(@as(f32, 6.4))) / 129;
    return if (m < 15) m * 200 / 3 else 1000 * @exp((m - 15) * @log(@as(f32, 6.4)) / 27);
}

// Centered 400-sample Hann, radix-2 FFT, area-normalized Slaney filters.
pub fn compute(audio: []const f32, out: [*]f32) usize {
    const frames = audio.len / 160;
    var cos: [256]f32 = undefined;
    var sin: [256]f32 = undefined;
    for (0..256) |i| {
        cos[i] = @cos(pi * float(i) / 256);
        sin[i] = -@sin(pi * float(i) / 256);
    }
    var window: [400]f32 = undefined;
    for (&window, 0..) |*v, i| v.* = 0.5 - 0.5 * @cos(2 * pi * float(i) / 399);
    var edges: [130]f32 = undefined;
    for (&edges, 0..) |*v, i| v.* = edge(i);

    // Each SIMD lane carries one frame, preserving the scalar FFT and
    // filter summation order. Ignore unused lanes in the last block.
    const Vec = @Vector(4, f32);
    var frame: usize = 0;
    while (frame < frames) : (frame += 4) {
        var re: [512]Vec = @splat(@splat(0));
        var im: [512]Vec = @splat(@splat(0));
        for (window, 0..) |w, i| {
            var samples: Vec = @splat(0);
            inline for (0..4) |lane| {
                const j = (160 * (frame + lane) + i) -% 200;
                if (j < audio.len) samples[lane] = audio[j] - if (j > 0) 0.97 * audio[j - 1] else 0;
            }
            re[@bitReverse(@as(u9, @intCast(i + 56)))] = @as(Vec, @splat(w)) * samples;
        }
        inline for (0..9) |stage| {
            const half = 1 << stage;
            for (0..256) |i| {
                const a = i + i / half * half;
                const b = a + half;
                const k = i % half * (256 / half);
                const ck: Vec = @splat(cos[k]);
                const sk: Vec = @splat(sin[k]);
                const r = re[b] * ck - im[b] * sk;
                const s = im[b] * ck + re[b] * sk;
                re[b] = re[a] - r;
                im[b] = im[a] - s;
                re[a] += r;
                im[a] += s;
            }
        }
        for (0..128) |m| {
            const l = edges[m];
            const c = edges[m + 1];
            const h = edges[m + 2];
            var power: Vec = @splat(0);
            var k: usize = @intFromFloat(l / 31.25);
            while (k <= 256 and float(k) * 31.25 < h) : (k += 1) {
                const f = float(k) * 31.25;
                const weight: Vec = @splat(@max(0, @min((f - l) / (c - l), (h - f) / (h - c))));
                power += weight * (re[k] * re[k] + im[k] * im[k]);
            }
            inline for (0..4) |lane| {
                if (frame + lane < frames) out[(frame + lane) * 128 + m] = @log(power[lane] * 2 / (h - l) + 0x1p-24);
            }
        }
    }
    for (0..32) |m| {
        var mean: Vec = @splat(0);
        for (0..frames) |t| mean += @as(Vec, out[t * 128 + m * 4 ..][0..4].*);
        mean /= @as(Vec, @splat(float(frames)));
        var sum: Vec = @splat(0);
        for (0..frames) |t| {
            const d = @as(Vec, out[t * 128 + m * 4 ..][0..4].*) - mean;
            sum += d * d;
        }
        const inv = @as(Vec, @splat(1)) / (@sqrt(sum / @as(Vec, @splat(float(frames - 1)))) + @as(Vec, @splat(1e-5)));
        for (0..frames) |t| {
            const target = out[t * 128 + m * 4 ..][0..4];
            target.* = (@as(Vec, target.*) - mean) * inv;
        }
    }
    return frames;
}

test "partial FFT blocks keep the frame count and respect output bounds" {
    const std = @import("std");
    const audio: [160 * 8]f32 = @splat(0);
    var output: [128 * 8 + 1]f32 = @splat(0);
    for (2..9) |frames| {
        const end = frames * 128;
        output[end] = -222;
        const count = compute(audio[0 .. frames * 160], &output);
        try std.testing.expectEqual(frames, count);
        try std.testing.expectEqual(@as(f32, -222), output[end]);
        for (output[0..end]) |value| try std.testing.expect(std.math.isFinite(value));
    }
}
