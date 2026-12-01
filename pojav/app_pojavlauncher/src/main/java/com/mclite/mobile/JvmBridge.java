package com.mclite.mobile;

/**
 * JNI 门面：加载 libmclitejvm.so，在进程内创建 HotSpot JVM。
 *
 * 注意：JVM 只能在进程里创建一次，创建后不可销毁重建（DestroyJavaVM 在 Android 上
 * 很容易卡死），所以运行环境是「一次启动」的模型：一个应用生命周期里只能跑一个
 * main，想再跑就杀掉应用重开。
 */
public final class JvmBridge {

    static {
        System.loadLibrary("mclitejvm");
    }

    private JvmBridge() { }

    /**
     * 启动 JVM 并执行 mainClass 的 main 方法。
     *
     * @param jreDir     JRE 根目录（含 lib/server/libjvm.so）
     * @param classPath  类路径（多个 jar 用 : 分隔）
     * @param mainClass  主类全名
     * @param opts       额外的 JVM 参数，如 -Xmx2G
     * @param args       传给 main 的命令行参数（可为 null）
     * @param workDir    进程工作目录，会成为 user.dir（可为 null，表示不改）
     * @param logFile    stdout/stderr 重定向目标；null 或空串表示不重定向
     * @return 0 成功；负数表示具体失败阶段
     */
    public static native int nativeStart(String jreDir, String classPath, String mainClass,
                                         String[] opts, String[] args, String workDir,
                                         String logFile);

    /** 只跑一个自检类（不带参数、不改工作目录）。 */
    public static int nativeStart(String jreDir, String classPath, String mainClass,
                                  String[] opts, String logFile) {
        return nativeStart(jreDir, classPath, mainClass, opts, null, null, logFile);
    }

    /** JVM 是否已经创建过。 */
    public static native boolean nativeVmAlive();
}
