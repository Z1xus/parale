const std = @import("std");

const cells = 192;
const edge = 640;
pub const header = 4 + 9 * 3;
pub const Output = [header + cells * 4]f32;

const Point = struct {
    x: usize,
    y: usize,
    dx: f32 = 0,
    dy: f32 = 0,

    fn u(p: Point) f32 {
        return @as(f32, @floatFromInt(p.x)) + p.dx;
    }

    fn v(p: Point) f32 {
        return @as(f32, @floatFromInt(p.y)) + p.dy;
    }

    fn distanceSquared(a: Point, b: Point, sx: f32, sy: f32) f32 {
        const dx = (a.u() - b.u()) * sx;
        const dy = (a.v() - b.v()) * sy;
        return dx * dx + dy * dy;
    }
};

const Image = struct { data: []u8, w: usize, h: usize };

const Track = struct {
    point: Point,
    id: u24,
    age: u8 = 1,
    patch: [100]u8 = undefined,

    fn start(img: Image, p: Point, id: u24) Track {
        var track = Track{ .point = p, .id = id };
        for (0..10) |y| {
            const row = img.data[(p.y + y - 5) * img.w + p.x - 5 ..];
            @memcpy(track.patch[y * 10 ..][0..10], row[0..10]);
        }
        return track;
    }

    fn locate(t: *const Track, img: Image, shift: Shift) ?Point {
        const x = @as(i32, @intCast(t.point.x)) + shift.dx;
        const y = @as(i32, @intCast(t.point.y)) + shift.dy;
        if (x < 7 or y < 7 or x + 7 > img.w or y + 7 > img.h) return null;
        var best: i32 = std.math.maxInt(i32);
        var p: Point = undefined;
        for (@intCast(y - 2)..@intCast(y + 3)) |v| {
            for (@intCast(x - 2)..@intCast(x + 3)) |u| {
                var sum: i32 = 0;
                var sq: i32 = 0;
                for (1..9) |j| {
                    const row = img.data[(v + j - 5) * img.w + u - 5 ..];
                    for (1..9) |i| {
                        const d = @as(i32, t.patch[j * 10 + i]) - row[i];
                        sum += d;
                        sq += d * d;
                    }
                }
                const error2 = sq * 64 - sum * sum;
                if (error2 < best) {
                    p = .{ .x = u, .y = v };
                    best = error2;
                }
            }
        }
        return t.refine(img, p);
    }

    fn refine(t: *const Track, img: Image, p: Point) ?Point {
        const a = &t.patch;
        const b = img.data[(p.y - 5) * img.w + p.x - 5 ..];
        var xx: i32 = 0;
        var xy: i32 = 0;
        var yy: i32 = 0;
        var xe: i32 = 0;
        var ye: i32 = 0;
        var ee: i32 = 0;
        var sum: i32 = 0;
        var gx: i32 = 0;
        var gy: i32 = 0;
        for (1..9) |y| {
            for (1..9) |x| {
                const i = y * 10 + x;
                const j = y * img.w + x;
                const dx = @as(i32, a[i + 1]) - a[i - 1] + b[j + 1] - b[j - 1];
                const dy = @as(i32, a[i + 10]) - a[i - 10] + b[j + img.w] - b[j - img.w];
                const e = @as(i32, a[i]) - b[j];
                xx += dx * dx;
                xy += dx * dy;
                yy += dy * dy;
                xe += dx * e;
                ye += dy * e;
                ee += e * e;
                sum += e;
                gx += dx;
                gy += dy;
            }
        }
        const hxx: f32 = @floatFromInt(xx - @divTrunc(gx * gx, 64));
        const hxy: f32 = @floatFromInt(xy - @divTrunc(gx * gy, 64));
        const hyy: f32 = @floatFromInt(yy - @divTrunc(gy * gy, 64));
        const det = hxx * hyy - hxy * hxy;
        if (det <= 15000 * (hxx + hyy)) return null;
        const ex: f32 = @floatFromInt(xe - @divTrunc(gx * sum, 64));
        const ey: f32 = @floatFromInt(ye - @divTrunc(gy * sum, 64));
        const dx = 4 * (hyy * ex - hxy * ey) / det;
        const dy = 4 * (hxx * ey - hxy * ex) / det;
        if (@abs(dx) > 1.2 or @abs(dy) > 1.2) return null;
        const error2: f32 = @floatFromInt(ee - @divTrunc(sum * sum, 64));
        if (error2 - (ex * dx + ey * dy) / 4 > 480 + (hxx + hyy) * 0.01) return null;
        return .{ .x = p.x, .y = p.y, .dx = dx, .dy = dy };
    }
};

const Frame = struct {
    const area = edge * edge;
    pixels: [area + area / 4 + area / 16]u8,
    levels: [3]Image,
    tracks: [cells]Track,
    count: usize,

    fn build(f: *Frame, src: []const u8, src_w: usize, src_h: usize, stride: usize, w: usize, h: usize) void {
        var offset: usize = 0;
        var columns: [edge]usize = undefined;
        const resize = src_w != w and (src_w != w * 2 or src_h != h * 2);
        if (resize) {
            for (columns[0..w], 0..) |*x, i| x.* = sample(i, src_w, w);
        }
        for (&f.levels, 0..) |*level, i| {
            const shift: u2 = @intCast(i);
            const width = w >> shift;
            const height = h >> shift;
            level.* = .{ .data = f.pixels[offset..][0 .. width * height], .w = width, .h = height };
            offset += level.data.len;
            const input = if (i == 0) src else f.levels[i - 1].data;
            const pitch = if (i == 0) stride else f.levels[i - 1].w;
            for (0..height) |y| {
                const row = level.data[y * width ..][0..width];
                if (i == 0 and src_w == w) {
                    @memcpy(row, input[y * pitch ..][0..width]);
                    continue;
                }
                const scaled = i == 0 and resize;
                const start = input[(if (scaled) sample(y, src_h, h) else y * 2) * pitch ..];
                for (row, 0..) |*value, x| {
                    const base = start[if (scaled) columns[x] else x * 2..];
                    value.* = @intCast((@as(u16, base[0]) + base[1] + base[pitch] + base[pitch + 1] + 2) / 4);
                }
            }
        }
    }

    fn sample(i: usize, input: usize, output: usize) usize {
        return ((2 * i + 1) * input + output) / (2 * output) - 1;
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

fn corner(img: Image, cell: usize, cols: usize, rows: usize) ?Point {
    const x0 = @max((cell % cols * img.w + cols - 1) / cols, 16);
    const y0 = @max((cell / cols * img.h + rows - 1) / rows, 16);
    const x1 = @min(((cell % cols + 1) * img.w + cols - 1) / cols, img.w - 16);
    const y1 = @min(((cell / cols + 1) * img.h + rows - 1) / rows, img.h - 16);
    var best: i64 = 600;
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
    const Lanes = @Vector(8, if (@import("builtin").cpu.arch == .x86_64) i32 else i16);
    var sum: Lanes = @splat(0);
    inline for (0..8) |row| {
        const x: Lanes = @as(@Vector(8, u8), a[row * stride ..][0..8].*);
        const y: Lanes = @as(@Vector(8, u8), b[row * stride ..][0..8].*);
        sum += @intCast(@abs(x - y));
    }
    return @intCast(@reduce(.Add, sum));
}

fn match(from: *const Frame, to: *const Frame, p: Point) ?Point {
    var q = Point{ .x = p.x >> 2, .y = p.y >> 2 };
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

const Shift = struct {
    dx: i32,
    dy: i32,

    fn estimate(p: Point, from: *const Frame, to: *const Frame) ?Shift {
        const q = match(from, to, p) orelse return null;
        const back = match(to, from, q) orelse return null;
        if (back.distanceSquared(p, 1, 1) > 3) return null;
        return .{
            .dx = @as(i32, @intCast(q.x)) - @as(i32, @intCast(p.x)),
            .dy = @as(i32, @intCast(q.y)) - @as(i32, @intCast(p.y)),
        };
    }

    fn local(prev: *const Frame, shifts: []const ?Shift, index: usize) ?Shift {
        const p = prev.tracks[index].point;
        const radius = @as(f32, @floatFromInt(prev.levels[0].w)) * 0.22;
        var xs: [cells]i32 = undefined;
        var ys: [cells]i32 = undefined;
        var n: usize = 0;
        for (prev.tracks[0..prev.count], shifts) |*item, maybe| {
            const shift = maybe orelse continue;
            if (item.point.distanceSquared(p, 1, 1) > radius * radius) continue;
            xs[n] = shift.dx;
            ys[n] = shift.dy;
            n += 1;
        }
        if (n < 3) return shifts[index];
        std.mem.sort(i32, xs[0..n], {}, std.sort.asc(i32));
        std.mem.sort(i32, ys[0..n], {}, std.sort.asc(i32));
        return .{ .dx = xs[n / 2], .dy = ys[n / 2] };
    }
};

pub const Tracker = struct {
    frames: [2]Frame = undefined,
    next: u1 = 0,
    width: usize = 0,
    height: usize = 0,
    max_edge: usize = 0,
    max_points: usize = 0,
    id: u24 = 0,

    pub fn track(
        t: *Tracker,
        src: []const u8,
        width: usize,
        height: usize,
        stride: usize,
        reset: bool,
        max_edge: usize,
        max_points: usize,
        out: *Output,
    ) ?usize {
        if (width < 64 or height < 64 or stride < width or src.len < width or (src.len - width) / stride < height - 1) return null;
        if (max_edge > edge or max_points < 8 or max_points > cells) return null;
        const cols: usize = if (max_points <= 64) 8 else 16;
        const rows = max_points / cols;
        const longest = @max(width, height);
        const size = @min(max_edge, longest);
        const w = width * size / longest;
        const h = height * size / longest;
        if (w < 64 or h < 64) return null;
        const prev = &t.frames[t.next ^ 1];
        const cur = &t.frames[t.next];
        cur.build(src, width, height, stride, w, h);
        quality(cur.levels[0], out);
        const sx = @as(f32, @floatFromInt(width)) / @as(f32, @floatFromInt(w));
        const sy = @as(f32, @floatFromInt(height)) / @as(f32, @floatFromInt(h));
        var occupied: [cells]bool = @splat(false);
        var movement: [cells]f32 = undefined;
        var n: usize = 0;
        if (!reset and t.width == width and t.height == height and t.max_edge == max_edge and t.max_points == max_points) {
            var shifts: [cells]?Shift = undefined;
            for (prev.tracks[0..prev.count], 0..) |*old, i| shifts[i] = Shift.estimate(old.point, prev, cur);
            for (prev.tracks[0..prev.count], 0..) |*old, i| {
                const p = old.point;
                const shift = Shift.local(prev, shifts[0..prev.count], i) orelse continue;
                const refined = old.locate(cur.levels[0], shift) orelse continue;
                occupied[refined.y * rows / h * cols + refined.x * cols / w] = true;
                cur.tracks[n] = old.*;
                cur.tracks[n].point = refined;
                cur.tracks[n].age +|= 1;
                movement[n] = refined.distanceSquared(p, sx, sy);
                n += 1;
            }
        }
        std.mem.sort(f32, movement[0..n], {}, std.sort.asc(f32));
        out[3] = 0;
        if (n > 0) {
            const lo = @sqrt(movement[(n - 1) / 2]);
            const hi = @sqrt(movement[n / 2]);
            out[3] = (lo + hi) * 0.5;
        }
        cur.count = n;
        for (occupied[0 .. rows * cols], 0..) |full, cell| {
            if (cur.count == max_points) break;
            if (full) continue;
            const p = corner(cur.levels[0], cell, cols, rows) orelse continue;
            for (cur.tracks[0..cur.count]) |*other| {
                if (p.distanceSquared(other.point, 1, 1) < 144) break;
            } else {
                t.id = if (t.id == std.math.maxInt(u24)) 1 else t.id + 1;
                cur.tracks[cur.count] = Track.start(cur.levels[0], p, t.id);
                cur.count += 1;
            }
        }
        for (cur.tracks[0..cur.count], 0..) |*feature, i| {
            const offset = header + 3 * i;
            out[offset] = @floatFromInt(feature.id);
            out[offset + 1] = (feature.point.u() + 0.5) * sx - 0.5;
            out[offset + 2] = (feature.point.v() + 0.5) * sy - 0.5;
            out[header + 3 * cur.count + i] = @floatFromInt(feature.age);
        }
        t.next ^= 1;
        t.width = width;
        t.height = height;
        t.max_edge = max_edge;
        t.max_points = max_points;
        return cur.count;
    }
};
