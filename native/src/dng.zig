const std = @import("std");
const file = @import("file.zig");

pub const Params = struct {
    raw: []const u8,
    width: usize,
    height: usize,
    row_stride: usize,
    pixel_format: i32,
    white_level: u32,
    black: [4]u32,
    cfa: u32,
    color_matrix: [9]f32,
    neutral: [3]f32,
    exposure_ns: i64,
    iso: u32,
    focal_mm: f32,
    aperture: f32,
    orientation: i32,
    lossless: bool,
};

fn packedRowBytes(format: i32, width: usize) ?usize {
    return switch (format) {
        32 => width * 2,
        37 => (width + 3) / 4 * 5,
        38 => (width + 1) / 2 * 3,
        else => null,
    };
}

fn lanes(comptime n: usize, comptime group: usize, comptime bytes: usize, comptime lo: bool) @Vector(n, i32) {
    var m: [n]i32 = undefined;
    for (0..n) |k| m[k] = @intCast(k / group * bytes + if (lo) group else k % group);
    return m;
}

fn shifts(comptime n: usize, comptime group: usize, comptime step: u4) @Vector(n, u4) {
    var m: [n]u4 = undefined;
    for (0..n) |k| m[k] = @intCast(k % group * @as(usize, step));
    return m;
}

fn unpackPacked(comptime group: usize, comptime bits: u4, src: []const u8, dst: []u16) void {
    const bytes = group + 1;
    const lo_bits: u4 = bits - 8;
    const n = 64;
    const in_len = n / group * bytes;
    const hi_mask = comptime lanes(n, group, bytes, false);
    const lo_mask = comptime lanes(n, group, bytes, true);
    const sh = comptime shifts(n, group, lo_bits);
    const low: @Vector(n, u16) = @splat((@as(u16, 1) << lo_bits) - 1);
    var x: usize = 0;
    while (x + n <= dst.len) : (x += n) {
        const v: @Vector(in_len, u8) = src[x / group * bytes ..][0..in_len].*;
        const hi: @Vector(n, u16) = @intCast(@shuffle(u8, v, undefined, hi_mask));
        const lo: @Vector(n, u16) = @intCast(@shuffle(u8, v, undefined, lo_mask));
        dst[x..][0..n].* = (hi << @splat(lo_bits)) | ((lo >> sh) & low);
    }
    while (x < dst.len) : (x += 1) {
        const g = x / group * bytes;
        const i = x % group;
        dst[x] = (@as(u16, src[g + i]) << lo_bits) | ((@as(u16, src[g + group]) >> @intCast(i * @as(usize, lo_bits))) & ((@as(u16, 1) << lo_bits) - 1));
    }
}

fn unpackRow(format: i32, src: []const u8, dst: []u16) void {
    switch (format) {
        37 => unpackPacked(4, 10, src, dst),
        38 => unpackPacked(2, 12, src, dst),
        else => @memcpy(std.mem.sliceAsBytes(dst), src[0 .. dst.len * 2]),
    }
}

fn rowMax(row: []const u16) u16 {
    var acc: @Vector(16, u16) = @splat(0);
    var x: usize = 0;
    while (x + 16 <= row.len) : (x += 16) acc = @max(acc, @as(@Vector(16, u16), row[x..][0..16].*));
    var m = @reduce(.Max, acc);
    for (row[x..]) |v| m = @max(m, v);
    return m;
}

const huff_bits = [16]u8{ 0, 0, 5, 4, 3, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0 };
const huff_vals = [17]u8{ 3, 4, 5, 6, 7, 1, 2, 8, 9, 0, 10, 11, 12, 13, 14, 15, 16 };

const Huff = struct { code: [17]u32, size: [17]u6 };

const huff: Huff = blk: {
    var h: Huff = undefined;
    var code: u32 = 0;
    var k: usize = 0;
    for (huff_bits, 1..) |count, len| {
        for (0..count) |_| {
            h.code[huff_vals[k]] = code;
            h.size[huff_vals[k]] = len;
            code += 1;
            k += 1;
        }
        code <<= 1;
    }
    break :blk h;
};

const lut_bias = 1024;
const lut_size = 2048;

const diff_lut: [lut_size]u32 = blk: {
    @setEvalBranchQuota(50_000);
    var t: [lut_size]u32 = undefined;
    for (0..lut_size) |i| {
        const d: i32 = @as(i32, @intCast(i)) - lut_bias;
        const mag: u16 = @intCast(@abs(d));
        const ssss: u5 = @intCast(16 - @clz(mag));
        const bits: u16 = @bitCast(@as(i16, @intCast(if (d < 0) d - 1 else d)));
        const extra: u32 = bits & ((@as(u32, 1) << ssss) - 1);
        const packed_val: u32 = (huff.code[ssss] << ssss) | extra;
        const total_len: u32 = @as(u32, huff.size[ssss]) + ssss;
        t[i] = (total_len << 26) | packed_val;
    }
    break :blk t;
};

const BitOut = struct {
    sink: *file.Sink,
    buf: []u8,
    len: usize = 0,
    acc: u64 = 0,
    n: u6 = 0,

    inline fn flush32(o: *BitOut) void {
        o.n -= 32;
        const word: u32 = @truncate(o.acc >> o.n);
        const inv = ~word;
        if (((inv -% 0x01010101) & ~inv & 0x80808080) == 0) {
            std.mem.writeInt(u32, o.buf[o.len..][0..4], word, .big);
            o.len += 4;
            return;
        }
        inline for (.{ 24, 16, 8, 0 }) |sh| {
            const b: u8 = @truncate(word >> sh);
            o.buf[o.len] = b;
            o.len += 1;
            if (b == 0xFF) {
                o.buf[o.len] = 0;
                o.len += 1;
            }
        }
    }

    inline fn putFast(o: *BitOut, value: u64, count: u6) void {
        o.acc = (o.acc << count) | value;
        o.n += count;
        if (o.n >= 32) o.flush32();
    }

    fn ensure(o: *BitOut, need: usize) file.Error!void {
        if (o.len + need > o.buf.len) try o.drain();
    }

    fn drain(o: *BitOut) file.Error!void {
        o.sink.writer.writeAll(o.buf[0..o.len]) catch return error.WriteFailed;
        o.len = 0;
    }

    fn finish(o: *BitOut) file.Error!void {
        try o.ensure(32);
        while (o.n >= 8) {
            o.n -= 8;
            const b: u8 = @truncate(o.acc >> o.n);
            o.buf[o.len] = b;
            o.len += 1;
            if (b == 0xFF) {
                o.buf[o.len] = 0;
                o.len += 1;
            }
        }
        if (o.n > 0) {
            const pad: u6 = 8 - o.n;
            const b: u8 = @truncate((o.acc << pad) | ((@as(u64, 1) << pad) - 1));
            o.buf[o.len] = b;
            o.len += 1;
            if (b == 0xFF) {
                o.buf[o.len] = 0;
                o.len += 1;
            }
            o.n = 0;
        }
        try o.drain();
    }

    inline fn diffFast(o: *BitOut, sample: u16, pred: u16) void {
        const d: i16 = @bitCast(sample -% pred);
        const idx: i32 = @as(i32, d) + lut_bias;
        if (@as(u32, @bitCast(idx)) < lut_size) {
            const entry = diff_lut[@intCast(idx)];
            o.putFast(entry & 0x03FFFFFF, @truncate(entry >> 26));
            return;
        }
        if (d == std.math.minInt(i16)) {
            o.putFast(huff.code[16], huff.size[16]);
            return;
        }
        const ssss: u4 = @intCast(16 - @clz(@abs(d)));
        const bits: u16 = @bitCast(if (d < 0) d - 1 else d);
        const extra = bits & ((@as(u16, 1) << ssss) - 1);
        o.putFast((@as(u64, huff.code[ssss]) << ssss) | extra, huff.size[ssss] + ssss);
    }
};

fn jpegHeader(w: *std.Io.Writer, width: usize, height: usize, comps: u8, precision: u8) std.Io.Writer.Error!void {
    try w.writeAll(&.{ 0xFF, 0xD8, 0xFF, 0xC3 });
    try w.writeInt(u16, 8 + 3 * @as(u16, comps), .big);
    try w.writeByte(precision);
    try w.writeInt(u16, @intCast(height), .big);
    try w.writeInt(u16, @intCast(width / comps), .big);
    try w.writeByte(comps);
    for (0..comps) |i| try w.writeAll(&.{ @intCast(i + 1), 0x11, 0 });
    try w.writeAll(&.{ 0xFF, 0xC4 });
    try w.writeInt(u16, 3 + 16 + huff_vals.len, .big);
    try w.writeByte(0);
    try w.writeAll(&huff_bits);
    try w.writeAll(&huff_vals);
    try w.writeAll(&.{ 0xFF, 0xDA });
    try w.writeInt(u16, 6 + 2 * @as(u16, comps), .big);
    try w.writeByte(comps);
    for (0..comps) |i| try w.writeAll(&.{ @intCast(i + 1), 0 });
    try w.writeAll(&.{ 1, 0, 0 });
}

const Tiff = struct {
    buf: [1024]u8 = @splat(0),
    entry: usize = 0,
    data: usize = 0,

    fn begin(t: *Tiff, at: usize, n: u16) void {
        std.mem.writeInt(u16, t.buf[at..][0..2], n, .little);
        t.entry = at + 2;
        const next = t.entry + @as(usize, n) * 12;
        std.mem.writeInt(u32, t.buf[next..][0..4], 0, .little);
        t.data = next + 4;
    }

    fn add(t: *Tiff, tag: u16, typ: u16, count: u32, bytes: []const u8) usize {
        const e = t.buf[t.entry..][0..12];
        std.mem.writeInt(u16, e[0..2], tag, .little);
        std.mem.writeInt(u16, e[2..4], typ, .little);
        std.mem.writeInt(u32, e[4..8], count, .little);
        const pos = t.entry + 8;
        t.entry += 12;
        if (bytes.len <= 4) {
            @memset(e[8..12], 0);
            @memcpy(e[8..][0..bytes.len], bytes);
            return pos;
        }
        t.data = std.mem.alignForward(usize, t.data, 2);
        std.mem.writeInt(u32, e[8..12], @intCast(t.data), .little);
        @memcpy(t.buf[t.data..][0..bytes.len], bytes);
        t.data += bytes.len;
        return t.data - bytes.len;
    }

    fn ints(t: *Tiff, comptime T: type, tag: u16, values: []const T) usize {
        var tmp: [64]u8 = undefined;
        for (values, 0..) |v, i| std.mem.writeInt(T, tmp[i * @sizeOf(T) ..][0..@sizeOf(T)], v, .little);
        return t.add(tag, if (T == u16) 3 else 4, @intCast(values.len), tmp[0 .. values.len * @sizeOf(T)]);
    }

    fn rationals(t: *Tiff, tag: u16, signed: bool, values: []const [2]u32) void {
        var tmp: [80]u8 = undefined;
        for (values, 0..) |v, i| {
            std.mem.writeInt(u32, tmp[i * 8 ..][0..4], v[0], .little);
            std.mem.writeInt(u32, tmp[i * 8 + 4 ..][0..4], v[1], .little);
        }
        _ = t.add(tag, if (signed) 10 else 5, @intCast(values.len), tmp[0 .. values.len * 8]);
    }

    fn patch(t: *Tiff, pos: usize, value: usize) void {
        std.mem.writeInt(u32, t.buf[pos..][0..4], @intCast(value), .little);
    }
};

fn ratio(v: f32, den: u32) [2]u32 {
    return .{ @intFromFloat(std.math.clamp(@round(v * @as(f32, @floatFromInt(den))), 0, 4e9)), den };
}

fn sratio(v: f32) [2]u32 {
    return .{ @bitCast(@as(i32, @intFromFloat(std.math.clamp(@round(v * 10000), -2e9, 2e9)))), 10000 };
}

fn exifOrientation(o: i32) u16 {
    return switch (o) {
        90 => 6,
        180 => 3,
        270 => 8,
        else => 1,
    };
}

const cfa_patterns = [4][4]u8{ .{ 0, 1, 1, 2 }, .{ 1, 0, 2, 1 }, .{ 1, 2, 0, 1 }, .{ 2, 1, 1, 0 } };

const Buffers = struct {
    sink: [256 * 1024]u8,
    bits: [256 * 1024]u8,
};

pub fn write(p: Params, out_path: [*:0]const u8) file.Error!u64 {
    if (p.width == 0 or p.height == 0 or p.width > std.math.maxInt(u32) / 2 / p.height) return error.InvalidArgument;
    if (p.exposure_ns > @as(i64, std.math.maxInt(u32)) * 1_000_000) return error.InvalidArgument;
    if (!std.math.isFinite(p.aperture) or !std.math.isFinite(p.focal_mm)) return error.InvalidArgument;
    for (p.color_matrix) |v| if (!std.math.isFinite(v)) return error.InvalidArgument;
    const row_bytes = packedRowBytes(p.pixel_format, p.width) orelse return error.Unsupported;
    if (p.cfa > 3 or p.row_stride < row_bytes) return error.InvalidArgument;
    if (p.raw.len < row_bytes or (p.raw.len - row_bytes) / p.row_stride < p.height - 1) return error.InvalidArgument;
    const comps: u8 = if (p.width % 2 == 0) 2 else 1;
    const lossless = p.lossless and p.height <= 0xFFFF and p.width / comps <= 0xFFFF;

    const alloc = std.heap.c_allocator;
    const bufs = alloc.create(Buffers) catch return error.OutOfMemory;
    defer alloc.destroy(bufs);
    const row = alloc.alloc(u16, p.width) catch return error.OutOfMemory;
    defer alloc.free(row);

    var precision: u8 = 16;
    if (lossless) {
        var top: u32 = p.white_level;
        if (p.pixel_format == 32) {
            for (0..p.height) |y| {
                unpackRow(32, p.raw[y * p.row_stride ..][0..row_bytes], row);
                top = @max(top, rowMax(row));
            }
        } else top = @max(top, @as(u32, if (p.pixel_format == 37) 1023 else 4095));
        const need = 32 - @clz(top);
        precision = if (need <= 10) 10 else if (need <= 12) 12 else if (need <= 14) 14 else 16;
    }

    var t = Tiff{};
    @memcpy(t.buf[0..8], &[_]u8{ 'I', 'I', 42, 0, 8, 0, 0, 0 });
    t.begin(8, 24);
    _ = t.ints(u32, 254, &.{0});
    _ = t.ints(u32, 256, &.{@intCast(p.width)});
    _ = t.ints(u32, 257, &.{@intCast(p.height)});
    _ = t.ints(u16, 258, &.{precision});
    _ = t.ints(u16, 259, &.{if (lossless) 7 else 1});
    _ = t.ints(u16, 262, &.{32803});
    const strip_offset_pos = t.ints(u32, 273, &.{0});
    _ = t.ints(u16, 274, &.{exifOrientation(p.orientation)});
    _ = t.ints(u16, 277, &.{1});
    _ = t.ints(u32, 278, &.{@intCast(p.height)});
    const strip_count_pos = t.ints(u32, 279, &.{0});
    _ = t.ints(u16, 284, &.{1});
    _ = t.ints(u16, 33421, &.{ 2, 2 });
    _ = t.add(33422, 1, 4, &cfa_patterns[p.cfa]);
    const exif_pos = t.ints(u32, 34665, &.{0});
    _ = t.add(50706, 1, 4, &.{ 1, 4, 0, 0 });
    _ = t.add(50707, 1, 4, &.{ 1, 1, 0, 0 });
    _ = t.add(50708, 2, 7, "Parale\x00");
    _ = t.ints(u16, 50713, &.{ 2, 2 });
    _ = t.ints(u32, 50714, &p.black);
    _ = t.ints(u32, 50717, &.{p.white_level});
    var cm: [9][2]u32 = undefined;
    for (p.color_matrix, 0..) |v, i| cm[i] = sratio(v);
    t.rationals(50721, true, &cm);
    var neutral: [3][2]u32 = undefined;
    for (p.neutral, 0..) |v, i| neutral[i] = ratio(if (v > 0) v else 1, 1_000_000);
    t.rationals(50728, false, &neutral);
    _ = t.ints(u16, 50778, &.{21});

    const exif_at = std.mem.alignForward(usize, t.data, 4);
    t.patch(exif_pos, exif_at);
    t.begin(exif_at, 5);
    const exposure: u64 = @intCast(@max(p.exposure_ns, 0));
    const exposure_ratio: [2]u32 = if (exposure < 4_000_000_000) .{ @intCast(exposure), 1_000_000_000 } else .{ @intCast(exposure / 1_000_000), 1000 };
    t.rationals(33434, false, &.{exposure_ratio});
    t.rationals(33437, false, &.{ratio(p.aperture, 100)});
    _ = t.ints(u16, 34855, &.{@intCast(@min(p.iso, 0xFFFF))});
    _ = t.add(36864, 7, 4, "0231");
    t.rationals(37386, false, &.{ratio(p.focal_mm, 100)});

    const strip_at = std.mem.alignForward(usize, t.data, 4);
    @memset(t.buf[t.data..strip_at], 0);
    t.patch(strip_offset_pos, strip_at);
    t.patch(strip_count_pos, if (lossless) 0 else p.width * p.height * 2);

    const fd = try file.openWrite(out_path);
    defer file.close(fd);
    errdefer _ = std.c.unlink(out_path);
    var sink = file.Sink.init(fd, &bufs.sink);
    const w = &sink.writer;
    w.writeAll(t.buf[0..strip_at]) catch return error.WriteFailed;

    if (!lossless) {
        for (0..p.height) |y| {
            unpackRow(p.pixel_format, p.raw[y * p.row_stride ..][0..row_bytes], row);
            w.writeAll(std.mem.sliceAsBytes(row)) catch return error.WriteFailed;
        }
        try sink.flush();
        return sink.total();
    }

    jpegHeader(w, p.width, p.height, comps, precision) catch return error.WriteFailed;
    var out = BitOut{ .sink = &sink, .buf = &bufs.bits };
    var first = [2]u16{ @as(u16, 1) << @intCast(precision - 1), @as(u16, 1) << @intCast(precision - 1) };
    const row_worst = p.width * 8 + 32;
    for (0..p.height) |y| {
        unpackRow(p.pixel_format, p.raw[y * p.row_stride ..][0..row_bytes], row);
        try out.ensure(32);
        for (0..comps) |c| {
            out.diffFast(row[c], first[c]);
            first[c] = row[c];
        }
        if (p.pixel_format == 37 and comps == 2 and row_worst <= out.buf.len) {
            try out.ensure(row_worst);
            var x: usize = 2;
            while (x < row.len) : (x += 2) {
                const a = diff_lut[lut_bias + row[x] - row[x - 2]];
                const b = diff_lut[lut_bias + row[x + 1] - row[x - 1]];
                const nb: u5 = @truncate(b >> 26);
                out.putFast(((a & 0xFFFF) << nb) | (b & 0xFFFF), @intCast((a >> 26) + nb));
            }
        } else {
            for (comps..p.width) |x| {
                try out.ensure(16);
                out.diffFast(row[x], row[x - comps]);
            }
        }
    }
    try out.finish();
    w.writeAll(&.{ 0xFF, 0xD9 }) catch return error.WriteFailed;
    try sink.flush();
    if (sink.total() > std.math.maxInt(u32)) return error.Unsupported;
    var count: [4]u8 = undefined;
    std.mem.writeInt(u32, &count, @intCast(sink.total() - strip_at), .little);
    try file.pwriteAll(fd, &count, strip_count_pos);
    return sink.total();
}
