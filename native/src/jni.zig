const std = @import("std");
const c = @cImport(@cInclude("jni.h"));
const file = @import("file.zig");
const compress = @import("compress.zig");
const blur = @import("blur.zig");
const tracking = @import("tracking.zig");
const contact = @import("contact.zig");
const dng = @import("dng.zig");
const zip = @import("zip.zig");
const imu = @import("imu.zig");

const Env = *c.JNIEnv;
const alloc = std.heap.c_allocator;

fn code(err: file.Error) i64 {
    return switch (err) {
        error.InvalidArgument => -1,
        error.OpenFailed => -2,
        error.ReadFailed => -3,
        error.WriteFailed => -4,
        error.OutOfMemory => -5,
        error.Unsupported => -6,
        error.Cancelled => -7,
    };
}

fn result(r: file.Error!u64) c.jlong {
    return if (r) |n| @intCast(n) else |err| code(err);
}

const Utf = struct {
    env: Env,
    s: c.jstring,
    ptr: [*:0]const u8,

    fn get(env: Env, s: c.jstring) ?Utf {
        if (s == null) return null;
        const p = env.*.*.GetStringUTFChars.?(env, s, null) orelse return null;
        return .{ .env = env, .s = s, .ptr = p };
    }

    fn release(u: Utf) void {
        u.env.*.*.ReleaseStringUTFChars.?(u.env, u.s, u.ptr);
    }
};

fn directBuffer(env: Env, buf: c.jobject) ?[]u8 {
    if (buf == null) return null;
    const p = env.*.*.GetDirectBufferAddress.?(env, buf) orelse return null;
    const cap = env.*.*.GetDirectBufferCapacity.?(env, buf);
    if (cap <= 0) return null;
    return @as([*]u8, @ptrCast(p))[0..@intCast(cap)];
}

fn arrayLen(env: Env, arr: c.jarray) usize {
    return if (arr == null) 0 else @intCast(@max(env.*.*.GetArrayLength.?(env, arr), 0));
}

fn floats(env: Env, arr: c.jfloatArray, comptime n: usize, default: [n]f32) [n]f32 {
    if (arrayLen(env, arr) < n) return default;
    var out: [n]f32 = undefined;
    env.*.*.GetFloatArrayRegion.?(env, arr, 0, n, &out);
    return out;
}

fn session(handle: c.jlong) ?*imu.Session {
    return if (handle == 0) null else @ptrFromInt(@as(usize, @bitCast(handle)));
}

fn positive(v: c.jint) ?usize {
    return if (v > 0) @intCast(v) else null;
}

export fn Java_us_z1x_parale_bridge_NativeBridge_imuRecordBytes(_: Env, _: c.jobject) c.jint {
    return imu.imu_record;
}

export fn Java_us_z1x_parale_bridge_NativeBridge_envRecordBytes(_: Env, _: c.jobject) c.jint {
    return imu.env_record;
}

export fn Java_us_z1x_parale_bridge_NativeBridge_startImuSession(env: Env, _: c.jobject, imu_path: c.jstring, env_path: c.jstring, max_rate_hz: c.jint, use_direct: c.jboolean, record_mag: c.jboolean, record_baro: c.jboolean) c.jlong {
    const a = Utf.get(env, imu_path) orelse return 0;
    defer a.release();
    const b = Utf.get(env, env_path) orelse return 0;
    defer b.release();
    const s = imu.start(a.ptr, b.ptr, max_rate_hz, use_direct != 0, record_mag != 0, record_baro != 0) orelse return 0;
    return @bitCast(@intFromPtr(s));
}

export fn Java_us_z1x_parale_bridge_NativeBridge_stopImuSession(env: Env, _: c.jobject, handle: c.jlong) c.jlongArray {
    const stats: imu.Stats = if (session(handle)) |s| imu.stop(s) else @splat(0);
    const arr = env.*.*.NewLongArray.?(env, stats.len) orelse return null;
    env.*.*.SetLongArrayRegion.?(env, arr, 0, stats.len, &stats);
    return arr;
}

export fn Java_us_z1x_parale_bridge_NativeBridge_pollMotionState(env: Env, _: c.jobject, handle: c.jlong, out_floats: c.jfloatArray) c.jboolean {
    const s = session(handle) orelse return 0;
    var buf: [8]f32 = @splat(0);
    const n = @min(arrayLen(env, out_floats), buf.len);
    const ready = imu.poll(s, buf[0..n]);
    if (n > 0) env.*.*.SetFloatArrayRegion.?(env, out_floats, 0, @intCast(n), &buf);
    return @intFromBool(ready);
}

export fn Java_us_z1x_parale_bridge_NativeBridge_getImuBytesWritten(_: Env, _: c.jobject, handle: c.jlong) c.jlong {
    const s = session(handle) orelse return 0;
    return @intCast(imu.bytesWritten(s));
}

export fn Java_us_z1x_parale_bridge_NativeBridge_writeCompressedDng(
    env: Env,
    _: c.jobject,
    raw_buffer: c.jobject,
    width: c.jint,
    height: c.jint,
    row_stride: c.jint,
    pixel_format: c.jint,
    white_level: c.jint,
    black_levels: c.jintArray,
    cfa_pattern: c.jint,
    color_matrix1: c.jfloatArray,
    neutral_rgb: c.jfloatArray,
    exposure_ns: c.jlong,
    iso: c.jint,
    focal_length_mm: c.jfloat,
    aperture: c.jfloat,
    orientation: c.jint,
    lossless: c.jboolean,
    out_path: c.jstring,
) c.jlong {
    const raw = directBuffer(env, raw_buffer) orelse return code(error.InvalidArgument);
    const w = positive(width) orelse return code(error.InvalidArgument);
    const h = positive(height) orelse return code(error.InvalidArgument);
    const stride = positive(row_stride) orelse return code(error.InvalidArgument);
    if (white_level <= 0 or cfa_pattern < 0) return code(error.InvalidArgument);
    var black: [4]u32 = @splat(0);
    if (arrayLen(env, black_levels) >= 4) {
        var tmp: [4]c.jint = undefined;
        env.*.*.GetIntArrayRegion.?(env, black_levels, 0, 4, &tmp);
        for (tmp, &black) |v, *o| o.* = @intCast(@max(v, 0));
    }
    const path = Utf.get(env, out_path) orelse return code(error.InvalidArgument);
    defer path.release();
    return result(dng.write(.{
        .raw = raw,
        .width = w,
        .height = h,
        .row_stride = stride,
        .pixel_format = pixel_format,
        .white_level = @intCast(white_level),
        .black = black,
        .cfa = @intCast(cfa_pattern),
        .color_matrix = floats(env, color_matrix1, 9, .{ 1, 0, 0, 0, 1, 0, 0, 0, 1 }),
        .neutral = floats(env, neutral_rgb, 3, .{ 1, 1, 1 }),
        .exposure_ns = exposure_ns,
        .iso = @intCast(@max(iso, 0)),
        .focal_mm = focal_length_mm,
        .aperture = aperture,
        .orientation = orientation,
        .lossless = lossless != 0,
    }, path.ptr));
}

export fn Java_us_z1x_parale_bridge_NativeBridge_scoreSharpnessLuma(env: Env, _: c.jobject, y_plane: c.jobject, width: c.jint, height: c.jint, row_stride: c.jint) c.jfloat {
    const y = directBuffer(env, y_plane) orelse return 0;
    const w = positive(width) orelse return 0;
    const h = positive(height) orelse return 0;
    const stride = positive(row_stride) orelse return 0;
    return blur.sharpness(y, w, h, stride);
}

export fn Java_us_z1x_parale_bridge_NativeBridge_createTracker(_: Env, _: c.jobject) c.jlong {
    const tracker = alloc.create(tracking.Tracker) catch return 0;
    tracker.* = .{};
    return @bitCast(@intFromPtr(tracker));
}

export fn Java_us_z1x_parale_bridge_NativeBridge_freeTracker(_: Env, _: c.jobject, handle: c.jlong) void {
    if (handle == 0) return;
    const tracker: *tracking.Tracker = @ptrFromInt(@as(usize, @bitCast(handle)));
    alloc.destroy(tracker);
}

export fn Java_us_z1x_parale_bridge_NativeBridge_track(
    env: Env,
    _: c.jobject,
    handle: c.jlong,
    y: c.jobject,
    width: c.jint,
    height: c.jint,
    stride: c.jint,
    reset: c.jboolean,
    max_edge: c.jint,
    max_points: c.jint,
    out: c.jfloatArray,
) c.jint {
    var data: tracking.Output = undefined;
    if (handle == 0 or arrayLen(env, out) < data.len) return -1;
    const tracker: *tracking.Tracker = @ptrFromInt(@as(usize, @bitCast(handle)));
    const pixels = directBuffer(env, y) orelse return -1;
    const n = tracker.track(
        pixels,
        positive(width) orelse return -1,
        positive(height) orelse return -1,
        positive(stride) orelse return -1,
        reset != 0,
        positive(max_edge) orelse return -1,
        positive(max_points) orelse return -1,
        &data,
    ) orelse return -1;
    env.*.*.SetFloatArrayRegion.?(env, out, 0, @intCast(tracking.header + 3 * n), &data);
    return @intCast(n);
}

const Callback = struct {
    env: Env,
    obj: c.jobject,
    method: c.jmethodID,

    fn call(ctx: *anyopaque, entry: u32, total_entries: u32, written: u64, total: u64) bool {
        const cb: *Callback = @ptrCast(@alignCast(ctx));
        const args = [4]c.jvalue{ .{ .i = @intCast(entry) }, .{ .i = @intCast(total_entries) }, .{ .j = @intCast(written) }, .{ .j = @intCast(total) } };
        cb.env.*.*.CallVoidMethodA.?(cb.env, cb.obj, cb.method, &args);
        return cb.env.*.*.ExceptionCheck.?(cb.env) == 0;
    }
};

fn dupString(env: Env, s: c.jstring) ?[:0]u8 {
    const u = Utf.get(env, s) orelse return null;
    defer u.release();
    return alloc.dupeZ(u8, std.mem.span(u.ptr)) catch null;
}

fn freeStrings(list: [][:0]u8) void {
    for (list) |s| alloc.free(s);
}

fn strings(env: Env, arr: c.jobjectArray, n: usize) ?[][:0]u8 {
    const out = alloc.alloc([:0]u8, n) catch return null;
    var filled: usize = 0;
    while (filled < n) : (filled += 1) {
        const s: c.jstring = env.*.*.GetObjectArrayElement.?(env, arr, @intCast(filled));
        defer if (s != null) env.*.*.DeleteLocalRef.?(env, s);
        out[filled] = dupString(env, s) orelse break;
    }
    if (filled == n) return out;
    freeStrings(out[0..filled]);
    alloc.free(out);
    return null;
}

export fn Java_us_z1x_parale_bridge_NativeBridge_packStoreZip(env: Env, _: c.jobject, entries: c.jobjectArray, src_paths: c.jobjectArray, out_zip_path: c.jstring, progress_callback: c.jobject) c.jlong {
    const n = arrayLen(env, entries);
    if (entries == null or src_paths == null or n != arrayLen(env, src_paths)) return code(error.InvalidArgument);
    const path = Utf.get(env, out_zip_path) orelse return code(error.InvalidArgument);
    defer path.release();
    var cb: Callback = .{ .env = env, .obj = progress_callback, .method = null };
    if (progress_callback != null) {
        const cls = env.*.*.GetObjectClass.?(env, progress_callback);
        if (cls == null) return code(error.InvalidArgument);
        cb.method = env.*.*.GetMethodID.?(env, cls, "onProgress", "(IIJJ)V");
        env.*.*.DeleteLocalRef.?(env, cls);
        if (cb.method == null) return code(error.InvalidArgument);
    }
    const names = strings(env, entries, n) orelse return code(error.InvalidArgument);
    defer {
        freeStrings(names);
        alloc.free(names);
    }
    const srcs = strings(env, src_paths, n) orelse return code(error.InvalidArgument);
    defer {
        freeStrings(srcs);
        alloc.free(srcs);
    }
    const progress: ?zip.Progress = if (cb.method != null) .{ .ctx = &cb, .call = Callback.call } else null;
    return result(zip.packStore(names, srcs, path.ptr, progress));
}

export fn Java_us_z1x_parale_bridge_NativeBridge_compressFileGzip(env: Env, _: c.jobject, src_path: c.jstring, dst_path: c.jstring) c.jlong {
    const src = Utf.get(env, src_path) orelse return code(error.InvalidArgument);
    defer src.release();
    const dst = Utf.get(env, dst_path) orelse return code(error.InvalidArgument);
    defer dst.release();
    return result(compress.gzipFile(src.ptr, dst.ptr));
}

export fn Java_us_z1x_parale_bridge_NativeBridge_buildContactSheetRgba(env: Env, _: c.jobject, pixels: c.jobject, tile_w: c.jint, tile_h: c.jint, cols: c.jint, rows: c.jint, ids: c.jobjectArray) c.jboolean {
    const rgba = directBuffer(env, pixels) orelse return 0;
    const w = positive(tile_w) orelse return 0;
    const h = positive(tile_h) orelse return 0;
    const nc = positive(cols) orelse return 0;
    const nr = positive(rows) orelse return 0;
    if (ids == null) return 0;
    const labels = strings(env, ids, arrayLen(env, ids)) orelse return 0;
    defer {
        freeStrings(labels);
        alloc.free(labels);
    }
    return @intFromBool(contact.contactSheet(rgba, w, h, nc, nr, labels));
}
