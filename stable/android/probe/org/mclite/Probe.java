package org.mclite;

/** 在手机 JVM 里跑的自检程序：证明运行环境真的能用。 */
public final class Probe {

    private static void p(String k, String v) {
        System.out.println("  " + k + " = " + v);
    }

    public static void main(String[] args) {
        System.out.println("=== MCLite JVM 自检 ===");
        try {
            p("java.version", System.getProperty("java.version"));
            p("java.vendor", System.getProperty("java.vendor"));
            p("java.home", System.getProperty("java.home"));
            p("os.name", System.getProperty("os.name"));
            p("os.arch", System.getProperty("os.arch"));
            p("file.encoding", System.getProperty("file.encoding"));
            System.out.println("  处理器核心 = " + Runtime.getRuntime().availableProcessors());
            System.out.println("  最大堆 = " + (Runtime.getRuntime().maxMemory() / 1048576) + " MB");

            // 类加载 + 字符串 + 集合，验证核心库工作正常
            java.util.List<String> list = new java.util.ArrayList<String>();
            list.add("a");
            list.add("b");
            StringBuilder sb = new StringBuilder();
            for (String s : list) sb.append(s);
            System.out.println("  集合/字符串 = " + sb.toString().toUpperCase());

            // 文件 IO
            java.io.File tmp = java.io.File.createTempFile("mclite", ".txt");
            java.io.FileWriter w = new java.io.FileWriter(tmp);
            w.write("hello from jvm");
            w.close();
            System.out.println("  文件读写 = OK (" + tmp.length() + " 字节)");
            tmp.delete();

            // 网络栈
            java.net.InetAddress addr = java.net.InetAddress.getByName("localhost");
            System.out.println("  网络栈 = " + addr.getHostAddress());

            System.out.println("=== 自检通过：JVM 可用 ===");
        } catch (Throwable t) {
            System.out.println("=== 自检失败：" + t + " ===");
            t.printStackTrace(System.out);
        }
    }
}
