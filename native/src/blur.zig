const std = @import("std");

const V = @Vector(16, i16);
const Sum = @Vector(16, i32);
const even: @Vector(16, i32) = std.simd.iota(i32, 16) * @as(V, @splat(2));
const odd: @Vector(16, i32) = even + @as(V, @splat(1));

fn pick(bytes: *const [32]u8, comptime mask: @Vector(16, i32)) V {
    const v: @Vector(32, u8) = bytes.*;
    return @intCast(@shuffle(u8, v, undefined, mask));
}

fn lapAt(up: []const u8, mid: []const u8, dn: []const u8, x: usize) i32 {
    return 4 * @as(i32, mid[x]) - mid[x - 1] - mid[x + 1] - up[x] - dn[x];
}

pub fn sharpness(y: []const u8, width: usize, height: usize, stride: usize) f32 {
    if (width < 8 or height < 8 or stride < width) return 0;
    if (y.len < width or (y.len - width) / stride < height - 1) return 0;
    const x0 = @max(width / 4, 1);
    const x1 = @min(width - width / 4, width - 2);
    const y0 = @max(height / 4, 1);
    const y1 = @min(height - height / 4, height - 1);
    var sum: i64 = 0;
    var sq: i64 = 0;
    var n: u64 = 0;
    var row = y0;
    while (row < y1) : (row += 2) {
        const up = y[(row - 1) * stride ..];
        const mid = y[row * stride ..];
        const dn = y[(row + 1) * stride ..];
        var vs: Sum = @splat(0);
        var vq: Sum = @splat(0);
        var x = x0;
        while (x + 30 < x1) : (x += 32) {
            const lap = pick(mid[x - 1 ..][0..32], odd) * @as(V, @splat(4)) - pick(mid[x - 1 ..][0..32], even) -
                pick(mid[x + 1 ..][0..32], even) - pick(up[x..][0..32], even) - pick(dn[x..][0..32], even);
            vs += lap;
            const wide: Sum = lap;
            vq += wide * wide;
            n += 16;
        }
        sum += @reduce(.Add, vs);
        sq += @reduce(.Add, @as(@Vector(16, i64), vq));
        while (x < x1) : (x += 2) {
            const lap = lapAt(up, mid, dn, x);
            sum += lap;
            sq += lap * lap;
            n += 1;
        }
    }
    if (n == 0) return 0;
    const count: f64 = @floatFromInt(n);
    const mean = @as(f64, @floatFromInt(sum)) / count;
    return @floatCast(@max(@as(f64, @floatFromInt(sq)) / count - mean * mean, 0));
}
