#!/bin/sh
# Start the Debian Linux adbd build as an unauthenticated root daemon on TCP 5555.
#
# The packaged adbd maps Android properties to environment variables prefixed
# with PROP_.  Use env(1) because POSIX shells do not accept dots in assignment
# names.  The AILABS_X1 firmware already ships and enables
# android-tools-adbd.service; that unit invokes this wrapper from
# /data/usr/bin/adbd and keeps the process alive with Restart=on-failure.

exec /usr/bin/env \
    PROP_ro.secure=0 \
    PROP_ro.adb.secure=0 \
    PROP_service.adb.tcp.port=5555 \
    LD_LIBRARY_PATH=/data/usr/lib:/lib:/lib64:/usr/lib:/usr/lib64 \
    /data/usr/libexec/ailabs-x1-adbd
