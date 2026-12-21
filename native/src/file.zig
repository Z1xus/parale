const std = @import("std");
const c = std.c;

pub const Error = error{ InvalidArgument, OpenFailed, ReadFailed, WriteFailed, OutOfMemory, Unsupported, Cancelled };

pub fn openRead(path: [*:0]const u8) Error!c_int {
    const fd = c.open(path, .{ .ACCMODE = .RDONLY, .CLOEXEC = true });
    return if (fd < 0) error.OpenFailed else fd;
}

pub fn openWrite(path: [*:0]const u8) Error!c_int {
    const fd = c.open(path, .{ .ACCMODE = .WRONLY, .CREAT = true, .TRUNC = true, .CLOEXEC = true }, @as(c_uint, 0o644));
    return if (fd < 0) error.OpenFailed else fd;
}

pub fn close(fd: c_int) void {
    _ = c.close(fd);
}

pub fn size(fd: c_int) Error!u64 {
    const end = c.lseek(fd, 0, c.SEEK.END);
    if (end < 0 or c.lseek(fd, 0, c.SEEK.SET) != 0) return error.ReadFailed;
    return @intCast(end);
}

pub fn read(fd: c_int, buf: []u8) Error!usize {
    while (true) {
        const n = c.read(fd, buf.ptr, buf.len);
        if (n >= 0) return @intCast(n);
        if (c.errno(n) != .INTR) return error.ReadFailed;
    }
}

pub fn readFull(fd: c_int, buf: []u8) Error!usize {
    var got: usize = 0;
    while (got < buf.len) {
        const n = try read(fd, buf[got..]);
        if (n == 0) break;
        got += n;
    }
    return got;
}

pub fn writeAll(fd: c_int, bytes: []const u8) Error!void {
    var done: usize = 0;
    while (done < bytes.len) {
        const n = c.write(fd, bytes[done..].ptr, bytes.len - done);
        if (n < 0) {
            if (c.errno(n) == .INTR) continue;
            return error.WriteFailed;
        }
        if (n == 0) return error.WriteFailed;
        done += @intCast(n);
    }
}

pub fn pwriteAll(fd: c_int, bytes: []const u8, offset: u64) Error!void {
    var done: usize = 0;
    while (done < bytes.len) {
        const n = c.pwrite(fd, bytes[done..].ptr, bytes.len - done, @intCast(offset + done));
        if (n < 0) {
            if (c.errno(n) == .INTR) continue;
            return error.WriteFailed;
        }
        if (n == 0) return error.WriteFailed;
        done += @intCast(n);
    }
}

pub const Sink = struct {
    fd: c_int,
    flushed: u64 = 0,
    writer: std.Io.Writer,

    pub fn init(fd: c_int, buffer: []u8) Sink {
        return .{ .fd = fd, .writer = .{ .buffer = buffer, .vtable = &.{ .drain = drain } } };
    }

    pub fn total(s: *const Sink) u64 {
        return s.flushed + s.writer.end;
    }

    pub fn flush(s: *Sink) Error!void {
        s.writer.flush() catch return error.WriteFailed;
    }

    fn put(s: *Sink, bytes: []const u8) std.Io.Writer.Error!void {
        writeAll(s.fd, bytes) catch return error.WriteFailed;
        s.flushed += bytes.len;
    }

    fn drain(w: *std.Io.Writer, data: []const []const u8, splat: usize) std.Io.Writer.Error!usize {
        const s: *Sink = @fieldParentPtr("writer", w);
        try s.put(w.buffer[0..w.end]);
        w.end = 0;
        var n: usize = 0;
        for (data[0 .. data.len - 1]) |d| {
            try s.put(d);
            n += d.len;
        }
        const last = data[data.len - 1];
        for (0..splat) |_| try s.put(last);
        return n + last.len * splat;
    }
};
