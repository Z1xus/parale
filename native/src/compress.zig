const std = @import("std");
const builtin = @import("builtin");
const file = @import("file.zig");
const flate = std.compress.flate;

const table = blk: {
    @setEvalBranchQuota(100_000);
    var t: [8][256]u32 = undefined;
    for (0..256) |i| {
        var v: u32 = i;
        for (0..8) |_| v = if (v & 1 != 0) (v >> 1) ^ 0xEDB88320 else v >> 1;
        t[0][i] = v;
    }
    for (0..256) |i| {
        for (1..8) |k| t[k][i] = (t[k - 1][i] >> 8) ^ t[0][t[k - 1][i] & 0xFF];
    }
    break :blk t;
};

fn softUpdate(seed: u32, bytes: []const u8) u32 {
    var v = seed;
    var p = bytes;
    while (p.len >= 8) : (p = p[8..]) {
        const lo = std.mem.readInt(u32, p[0..4], .little) ^ v;
        const hi = std.mem.readInt(u32, p[4..8], .little);
        v = table[7][lo & 0xFF] ^ table[6][(lo >> 8) & 0xFF] ^ table[5][(lo >> 16) & 0xFF] ^ table[4][lo >> 24] ^
            table[3][hi & 0xFF] ^ table[2][(hi >> 8) & 0xFF] ^ table[1][(hi >> 16) & 0xFF] ^ table[0][hi >> 24];
    }
    for (p) |b| v = (v >> 8) ^ table[0][(v ^ b) & 0xFF];
    return v;
}

fn hwUpdate(seed: u32, bytes: []const u8) u32 {
    var v = seed;
    var p = bytes;
    while (p.len >= 8) : (p = p[8..]) {
        v = asm (".arch_extension crc\ncrc32x %[r:w], %[v:w], %[d:x]"
            : [r] "=r" (-> u32),
            : [v] "r" (v),
              [d] "r" (std.mem.readInt(u64, p[0..8], .little)),
        );
    }
    for (p) |b| {
        v = asm (".arch_extension crc\ncrc32b %[r:w], %[v:w], %[d:w]"
            : [r] "=r" (-> u32),
            : [v] "r" (v),
              [d] "r" (@as(u32, b)),
        );
    }
    return v;
}

fn hasHwCrc() bool {
    if (builtin.cpu.arch != .aarch64) return false;
    if (comptime std.Target.aarch64.featureSetHas(builtin.cpu.features, .crc)) return true;
    return std.c.getauxval(16) & (1 << 7) != 0;
}

pub fn crc32(crc: u32, bytes: []const u8) u32 {
    return ~(if (hasHwCrc()) hwUpdate(~crc, bytes) else softUpdate(~crc, bytes));
}

const GzipState = struct {
    sink_buf: [64 * 1024]u8,
    window: [flate.max_window_len]u8,
    read_buf: [256 * 1024]u8,
    deflate: flate.Compress,
};

pub fn gzipFile(src: [*:0]const u8, dst: [*:0]const u8) file.Error!u64 {
    const in = try file.openRead(src);
    defer file.close(in);
    const out = try file.openWrite(dst);
    defer file.close(out);
    errdefer _ = std.c.unlink(dst);
    const st = std.heap.c_allocator.create(GzipState) catch return error.OutOfMemory;
    defer std.heap.c_allocator.destroy(st);
    var sink = file.Sink.init(out, &st.sink_buf);
    const w = &sink.writer;
    w.writeAll(&.{ 0x1f, 0x8b, 0x08, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x03 }) catch return error.WriteFailed;
    st.deflate = flate.Compress.init(w, &st.window, .raw, .fastest) catch return error.WriteFailed;
    var crc: u32 = 0;
    var len: u32 = 0;
    while (true) {
        const n = try file.read(in, &st.read_buf);
        if (n == 0) break;
        crc = crc32(crc, st.read_buf[0..n]);
        len +%= @truncate(n);
        st.deflate.writer.writeAll(st.read_buf[0..n]) catch return error.WriteFailed;
    }
    st.deflate.finish() catch return error.WriteFailed;
    w.writeInt(u32, crc, .little) catch return error.WriteFailed;
    w.writeInt(u32, len, .little) catch return error.WriteFailed;
    try sink.flush();
    return sink.total();
}
