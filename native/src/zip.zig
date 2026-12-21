const std = @import("std");
const file = @import("file.zig");
const compress = @import("compress.zig");

pub const Progress = struct {
    ctx: *anyopaque,
    call: *const fn (ctx: *anyopaque, entry: u32, total_entries: u32, written: u64, total: u64) bool,
};

const Entry = struct { size: u64, crc: u32 = 0, offset: u64 = 0 };

const max32 = 0xFFFFFFFF;
const report_every = 2 * 1024 * 1024;

const Buffers = struct {
    sink: [64 * 1024]u8,
    data: [1024 * 1024]u8,
};

fn dosTime() [2]u16 {
    var ts: std.c.timespec = undefined;
    _ = std.c.clock_gettime(.REALTIME, &ts);
    const secs = std.time.epoch.EpochSeconds{ .secs = @intCast(@max(ts.sec, 315532800)) };
    const yd = secs.getEpochDay().calculateYearDay();
    const md = yd.calculateMonthDay();
    const ds = secs.getDaySeconds();
    return .{
        @as(u16, ds.getHoursIntoDay()) << 11 | @as(u16, ds.getMinutesIntoHour()) << 5 | ds.getSecondsIntoMinute() / 2,
        (@min(yd.year, 2107) - 1980) << 9 | @as(u16, md.month.numeric()) << 5 | (md.day_index + 1),
    };
}

fn header(w: *std.Io.Writer, comptime central: bool, name: []const u8, e: Entry, time: [2]u16) std.Io.Writer.Error!void {
    const big_size = e.size >= max32;
    const big_offset = central and e.offset >= max32;
    const extra_len: u16 = if (central) 8 * (@as(u16, @intFromBool(big_size)) * 2 + @intFromBool(big_offset)) else if (big_size) 16 else 0;
    const version: u16 = if (big_size or big_offset) 45 else 20;
    try w.writeInt(u32, if (central) 0x02014b50 else 0x04034b50, .little);
    if (central) try w.writeInt(u16, version, .little);
    try w.writeInt(u16, version, .little);
    try w.writeInt(u16, 0x0800, .little);
    try w.writeInt(u16, 0, .little);
    try w.writeInt(u16, time[0], .little);
    try w.writeInt(u16, time[1], .little);
    try w.writeInt(u32, e.crc, .little);
    const small: u32 = if (big_size) max32 else @intCast(e.size);
    try w.writeInt(u32, small, .little);
    try w.writeInt(u32, small, .little);
    try w.writeInt(u16, @intCast(name.len), .little);
    try w.writeInt(u16, if (extra_len > 0) extra_len + 4 else 0, .little);
    if (central) {
        try w.writeAll(&([_]u8{0} ** 10));
        try w.writeInt(u32, if (big_offset) max32 else @intCast(e.offset), .little);
    }
    try w.writeAll(name);
    if (extra_len == 0) return;
    try w.writeInt(u16, 1, .little);
    try w.writeInt(u16, extra_len, .little);
    if (big_size) {
        try w.writeInt(u64, e.size, .little);
        try w.writeInt(u64, e.size, .little);
    }
    if (big_offset) try w.writeInt(u64, e.offset, .little);
}

fn trailer(w: *std.Io.Writer, count: u64, cd_offset: u64, cd_size: u64) std.Io.Writer.Error!void {
    const big = count >= 0xFFFF or cd_offset >= max32 or cd_size >= max32;
    if (big) {
        const at = cd_offset + cd_size;
        try w.writeInt(u32, 0x06064b50, .little);
        try w.writeInt(u64, 44, .little);
        try w.writeInt(u16, 45, .little);
        try w.writeInt(u16, 45, .little);
        try w.writeInt(u64, 0, .little);
        try w.writeInt(u64, count, .little);
        try w.writeInt(u64, count, .little);
        try w.writeInt(u64, cd_size, .little);
        try w.writeInt(u64, cd_offset, .little);
        try w.writeInt(u32, 0x07064b50, .little);
        try w.writeInt(u32, 0, .little);
        try w.writeInt(u64, at, .little);
        try w.writeInt(u32, 1, .little);
    }
    try w.writeInt(u32, 0x06054b50, .little);
    try w.writeInt(u32, 0, .little);
    const n: u16 = if (big) 0xFFFF else @intCast(count);
    try w.writeInt(u16, n, .little);
    try w.writeInt(u16, n, .little);
    try w.writeInt(u32, if (big) max32 else @intCast(cd_size), .little);
    try w.writeInt(u32, if (big) max32 else @intCast(cd_offset), .little);
    try w.writeInt(u16, 0, .little);
}

pub fn packStore(names: []const [:0]const u8, srcs: []const [:0]const u8, out_path: [*:0]const u8, progress: ?Progress) file.Error!u64 {
    if (names.len != srcs.len or names.len > std.math.maxInt(u32)) return error.InvalidArgument;
    for (names) |n| if (n.len == 0 or n.len > 0xFFFF) return error.InvalidArgument;
    const alloc = std.heap.c_allocator;
    const entries = alloc.alloc(Entry, names.len) catch return error.OutOfMemory;
    defer alloc.free(entries);
    var total: u64 = 0;
    for (srcs, entries) |src, *e| {
        const fd = try file.openRead(src);
        defer file.close(fd);
        e.* = .{ .size = try file.size(fd) };
        total = std.math.add(u64, total, e.size) catch return error.Unsupported;
        if (total > std.math.maxInt(i64)) return error.Unsupported;
    }
    const bufs = alloc.create(Buffers) catch return error.OutOfMemory;
    defer alloc.destroy(bufs);
    const out = try file.openWrite(out_path);
    defer file.close(out);
    errdefer _ = std.c.unlink(out_path);
    var sink = file.Sink.init(out, &bufs.sink);
    const w = &sink.writer;
    const time = dosTime();
    const count: u32 = @intCast(names.len);
    var written: u64 = 0;
    var reported: u64 = 0;
    for (names, srcs, entries, 0..) |name, src, *e, i| {
        if (progress) |p| if (!p.call(p.ctx, @intCast(i), count, written, total)) return error.Cancelled;
        reported = written;
        e.offset = sink.total();
        header(w, false, name, e.*, time) catch return error.WriteFailed;
        const fd = try file.openRead(src);
        defer file.close(fd);
        var left = e.size;
        while (left > 0) {
            const n = try file.read(fd, bufs.data[0..@min(bufs.data.len, left)]);
            if (n == 0) return error.ReadFailed;
            e.crc = compress.crc32(e.crc, bufs.data[0..n]);
            w.writeAll(bufs.data[0..n]) catch return error.WriteFailed;
            left -= n;
            written += n;
            if (progress) |p| if (written - reported >= report_every) {
                reported = written;
                if (!p.call(p.ctx, @intCast(i), count, written, total)) return error.Cancelled;
            };
        }
        try sink.flush();
        var crc: [4]u8 = undefined;
        std.mem.writeInt(u32, &crc, e.crc, .little);
        try file.pwriteAll(out, &crc, e.offset + 14);
    }
    const cd_offset = sink.total();
    for (names, entries) |name, e| header(w, true, name, e, time) catch return error.WriteFailed;
    trailer(w, count, cd_offset, sink.total() - cd_offset) catch return error.WriteFailed;
    try sink.flush();
    if (std.c.fsync(out) != 0) return error.WriteFailed;
    if (progress) |p| if (!p.call(p.ctx, count -| 1, count, written, total)) return error.Cancelled;
    return sink.total();
}
