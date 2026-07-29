package com.motou.remote;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Environment;
import android.text.TextUtils;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * APK 上传安装器：把网页上传的 APK 落盘为 giec 工厂安装器约定的 BoardTest.apk，
 * 再触发系统特权服务 com.giec.installservice 以 system 身份执行 pm install -r 静默安装。
 * 这是本机（shell 无 INSTALL_PACKAGES、无 root、系统 PackageInstaller 已损坏）唯一可行的安装通道。
 */
class ApkInstaller {

    private static final String GIEC_PKG = "com.giec.installservice";
    private static final String GIEC_SVC = "com.giec.installservice.InstallService";
    private static final String GIEC_ACTION = "com.giec.installservice.media_mounted";

    private final Context ctx;

    ApkInstaller(Context ctx) {
        this.ctx = ctx.getApplicationContext();
    }

    /** 保存上传的 APK 并触发系统安装器；返回 JSON 字符串。 */
    String saveAndInstall(InputStream body, long len, String name) {
        File dir = new File(Environment.getExternalStorageDirectory(), "motou_upload");
        try {
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                return "{\"ok\":false,\"error\":\"mkdir failed: " + esc(dir.getPath()) + "\"}";
            }
            // giec 约定：固定文件名 BoardTest.apk + 同目录配置文件（缺失会导致安装流程中止）
            File apk = new File(dir, "BoardTest.apk");
            long written = copy(body, apk, len);
            writeEmpty(new File(dir, "giec_ott_test_info.txt"));

            Intent i = new Intent();
            i.setClassName(GIEC_PKG, GIEC_SVC);
            i.setAction(GIEC_ACTION);
            i.putExtra("MediaPath", "file://" + dir.getAbsolutePath());
            ctx.startService(i);

            // 自更新兼容：若上传的就是本应用，安装会 force-stop 本进程导致遥控服务中断。
            // 除依靠 MY_PACKAGE_REPLACED 广播外，再拼接一条延时启动命令作为兼保险；
            // 安装完成后自动拉起本应用，无需断电重启。其它应用不触发。
            if (isSelfApk(apk)) {
                try {
                    Runtime.getRuntime().exec(new String[]{"sh", "-c",
                            "sleep 12; am start --user 0 -n " + ctx.getPackageName()
                                    + "/.LauncherActivity"});
                } catch (Throwable ignore) {
                }
            }

            Log.i(RemoteService.TAG, "upload+install: " + name + " (" + written + "B) -> " + apk);
            return "{\"ok\":true,\"name\":\"" + esc(name) + "\",\"bytes\":" + written
                    + ",\"note\":\"已交给系统安装器，请留意电视屏幕\"}";
        } catch (Exception e) {
            Log.w(RemoteService.TAG, "install failed", e);
            return "{\"ok\":false,\"error\":\"" + esc(String.valueOf(e.getMessage())) + "\"}";
        }
    }

    /** 判断落盘的 APK 是否为本应用（自更新），用于装完后仅对自身自动拉起。 */
    private boolean isSelfApk(File apk) {
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo info = pm.getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            return info != null && ctx.getPackageName().equals(info.packageName);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 把输入流写入目标文件；len>=0 时精确读取该字节数，否则读到 EOF。返回实际写入字节数。 */
    private static long copy(InputStream in, File dst, long len) throws Exception {
        FileOutputStream fos = new FileOutputStream(dst);
        try {
            byte[] buf = new byte[16384];
            long total = 0;
            while (true) {
                int want = buf.length;
                if (len >= 0) {
                    long rem = len - total;
                    if (rem <= 0) break;
                    if (rem < want) want = (int) rem;
                }
                int n = in.read(buf, 0, want);
                if (n == -1) break;
                fos.write(buf, 0, n);
                total += n;
            }
            fos.flush();
            return total;
        } finally {
            try { fos.close(); } catch (Exception ignore) {}
        }
    }

    private static void writeEmpty(File f) throws Exception {
        FileOutputStream fos = new FileOutputStream(f);
        try { fos.flush(); } finally { try { fos.close(); } catch (Exception ignore) {} }
    }

    private static String esc(String s) {
        if (TextUtils.isEmpty(s)) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
