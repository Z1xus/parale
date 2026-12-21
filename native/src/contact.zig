const std = @import("std");

const font = [10][7]u5{
    .{ 0x0E, 0x11, 0x13, 0x15, 0x19, 0x11, 0x0E },
    .{ 0x04, 0x0C, 0x04, 0x04, 0x04, 0x04, 0x0E },
    .{ 0x0E, 0x11, 0x01, 0x02, 0x04, 0x08, 0x1F },
    .{ 0x1F, 0x02, 0x04, 0x02, 0x01, 0x11, 0x0E },
    .{ 0x02, 0x06, 0x0A, 0x12, 0x1F, 0x02, 0x02 },
    .{ 0x1F, 0x10, 0x1E, 0x01, 0x01, 0x11, 0x0E },
    .{ 0x06, 0x08, 0x10, 0x1E, 0x11, 0x11, 0x0E },
    .{ 0x1F, 0x01, 0x02, 0x04, 0x08, 0x08, 0x08 },
    .{ 0x0E, 0x11, 0x11, 0x0E, 0x11, 0x11, 0x0E },
    .{ 0x0E, 0x11, 0x11, 0x0F, 0x01, 0x02, 0x0C },
};

const background = [4]u8{ 18, 18, 18, 255 };
const border = [4]u8{ 8, 8, 8, 255 };
const ink = [4]u8{ 245, 245, 245, 255 };
const border_px = 2;

const Cell = struct {
    px: [][4]u8,
    stride: usize,
    x: usize,
    y: usize,
    w: usize,
    h: usize,

    fn at(cell: Cell, x: usize, y: usize) *[4]u8 {
        return &cell.px[(cell.y + y) * cell.stride + cell.x + x];
    }

    fn fill(cell: Cell, x: usize, y: usize, w: usize, h: usize, color: [4]u8) void {
        for (y..y + h) |row| @memset(cell.px[(cell.y + row) * cell.stride + cell.x + x ..][0..w], color);
    }
};

fn drawBorder(cell: Cell) void {
    cell.fill(0, 0, cell.w, border_px, border);
    cell.fill(0, cell.h - border_px, cell.w, border_px, border);
    cell.fill(0, border_px, border_px, cell.h - 2 * border_px, border);
    cell.fill(cell.w - border_px, border_px, border_px, cell.h - 2 * border_px, border);
}

fn drawLabel(cell: Cell, number: usize) void {
    const s = std.math.clamp(cell.w / 120, 1, 6);
    const ph = 13 * s;
    const r = ph / 2;
    const pw = 17 * s + 2 * r;
    const ox = border_px + 3 * s;
    const oy = border_px + 3 * s;
    if (ox + pw + border_px > cell.w or oy + ph + border_px > cell.h) return;
    const rf: f32 = @floatFromInt(ph);
    const radius = rf / 2;
    const right: f32 = @floatFromInt(pw - r);
    for (0..ph) |y| {
        const dy = @as(f32, @floatFromInt(y)) + 0.5 - radius;
        for (0..pw) |x| {
            const fx = @as(f32, @floatFromInt(x)) + 0.5;
            const dx = if (fx < radius) radius - fx else if (fx > right) fx - right else 0;
            if (dx * dx + dy * dy > radius * radius) continue;
            const p = cell.at(ox + x, oy + y);
            for (p[0..3]) |*ch| ch.* = @intCast(@as(u16, ch.*) * 40 / 255 + 8);
        }
    }
    const digits = [3]usize{ number / 100 % 10, number / 10 % 10, number % 10 };
    for (digits, 0..) |d, k| {
        for (font[d], 0..) |bits, gy| {
            for (0..5) |gx| {
                if ((bits >> @intCast(4 - gx)) & 1 == 0) continue;
                cell.fill(ox + r + k * 6 * s + gx * s, oy + 3 * s + gy * s, s, s, ink);
            }
        }
    }
}

pub fn contactSheet(tiles: []const u8, tile_w: usize, tile_h: usize, cols: usize, rows: usize, count: usize, out: []u8) bool {
    if (tile_w <= 2 * border_px or tile_h <= 2 * border_px or cols == 0 or rows == 0 or count > cols * rows) return false;
    const tile_bytes = tile_w * tile_h * 4;
    const stride = cols * tile_w;
    const total = stride * rows * tile_h;
    if (tiles.len < count * tile_bytes or out.len < total * 4) return false;
    const px = std.mem.bytesAsSlice([4]u8, out[0 .. total * 4]);
    for (count..cols * rows) |i| {
        const cell = Cell{ .px = px, .stride = stride, .x = i % cols * tile_w, .y = i / cols * tile_h, .w = tile_w, .h = tile_h };
        cell.fill(0, 0, tile_w, tile_h, background);
    }
    for (0..count) |i| {
        const cell = Cell{ .px = px, .stride = stride, .x = i % cols * tile_w, .y = i / cols * tile_h, .w = tile_w, .h = tile_h };
        const src = tiles[i * tile_bytes ..][0..tile_bytes];
        for (0..tile_h) |y| @memcpy(std.mem.sliceAsBytes(px[(cell.y + y) * stride + cell.x ..][0..tile_w]), src[y * tile_w * 4 ..][0 .. tile_w * 4]);
        drawBorder(cell);
        drawLabel(cell, i + 1);
    }
    return true;
}
