const std = @import("std");

pub fn build(b: *std.Build) void {
    const ndk = b.option([]const u8, "ndk", "Android NDK path") orelse return;
    const android = b.step("android", "Build libparale.so into zig-out/android");
    const host = switch (b.graph.host.result.os.tag) {
        .windows => "windows-x86_64",
        .macos => "darwin-x86_64",
        else => "linux-x86_64",
    };
    const sysroot = b.pathJoin(&.{ ndk, "toolchains/llvm/prebuilt", host, "sysroot/usr" });
    for ([_][2][]const u8{ .{ "aarch64-linux-android", "arm64-v8a" }, .{ "x86_64-linux-android", "x86_64" } }) |pair| {
        const query = std.Target.Query.parse(.{ .arch_os_abi = b.fmt("{s}.33", .{pair[0]}) }) catch unreachable;
        const module = b.createModule(.{
            .root_source_file = b.path("native/src/jni.zig"),
            .target = b.resolveTargetQuery(query),
            .optimize = .ReleaseFast,
            .strip = true,
            .link_libc = true,
        });
        module.addLibraryPath(.{ .cwd_relative = b.fmt("{s}/lib/{s}/33", .{ sysroot, pair[0] }) });
        module.addCMacro("__ANDROID_MIN_SDK_VERSION__", "33");
        module.linkSystemLibrary("android", .{});
        module.linkSystemLibrary("log", .{});
        module.linkSystemLibrary("z", .{});
        const lib = b.addLibrary(.{ .linkage = .dynamic, .name = "parale", .root_module = module });
        if (query.cpu_arch == .x86_64) {
            lib.link_z_common_page_size = 16384;
            lib.link_z_max_page_size = 16384;
        }
        lib.setLibCFile(b.addWriteFiles().add("libc.txt", b.fmt(
            "include_dir={0s}/include\nsys_include_dir={0s}/include/{1s}\ncrt_dir={0s}/lib/{1s}/33\nmsvc_lib_dir=\nkernel32_lib_dir=\ngcc_dir=\n",
            .{ sysroot, pair[0] },
        )));
        android.dependOn(&b.addInstallArtifact(lib, .{ .dest_dir = .{ .override = .{ .custom = b.fmt("android/{s}", .{pair[1]}) } } }).step);
    }
}
