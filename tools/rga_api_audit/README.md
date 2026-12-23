# RGA / AHardwareBuffer link-only audit
This code is an independent probe. It is not wired into Gradle or the player.
Do not run it on the box. Fetch the official airockchip/librga snapshot at
2b32edcb97b601b25683e2941d888c8515da6d55 and supply its local SDK tree.

From a Linux host with Android NDK r27d:
    bash link-check.sh /path/to/librga /path/to/ndk/toolchains/llvm/prebuilt/linux-x86_64 /tmp/rga-audit-out

The FD control links but does not run. Android platform header check and both
AHB links are expected failures on this public SDK. Manual C++ declarations
in the negative control are exactly the two official declarations and are
not definitions. aimage.cpp is a separate public libmediandk positive control:
    aarch64-linux-android26-clang++ -shared -fPIC -Wl,--no-undefined aimage.cpp -lmediandk -o aimage-control.so

No vendor binary is redistributed here. The device sample and its error
are existing V2.1 evidence. No ADB, ioctl, injection or hardware submission.

