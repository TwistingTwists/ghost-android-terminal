const std = @import("std");
const builtin = @import("builtin");

pub const max_threads: usize = 4;
const max_workers: usize = max_threads - 1;
const use_bionic_pthread = builtin.abi == .android;
const use_linux_futex = builtin.os.tag == .linux;

extern fn pthread_create(
    thread: *usize,
    attr: ?*const anyopaque,
    start: *const fn (?*anyopaque) callconv(.c) ?*anyopaque,
    arg: ?*anyopaque,
) c_int;
extern fn pthread_join(thread: usize, retval: ?*?*anyopaque) c_int;

const WorkFn = *const fn (tid: usize, n_threads: usize, ctx: *const anyopaque) void;

const Handle = if (use_bionic_pthread) usize else std.Thread;

var handles: [max_workers]Handle = undefined;
var spawned_workers: usize = 0;
var started: bool = false;

var active_fn: WorkFn = undefined;
var active_ctx: *const anyopaque = undefined;
var active_threads: usize = 1;

var epoch: std.atomic.Value(u32) align(64) = .init(0);
var remaining: std.atomic.Value(u32) align(64) = .init(0);
var sleeping: std.atomic.Value(u32) align(64) = .init(0);
var main_waiting: std.atomic.Value(u32) align(64) = .init(0);
var stop: std.atomic.Value(bool) align(64) = .init(false);

inline fn futexWait(addr: *std.atomic.Value(u32), expected: u32) void {
    if (use_linux_futex) {
        const linux = std.os.linux;
        _ = linux.futex_4arg(@ptrCast(&addr.raw), .{ .cmd = .WAIT, .private = true }, expected, null);
    } else {
        std.Thread.yield() catch {};
    }
}

inline fn futexWake(addr: *std.atomic.Value(u32), count: u32) void {
    if (use_linux_futex) {
        const linux = std.os.linux;
        _ = linux.futex_3arg(@ptrCast(&addr.raw), .{ .cmd = .WAKE, .private = true }, count);
    }
}

fn workerLoop(tid: usize) void {
    var seen: u32 = 0;
    while (true) {
        var g = epoch.load(.acquire);
        if (g == seen) {
            var spins: usize = 0;
            while (spins < 16000) : (spins += 1) {
                std.atomic.spinLoopHint();
                g = epoch.load(.acquire);
                if (g != seen) break;
            }
            while (g == seen) {
                if (stop.load(.acquire)) return;
                _ = sleeping.fetchAdd(1, .seq_cst);
                g = epoch.load(.seq_cst);
                if (g == seen and !stop.load(.seq_cst)) {
                    futexWait(&epoch, seen);
                }
                _ = sleeping.fetchSub(1, .monotonic);
                g = epoch.load(.acquire);
            }
        }
        if (stop.load(.acquire)) return;
        seen = g;
        const n = active_threads;
        if (tid < n) {
            active_fn(tid, n, active_ctx);
        }
        if (remaining.fetchSub(1, .seq_cst) == 1) {
            if (main_waiting.load(.seq_cst) != 0) {
                futexWake(&remaining, 1);
            }
        }
    }
}

fn bionicEntry(arg: ?*anyopaque) callconv(.c) ?*anyopaque {
    const tid = @intFromPtr(arg);
    workerLoop(tid);
    return null;
}

fn zigEntry(tid: usize) void {
    workerLoop(tid);
}

pub fn init() void {
    if (started) return;
    stop.store(false, .monotonic);
    epoch.store(0, .monotonic);
    remaining.store(0, .monotonic);
    sleeping.store(0, .monotonic);
    main_waiting.store(0, .monotonic);
    spawned_workers = 0;
    for (0..max_workers) |i| {
        const tid = i + 1;
        if (use_bionic_pthread) {
            var handle: usize = 0;
            if (pthread_create(&handle, null, bionicEntry, @ptrFromInt(tid)) != 0) break;
            handles[spawned_workers] = handle;
            spawned_workers += 1;
        } else {
            const handle = std.Thread.spawn(.{}, zigEntry, .{tid}) catch break;
            handles[spawned_workers] = handle;
            spawned_workers += 1;
        }
    }
    started = true;
}

pub fn shutdown() void {
    if (!started) return;
    stop.store(true, .seq_cst);
    _ = epoch.fetchAdd(1, .seq_cst);
    futexWake(&epoch, max_threads);
    for (0..spawned_workers) |i| {
        if (use_bionic_pthread) {
            _ = pthread_join(handles[i], null);
        } else {
            handles[i].join();
        }
    }
    spawned_workers = 0;
    started = false;
}

pub fn parallel(
    comptime Context: type,
    work_items: usize,
    ctx: *const Context,
    comptime work: fn (tid: usize, n_threads: usize, ctx: *const Context) void,
) void {
    if (work_items <= 1) {
        work(0, 1, ctx);
        return;
    }
    if (!started) init();
    const total_threads = spawned_workers + 1;
    const active = @min(total_threads, work_items);
    if (active <= 1) {
        work(0, 1, ctx);
        return;
    }
    const Adapter = struct {
        fn run(tid: usize, n: usize, raw: *const anyopaque) void {
            const typed: *const Context = @ptrCast(@alignCast(raw));
            work(tid, n, typed);
        }
    };
    active_fn = Adapter.run;
    active_ctx = @ptrCast(ctx);
    active_threads = active;
    // Wait for all spawned workers every epoch so none can observe torn active_* fields.
    remaining.store(@intCast(spawned_workers), .monotonic);
    _ = epoch.fetchAdd(1, .seq_cst);
    if (sleeping.load(.seq_cst) != 0) {
        futexWake(&epoch, max_workers);
    }

    work(0, active, ctx);

    var rem = remaining.load(.acquire);
    if (rem != 0) {
        var spins: usize = 0;
        while (spins < 4000) : (spins += 1) {
            std.atomic.spinLoopHint();
            rem = remaining.load(.acquire);
            if (rem == 0) return;
        }
        while (rem != 0) {
            _ = main_waiting.fetchAdd(1, .seq_cst);
            rem = remaining.load(.seq_cst);
            if (rem != 0) {
                futexWait(&remaining, rem);
            }
            _ = main_waiting.fetchSub(1, .monotonic);
            rem = remaining.load(.acquire);
        }
    }
}

test "pool executes parallel work cleanly across multiple epochs and restarts" {
    var out: [64]u32 = @splat(0);
    const Ctx = struct {
        buf: []u32,
        add: u32,
    };
    for (0..10) |iter| {
        const ctx = Ctx{ .buf = &out, .add = @intCast(iter + 1) };
        parallel(Ctx, 64, &ctx, struct {
            fn body(tid: usize, n_threads: usize, c: *const Ctx) void {
                const start = tid * c.buf.len / n_threads;
                const end = (tid + 1) * c.buf.len / n_threads;
                for (start..end) |i| c.buf[i] += c.add;
            }
        }.body);
    }
    for (out) |v| try std.testing.expectEqual(@as(u32, 55), v);
    shutdown();
    // Restart after shutdown.
    const ctx = Ctx{ .buf = &out, .add = 1 };
    parallel(Ctx, 2, &ctx, struct {
        fn body(tid: usize, n_threads: usize, c: *const Ctx) void {
            const start = tid * c.buf.len / n_threads;
            const end = (tid + 1) * c.buf.len / n_threads;
            for (start..end) |i| c.buf[i] += c.add;
        }
    }.body);
    for (out) |v| try std.testing.expectEqual(@as(u32, 56), v);
    shutdown();
}
