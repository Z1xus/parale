const std = @import("std");

const cols = 16;
const rows = 12;
const cells = cols * rows;
const edge = 768;
pub const header = 4 + 9 * 3;
pub const Output = [header + cells * 3]f32;

const Point = struct {
    x: usize,
    y: usize,
    id: u24 = 0,

    fn distanceSquared(a: Point, b: Point) u32 {
        const dx = @max(a.x, b.x) - @min(a.x, b.x);
        const dy = @max(a.y, b.y) - @min(a.y, b.y);
        return @intCast(dx * dx + dy * dy);
    }
};

const Image = struct { data: []u8, w: usize, h: usize };

const Frame = struct {
    const area = edge * edge;
    pixels: [area + area / 4 + area / 16]u8,
    levels: [3]Image,
    points: [cells]Point,
    count: usize,

    fn build(f: *Frame, src: []const u8, stride: usize, w: usize, h: usize, step: usize) void {
        var offset: usize = 0;
        for (&f.levels, 0..) |*level, i| {
            const shift: u2 = @intCast(i);
            const width = w >> shift;
            const height = h >> shift;
            level.* = .{ .data = f.pixels[offset..][0 .. width * height], .w = width, .h = height };
            offset += level.data.len;
            const input = if (i == 0) src else f.levels[i - 1].data;
            const pitch = if (i == 0) stride else f.levels[i - 1].w;
            const scale = if (i == 0) step else 2;
            for (0..height) |y| {
                const row = level.data[y * width ..][0..width];
                const start = input[y * scale * pitch ..];
                if (scale == 1) {
                    @memcpy(row, start[0..width]);
                    continue;
                }
                for (row, 0..) |*value, x| {
                    const base = start[x * scale ..];
                    value.* = @intCast((@as(u16, base[0]) + base[1] + base[pitch] + base[pitch + 1] + 2) / 4);
                }
            }
        }
    }
};

fn quality(img: Image, out: *Output) void {
    const w = img.w;
    @memset(out[0..3], 0);
    for (0..9) |i| {
        var energy: u64 = 0;
        var dark: usize = 0;
        var clipped: usize = 0;
        var total: usize = 0;
        var y = i / 3 * img.h / 3 + 1;
        while (y + 1 < (i / 3 + 1) * img.h / 3) : (y += 2) {
            var x = i % 3 * w / 3 + 1;
            while (x + 1 < (i % 3 + 1) * w / 3) : (x += 2) {
                const j = y * w + x;
                const luma: i32 = img.data[j];
                const lap = 4 * luma - img.data[j - w] - img.data[j + w] - img.data[j - 1] - img.data[j + 1];
                energy += @intCast(lap * lap);
                dark += @intFromBool(luma <= 20);
                clipped += @intFromBool(luma >= 233);
                total += 1;
            }
        }
        for ([_]u64{ energy, dark, clipped }, 0..) |sum, j| {
            const mean = @as(f32, @floatFromInt(sum)) / @as(f32, @floatFromInt(total));
            out[4 + 3 * i + j] = mean;
            out[j] += mean / 9;
        }
    }
}

fn corner(img: Image, cell: usize) ?Point {
    const x0 = @max((cell % cols * img.w + cols - 1) / cols, 16);
    const y0 = @max((cell / cols * img.h + rows - 1) / rows, 16);
    const x1 = @min(((cell % cols + 1) * img.w + cols - 1) / cols, img.w - 16);
    const y1 = @min(((cell / cols + 1) * img.h + rows - 1) / rows, img.h - 16);
    var best: i64 = 150;
    var point: ?Point = null;
    var y = y0;
    while (y < y1) : (y += 3) {
        var x = x0;
        while (x < x1) : (x += 3) {
            var xx: i32 = 0;
            var xy: i32 = 0;
            var yy: i32 = 0;
            for (y - 1..y + 2) |v| {
                for (x - 1..x + 2) |u| {
                    const i = v * img.w + u;
                    const dx = @as(i32, img.data[i + 1]) - img.data[i - 1];
                    const dy = @as(i32, img.data[i + img.w]) - img.data[i - img.w];
                    xx += dx * dx;
                    xy += dx * dy;
                    yy += dy * dy;
                }
            }
            const score = @divTrunc(@as(i64, xx) * yy - @as(i64, xy) * xy, xx + yy + 1);
            if (score > best) {
                best = score;
                point = .{ .x = x, .y = y };
            }
        }
    }
    return point;
}

inline fn difference(a: []const u8, b: []const u8, stride: usize) u16 {
    var sum: @Vector(8, u16) = @splat(0);
    inline for (0..8) |row| {
        const x: @Vector(8, u8) = a[row * stride ..][0..8].*;
        const y: @Vector(8, u8) = b[row * stride ..][0..8].*;
        sum += @max(x, y) - @min(x, y);
    }
    return @reduce(.Add, sum);
}

fn match(from: *const Frame, to: *const Frame, p: Point) ?Point {
    var q = Point{ .x = p.x >> 2, .y = p.y >> 2, .id = p.id };
    inline for (.{ 2, 1, 0 }) |i| {
        const img = from.levels[i];
        const x = p.x >> i;
        const y = p.y >> i;
        if (x < 4 or y < 4 or x + 4 > img.w or y + 4 > img.h) return null;
        const ref = img.data[(y - 4) * img.w + x - 4 ..];
        if (i != 2) {
            q.x = q.x * 2 + x % 2;
            q.y = q.y * 2 + y % 2;
        }
        const r = if (i == 2) 6 else 2;
        const left = @max(q.x -| r, 4);
        const right = @min(q.x + r, img.w - 4);
        const top = @max(q.y -| r, 4);
        const bottom = @min(q.y + r, img.h - 4);
        var best: u16 = std.math.maxInt(u16);
        for (top..bottom + 1) |v| {
            for (left..right + 1) |u| {
                const other = to.levels[i].data[(v - 4) * img.w + u - 4 ..];
                const score = difference(ref, other, img.w);
                if (score < best) {
                    best = score;
                    q.x = u;
                    q.y = v;
                }
            }
        }
        if (i == 0 and best > 64 * 24) return null;
    }
    return q;
}

pub const Tracker = struct {
    frames: [2]Frame = undefined,
    next: u1 = 0,
    width: usize = 0,
    height: usize = 0,
    id: u24 = 0,

    pub fn track(t: *Tracker, src: []const u8, width: usize, height: usize, stride: usize, reset: bool, out: *Output) ?usize {
        if (width < 64 or height < 64 or stride < width or src.len < width or (src.len - width) / stride < height - 1) return null;
        const step = (@max(width, height) + edge - 1) / edge;
        const w = width / step;
        const h = height / step;
        if (w < 64 or h < 64) return null;
        const prev = &t.frames[t.next ^ 1];
        const cur = &t.frames[t.next];
        cur.build(src, stride, w, h, step);
        quality(cur.levels[0], out);
        var grid: [cells]?Point = @splat(null);
        var movement: [cells]u32 = undefined;
        var n: usize = 0;
        if (!reset and t.width == width and t.height == height) {
            for (prev.points[0..prev.count]) |p| {
                const q = match(prev, cur, p) orelse continue;
                const cell = q.y * rows / h * cols + q.x * cols / w;
                if (grid[cell] != null) continue;
                const back = match(cur, prev, q) orelse continue;
                if (back.distanceSquared(p) > 2) continue;
                grid[cell] = q;
                movement[n] = q.distanceSquared(p);
                n += 1;
            }
        }
        std.mem.sort(u32, movement[0..n], {}, std.sort.asc(u32));
        out[3] = 0;
        if (n > 0) {
            const lo = @sqrt(@as(f32, @floatFromInt(movement[(n - 1) / 2])));
            const hi = @sqrt(@as(f32, @floatFromInt(movement[n / 2])));
            out[3] = (lo + hi) * 0.5 * @as(f32, @floatFromInt(step));
        }
        cur.count = 0;
        for (grid, 0..) |entry, cell| {
            var p = entry orelse corner(cur.levels[0], cell) orelse continue;
            if (p.id == 0) {
                t.id = if (t.id == std.math.maxInt(u24)) 1 else t.id + 1;
                p.id = t.id;
            }
            const offset = header + 3 * cur.count;
            out[offset] = @floatFromInt(p.id);
            const center: f32 = if (step == 1) 0 else 0.5;
            out[offset + 1] = @as(f32, @floatFromInt(p.x * step)) + center;
            out[offset + 2] = @as(f32, @floatFromInt(p.y * step)) + center;
            cur.points[cur.count] = p;
            cur.count += 1;
        }
        t.next ^= 1;
        t.width = width;
        t.height = height;
        return cur.count;
    }
};
