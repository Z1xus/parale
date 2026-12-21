const std = @import("std");
const file = @import("file.zig");
extern "c" fn gzopen(path: [*:0]const u8, mode: [*:0]const u8) ?*anyopaque;
extern "c" fn gzwrite(gz: *anyopaque, buf: [*]const u8, len: c_uint) c_int;
extern "c" fn gzclose(gz: *anyopaque) c_int;

extern "c" fn crc32_z(crc: c_ulong, buf: [*]const u8, len: usize) c_ulong;

pub fn crc32(crc: u32, bytes: []const u8) u32 {
    return @truncate(crc32_z(crc, bytes.ptr, bytes.len));
}

pub fn gzipFile(src: [*:0]const u8, dst: [*:0]const u8) file.Error!u64 {
    const input = try file.openRead(src);
    defer file.close(input);
    const buf = std.heap.c_allocator.alloc(u8, 128 * 1024) catch return error.OutOfMemory;
    defer std.heap.c_allocator.free(buf);
    const gz = gzopen(dst, "wb1e") orelse return error.OpenFailed;
    errdefer _ = std.c.unlink(dst);
    {
        errdefer _ = gzclose(gz);
        while (true) {
            const len = try file.read(input, buf);
            if (len == 0) break;
            if (gzwrite(gz, buf.ptr, @intCast(len)) != len) return error.WriteFailed;
        }
    }
    if (gzclose(gz) != 0) return error.WriteFailed;
    const out = try file.openRead(dst);
    defer file.close(out);
    if (std.c.fsync(out) != 0) return error.WriteFailed;
    return file.size(out);
}
