const std = @import("std");
const file = @import("file.zig");
const c = @cImport({
    @cInclude("android/sensor.h");
    @cInclude("android/looper.h");
    @cInclude("android/hardware_buffer.h");
});

extern "c" fn setpriority(which: c_int, who: c_uint, prio: c_int) c_int;
extern "c" fn gettid() c_int;
extern "c" fn __android_log_write(prio: c_int, tag: [*:0]const u8, text: [*:0]const u8) c_int;

const Event = extern struct {
    version: i32,
    sensor: i32,
    kind: i32,
    counter: i32,
    timestamp: i64,
    data: [16]f32,
    flags: u32,
    reserved: [3]i32,
};

comptime {
    std.debug.assert(@sizeOf(Event) == @sizeOf(c.ASensorEvent));
}

const Sensor = *const c.ASensor;
const queue_ident = 1;
const ring_events = 4096;
const direct_poll_ms = 4;
const queue_poll_ms = 8;
const ImuRecord = extern struct { timestamp: i64, accel: [3]f32, gyro: [3]f32 };
const EnvRecord = extern struct { timestamp: i64, kind: u8, padding: [3]u8 = @splat(0), values: [3]f32 };
pub const imu_record = @sizeOf(ImuRecord);
pub const env_record = @sizeOf(EnvRecord);
const Phase = enum(u8) { starting, streaming, stopping, failed };
const gravity_tau_s = 0.25;
const still_gyro = 0.08;
const still_accel = 0.25;
const still_ns = 150_000_000;
const standard_gravity = 9.81;

pub const Stats = [5]i64;

pub const Session = struct {
    manager: *c.ASensorManager,
    accel: Sensor,
    gyro: Sensor,
    mag: ?Sensor,
    baro: ?Sensor,
    rate_hz: u32,
    use_direct: bool,
    imu_fd: c_int,
    env_fd: c_int,
    thread: std.Thread = undefined,
    phase: std.atomic.Value(Phase) = .init(.starting),
    started: std.c.sem_t = undefined,
    looper: std.atomic.Value(?*c.ALooper) = .init(null),
    live: [8]std.atomic.Value(u32) = [_]std.atomic.Value(u32){.init(0)} ** 8,
    revision: std.atomic.Value(u32) = .init(0),
    imu_bytes: std.atomic.Value(u64) = .init(0),
    imu_samples: u64 = 0,
    env_samples: u64 = 0,
    dropped: u64 = 0,
    write_failed: bool = false,
    accel_v: [3]f32 = .{ 0, 0, 0 },
    gravity: [3]f32 = .{ 0, 0, 0 },
    last_accel_t: i64 = 0,
    last_gyro_t: i64 = 0,
    still_since: i64 = -1,
    imu_buf: [64 * 1024]u8 = undefined,
    imu_len: usize = 0,
    env_buf: [16 * 1024]u8 = undefined,
    env_len: usize = 0,
    events: [64]Event = undefined,

    fn setLive(s: *Session, i: usize, v: f32) void {
        s.live[i].store(@bitCast(v), .release);
    }

    fn flushImu(s: *Session) void {
        if (!s.write_failed) file.writeAll(s.imu_fd, s.imu_buf[0..s.imu_len]) catch {
            s.write_failed = true;
        };
        if (s.write_failed) {
            const lost = s.imu_len / imu_record;
            s.dropped += lost;
            s.imu_samples -= lost;
        }
        s.imu_len = 0;
    }

    fn flushEnv(s: *Session) void {
        if (!s.write_failed) file.writeAll(s.env_fd, s.env_buf[0..s.env_len]) catch {
            s.write_failed = true;
        };
        if (s.write_failed) {
            const lost = s.env_len / env_record;
            s.dropped += lost;
            s.env_samples -= lost;
        }
        s.env_len = 0;
    }

    fn onAccel(s: *Session, t: i64, v: [3]f32) void {
        const dt: f32 = if (s.last_accel_t != 0 and t > s.last_accel_t) @floatCast(@as(f64, @floatFromInt(t - s.last_accel_t)) * 1e-9) else 0;
        const alpha: f32 = if (s.last_accel_t != 0) dt / (gravity_tau_s + dt) else 1;
        for (0..3) |i| {
            s.gravity[i] += alpha * (v[i] - s.gravity[i]);
        }
        s.accel_v = v;
        s.last_accel_t = t;
        s.onEnv(t, 3, v);
    }

    fn onGyro(s: *Session, t: i64, w: [3]f32) void {
        if (t <= s.last_gyro_t) {
            s.dropped += 1;
            return;
        }
        s.last_gyro_t = t;
        const speed = @sqrt(w[0] * w[0] + w[1] * w[1] + w[2] * w[2]);
        const a = s.accel_v;
        const norm = @sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
        var stationary = false;
        if (s.last_accel_t != 0 and speed < still_gyro and @abs(norm - standard_gravity) < still_accel) {
            if (s.still_since < 0) s.still_since = t;
            stationary = t - s.still_since >= still_ns;
        } else s.still_since = -1;
        if (s.last_accel_t == 0) return;
        _ = s.revision.fetchAdd(1, .acq_rel);
        for (s.gravity ++ w, 0..) |v, i| s.setLive(i, v);
        s.setLive(6, speed);
        s.setLive(7, if (stationary) 1 else 0);
        _ = s.revision.fetchAdd(1, .release);
        if (s.imu_len + imu_record > s.imu_buf.len) s.flushImu();
        const r = s.imu_buf[s.imu_len..][0..imu_record];
        const sample = ImuRecord{ .timestamp = t, .accel = a, .gyro = w };
        @memcpy(r, std.mem.asBytes(&sample));
        s.imu_len += imu_record;
        s.imu_samples += 1;
        s.imu_bytes.store(s.imu_samples * imu_record, .monotonic);
    }

    fn onEnv(s: *Session, t: i64, kind: u8, v: [3]f32) void {
        if (s.env_len + env_record > s.env_buf.len) s.flushEnv();
        const r = s.env_buf[s.env_len..][0..env_record];
        const sample = EnvRecord{ .timestamp = t, .kind = kind, .values = v };
        @memcpy(r, std.mem.asBytes(&sample));
        s.env_len += env_record;
        s.env_samples += 1;
    }

    fn handle(s: *Session, e: *const Event) void {
        const v = e.data[0..3].*;
        switch (e.kind) {
            c.ASENSOR_TYPE_ACCELEROMETER_UNCALIBRATED, c.ASENSOR_TYPE_ACCELEROMETER => s.onAccel(e.timestamp, v),
            c.ASENSOR_TYPE_GYROSCOPE_UNCALIBRATED, c.ASENSOR_TYPE_GYROSCOPE => s.onGyro(e.timestamp, v),
            c.ASENSOR_TYPE_MAGNETIC_FIELD_UNCALIBRATED, c.ASENSOR_TYPE_MAGNETIC_FIELD => s.onEnv(e.timestamp, 1, v),
            c.ASENSOR_TYPE_PRESSURE => s.onEnv(e.timestamp, 2, .{ v[0], 0, 0 }),
            else => {},
        }
    }

    fn periodUs(s: *const Session, sensor: Sensor, cap_hz: u32) i32 {
        const hz = @max(@min(s.rate_hz, cap_hz), 1);
        return @max(c.ASensor_getMinDelay(sensor), @as(i32, @intCast(1_000_000 / hz)));
    }
};

const Direct = struct {
    buffer: *c.AHardwareBuffer,
    channel: c_int,
    base: [*]const Event,
    pos: usize = 0,
    expect: u32 = 0,

    fn level(rate_hz: u32, sensor: Sensor) c_int {
        if (!c.ASensor_isDirectChannelTypeSupported(sensor, c.ASENSOR_DIRECT_CHANNEL_TYPE_HARDWARE_BUFFER)) return 0;
        const want: c_int = if (rate_hz >= 400) c.ASENSOR_DIRECT_RATE_VERY_FAST else c.ASENSOR_DIRECT_RATE_FAST;
        return @min(want, c.ASensor_getHighestDirectReportRateLevel(sensor));
    }

    fn directNominalHz(rate_level: c_int) u32 {
        return switch (rate_level) {
            c.ASENSOR_DIRECT_RATE_NORMAL => 50,
            c.ASENSOR_DIRECT_RATE_FAST => 200,
            c.ASENSOR_DIRECT_RATE_VERY_FAST => 800,
            else => 0,
        };
    }

    fn open(s: *Session) ?Direct {
        var rate = @min(level(s.rate_hz, s.accel), level(s.rate_hz, s.gyro));
        if (rate < c.ASENSOR_DIRECT_RATE_FAST) return null;
        const q_period = @max(s.periodUs(s.accel, std.math.maxInt(u32)), s.periodUs(s.gyro, std.math.maxInt(u32)));
        const q_hz: u32 = if (q_period > 0) 1_000_000 / @as(u32, @intCast(q_period)) else 0;
        if (directNominalHz(rate) < q_hz) return null;
        const desc = c.AHardwareBuffer_Desc{
            .width = ring_events * @sizeOf(Event),
            .height = 1,
            .layers = 1,
            .format = c.AHARDWAREBUFFER_FORMAT_BLOB,
            .usage = c.AHARDWAREBUFFER_USAGE_SENSOR_DIRECT_DATA | c.AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN,
            .stride = 0,
            .rfu0 = 0,
            .rfu1 = 0,
        };
        var buffer: ?*c.AHardwareBuffer = null;
        if (c.AHardwareBuffer_allocate(&desc, &buffer) != 0) return null;
        const hb = buffer orelse return null;
        const channel = c.ASensorManager_createHardwareBufferDirectChannel(s.manager, hb, ring_events * @sizeOf(Event));
        if (channel <= 0) {
            c.AHardwareBuffer_release(hb);
            return null;
        }
        var addr: ?*anyopaque = null;
        var d = Direct{ .buffer = hb, .channel = channel, .base = undefined };
        if (c.AHardwareBuffer_lock(hb, c.AHARDWAREBUFFER_USAGE_CPU_READ_OFTEN, -1, null, &addr) != 0 or addr == null) {
            c.ASensorManager_destroyDirectChannel(s.manager, channel);
            c.AHardwareBuffer_release(hb);
            return null;
        }
        d.base = @ptrCast(@alignCast(addr.?));
        while (rate >= c.ASENSOR_DIRECT_RATE_FAST and directNominalHz(rate) >= q_hz) : (rate -= 1) {
            if (c.ASensorManager_configureDirectReport(s.manager, s.accel, channel, rate) > 0 and
                c.ASensorManager_configureDirectReport(s.manager, s.gyro, channel, rate) > 0) return d;
            _ = c.ASensorManager_configureDirectReport(s.manager, s.accel, channel, c.ASENSOR_DIRECT_RATE_STOP);
        }
        d.close(s);
        return null;
    }

    fn drain(d: *Direct, s: *Session) void {
        while (true) {
            const e = &d.base[d.pos];
            const counter: u32 = @bitCast(@atomicLoad(i32, &e.counter, .acquire));
            if (counter == 0) return;
            const gap: i32 = @bitCast(counter -% d.expect);
            if (d.expect != 0 and gap < 0) return;
            const copy = e.*;
            if (@atomicLoad(i32, &e.counter, .acquire) != copy.counter or @as(u32, @bitCast(copy.counter)) != counter) continue;
            if (d.expect != 0) s.dropped += @intCast(gap);
            d.expect = counter +% 1;
            if (d.expect == 0) d.expect = 1;
            d.pos = (d.pos + 1) % ring_events;
            s.handle(&copy);
        }
    }

    fn close(d: *Direct, s: *Session) void {
        _ = c.ASensorManager_configureDirectReport(s.manager, s.accel, d.channel, c.ASENSOR_DIRECT_RATE_STOP);
        _ = c.ASensorManager_configureDirectReport(s.manager, s.gyro, d.channel, c.ASENSOR_DIRECT_RATE_STOP);
        c.ASensorManager_destroyDirectChannel(s.manager, d.channel);
        _ = c.AHardwareBuffer_unlock(d.buffer, null);
        c.AHardwareBuffer_release(d.buffer);
    }
};

fn drainQueue(s: *Session, queue: *c.ASensorEventQueue) void {
    while (true) {
        const n = c.ASensorEventQueue_getEvents(queue, @ptrCast(&s.events), s.events.len);
        if (n <= 0) return;
        for (s.events[0..@intCast(n)]) |*e| s.handle(e);
    }
}

const QueueCtx = struct {
    s: *Session,
    queue: *c.ASensorEventQueue,
};

fn onQueueEvents(_: c_int, _: c_int, data: ?*anyopaque) callconv(.c) c_int {
    const ctx: *QueueCtx = @ptrCast(@alignCast(data orelse return 1));
    drainQueue(ctx.s, ctx.queue);
    return 1;
}

fn log(text: [*:0]const u8) void {
    _ = __android_log_write(4, "parale", text);
}

fn run(s: *Session) void {
    _ = setpriority(0, @intCast(gettid()), -19);
    _ = std.c.pthread_setname_np(std.c.pthread_self(), "parale-imu");
    defer if (s.phase.load(.acquire) == .starting) {
        s.phase.store(.failed, .release);
        _ = std.c.sem_post(&s.started);
    };
    const looper = c.ALooper_prepare(0) orelse return;
    c.ALooper_acquire(looper);
    s.looper.store(looper, .seq_cst);
    var ctx = QueueCtx{ .s = s, .queue = undefined };
    const queue = c.ASensorManager_createEventQueue(s.manager, looper, queue_ident, onQueueEvents, &ctx) orelse return;
    ctx.queue = queue;
    defer _ = c.ASensorManager_destroyEventQueue(s.manager, queue);
    var direct: ?Direct = if (s.use_direct) Direct.open(s) else null;
    defer if (direct) |*d| d.close(s);
    var queued: [4]?Sensor = .{ null, null, s.mag, s.baro };
    if (direct == null) {
        queued[0] = s.accel;
        queued[1] = s.gyro;
    }
    const caps = [4]u32{ std.math.maxInt(u32), std.math.maxInt(u32), 100, 50 };
    for (queued, caps) |sensor, cap| {
        if (sensor) |x| {
            const status = c.ASensorEventQueue_registerSensor(queue, x, s.periodUs(x, cap), 0);
            if (status < 0 and (x == s.accel or x == s.gyro)) return;
        }
    }
    log(if (direct != null) "imu: direct channel" else "imu: event queue");
    s.phase.store(.streaming, .release);
    _ = std.c.sem_post(&s.started);
    while (s.phase.load(.acquire) == .streaming) {
        _ = c.ALooper_pollOnce(if (direct != null) direct_poll_ms else queue_poll_ms, null, null, null);
        drainQueue(s, queue);
        if (direct) |*d| d.drain(s);
    }
    for (queued) |sensor| {
        if (sensor) |x| _ = c.ASensorEventQueue_disableSensor(queue, x);
    }
    drainQueue(s, queue);
    if (direct) |*d| {
        d.drain(s);
    }
}

fn find(manager: *c.ASensorManager, types: []const c_int) ?Sensor {
    for (types) |t| if (c.ASensorManager_getDefaultSensor(manager, t)) |x| return x;
    return null;
}

pub fn start(imu_path: [*:0]const u8, env_path: [*:0]const u8, max_rate_hz: i32, use_direct: bool, record_mag: bool, record_baro: bool) ?*Session {
    return create(imu_path, env_path, max_rate_hz, use_direct, record_mag, record_baro) catch null;
}

fn create(imu_path: [*:0]const u8, env_path: [*:0]const u8, max_rate_hz: i32, use_direct: bool, record_mag: bool, record_baro: bool) !*Session {
    const manager = c.ASensorManager_getInstanceForPackage("us.z1x.parale") orelse return error.Unsupported;
    const accel = find(manager, &.{ c.ASENSOR_TYPE_ACCELEROMETER_UNCALIBRATED, c.ASENSOR_TYPE_ACCELEROMETER }) orelse return error.Unsupported;
    const gyro = find(manager, &.{ c.ASENSOR_TYPE_GYROSCOPE_UNCALIBRATED, c.ASENSOR_TYPE_GYROSCOPE }) orelse return error.Unsupported;
    const imu_fd = try file.openWrite(imu_path);
    errdefer file.close(imu_fd);
    const env_fd = try file.openWrite(env_path);
    errdefer file.close(env_fd);
    const s = try std.heap.c_allocator.create(Session);
    errdefer std.heap.c_allocator.destroy(s);
    s.* = .{
        .manager = manager,
        .accel = accel,
        .gyro = gyro,
        .mag = if (record_mag) find(manager, &.{ c.ASENSOR_TYPE_MAGNETIC_FIELD_UNCALIBRATED, c.ASENSOR_TYPE_MAGNETIC_FIELD }) else null,
        .baro = if (record_baro) find(manager, &.{c.ASENSOR_TYPE_PRESSURE}) else null,
        .rate_hz = @intCast(std.math.clamp(max_rate_hz, 1, 4000)),
        .use_direct = use_direct,
        .imu_fd = imu_fd,
        .env_fd = env_fd,
    };
    if (std.c.sem_init(&s.started, 0, 0) != 0) return error.Unsupported;
    errdefer _ = std.c.sem_destroy(&s.started);
    s.thread = try std.Thread.spawn(.{ .stack_size = 256 * 1024 }, run, .{s});
    while (std.c.sem_wait(&s.started) != 0) {}
    if (s.phase.load(.acquire) == .failed) {
        join(s);
        return error.Unsupported;
    }
    return s;
}

fn join(s: *Session) void {
    s.thread.join();
    if (s.looper.load(.seq_cst)) |l| c.ALooper_release(l);
}

pub fn stop(s: *Session) Stats {
    s.phase.store(.stopping, .release);
    if (s.looper.load(.seq_cst)) |l| c.ALooper_wake(l);
    join(s);
    _ = std.c.sem_destroy(&s.started);
    s.flushImu();
    s.flushEnv();
    file.close(s.imu_fd);
    file.close(s.env_fd);
    const stats = Stats{
        @intCast(s.imu_samples),
        @intCast(s.env_samples),
        @intCast(s.imu_samples * imu_record),
        @intCast(s.env_samples * env_record),
        @intCast(s.dropped),
    };
    std.heap.c_allocator.destroy(s);
    return stats;
}

pub fn poll(s: *Session, out: []f32) bool {
    const n = @min(out.len, s.live.len);
    while (true) {
        const version = s.revision.load(.acquire);
        if (version == 0) return false;
        if (version & 1 != 0) continue;
        for (out[0..n], s.live[0..n]) |*o, *v| o.* = @bitCast(v.load(.acquire));
        if (version == s.revision.load(.acquire)) return true;
    }
}

pub fn bytesWritten(s: *Session) u64 {
    return s.imu_bytes.load(.monotonic);
}
