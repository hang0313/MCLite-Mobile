/*
 * libmclitejvm.so —— 在 Android 进程里拉起一个真正的 HotSpot JVM。
 *
 * 做法和桌面版 java 启动器不同：不能 exec（Android 10+ 禁止从可写目录执行文件），
 * 所以这里 dlopen JRE 里的 libjvm.so，取它的 JNI_CreateJavaVM 直接创建 VM。
 *
 * 调用链：
 *   Java: JvmBridge.nativeStart(jreDir, classPath, mainClass, opts[], args[], workDir, logFile)
 *     -> 预加载 jre/lib 下所有 .so（保证 libjvm 的依赖都能解析）
 *     -> dlopen(<jre>/lib/server/libjvm.so)
 *     -> JNI_CreateJavaVM
 *     -> 反射调用 mainClass.main(String[])
 */
#include <jni.h>
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#include <errno.h>

#define TAG "McliteJvm"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

typedef jint (*CreateJavaVM_t)(JavaVM **pvm, void **penv, void *args);

static JavaVM *g_vm = NULL;

/* 把目录下所有 .so 以 RTLD_GLOBAL 预加载，返回成功数量。 */
static int preload_libs(const char *dir) {
    DIR *d = opendir(dir);
    if (!d) return 0;
    struct dirent *e;
    int ok = 0, total = 0;
    while ((e = readdir(d)) != NULL) {
        size_t len = strlen(e->d_name);
        if (len < 4 || strcmp(e->d_name + len - 3, ".so") != 0) continue;
        char path[4096];
        snprintf(path, sizeof(path), "%s/%s", dir, e->d_name);
        total++;
        if (dlopen(path, RTLD_NOW | RTLD_GLOBAL) != NULL) ok++;
        else LOGI("预加载失败 %s: %s", path, dlerror());
    }
    closedir(d);
    LOGI("预加载 %s: %d/%d", dir, ok, total);
    return ok;
}

static int is_dir(const char *p) {
    struct stat st;
    return stat(p, &st) == 0 && S_ISDIR(st.st_mode);
}

static int is_file(const char *p) {
    struct stat st;
    return stat(p, &st) == 0 && S_ISREG(st.st_mode);
}

/* 在常见布局里找 libjvm.so。 */
static int find_libjvm(const char *jre, char *out, size_t cap) {
    const char *cands[] = {
            "lib/server/libjvm.so",
            "lib/arm64/server/libjvm.so",
            "lib/aarch64/server/libjvm.so",
            "lib/client/libjvm.so",
            "jre/lib/server/libjvm.so",
            "server/libjvm.so",
            NULL,
    };
    for (int i = 0; cands[i]; i++) {
        snprintf(out, cap, "%s/%s", jre, cands[i]);
        if (is_file(out)) return 1;
    }
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_mclite_mobile_JvmBridge_nativeStart(
        JNIEnv *env, jclass clazz,
        jstring jJre, jstring jClassPath, jstring jMainClass,
        jobjectArray jOpts, jobjectArray jArgs, jstring jWorkDir, jstring jLogFile) {

    const char *jre = (*env)->GetStringUTFChars(env, jJre, NULL);
    const char *cp = (*env)->GetStringUTFChars(env, jClassPath, NULL);
    const char *mainCls = (*env)->GetStringUTFChars(env, jMainClass, NULL);

    /* 工作目录必须在建 VM 之前切：JVM 会拿 getcwd() 当 user.dir，
       服务端这类程序会把 world / 配置文件写在「当前目录」下 */
    if (jWorkDir != NULL) {
        const char *wd = (*env)->GetStringUTFChars(env, jWorkDir, NULL);
        if (wd != NULL && wd[0] != 0) {
            if (chdir(wd) == 0) LOGI("工作目录切到 %s", wd);
            else LOGE("切工作目录失败 %s: %s", wd, strerror(errno));
        }
    }

    /* 把进程的 stdout/stderr 重定向到文件，JVM 和游戏的所有输出都能捞出来 */
    if (jLogFile != NULL) {
        const char *logPath = (*env)->GetStringUTFChars(env, jLogFile, NULL);
        if (logPath != NULL && logPath[0] != 0) {
            FILE *f = freopen(logPath, "w", stdout);
            if (f) freopen(logPath, "a", stderr);
            LOGI("日志重定向到 %s", logPath);
        }
    }

    LOGI("jre=%s", jre);
    LOGI("classpath=%s", cp);
    LOGI("main=%s", mainCls);

    if (!is_dir(jre)) {
        LOGE("JRE 目录不存在: %s", jre);
        return -1;
    }

    char libjvm[4096];
    if (!find_libjvm(jre, libjvm, sizeof(libjvm))) {
        LOGE("找不到 libjvm.so（JRE 结构不对？）");
        return -2;
    }
    LOGI("libjvm=%s", libjvm);

    /* 依赖顺序不可控，干脆全量预加载：lib、lib/server、lib/arm64 */
    char buf[4096];
    snprintf(buf, sizeof(buf), "%s/lib", jre);
    preload_libs(buf);
    snprintf(buf, sizeof(buf), "%s/lib/server", jre);
    preload_libs(buf);
    snprintf(buf, sizeof(buf), "%s/lib/arm64", jre);
    preload_libs(buf);
    snprintf(buf, sizeof(buf), "%s/lib/arm64/server", jre);
    preload_libs(buf);

    void *handle = dlopen(libjvm, RTLD_NOW | RTLD_GLOBAL);
    if (!handle) {
        LOGE("dlopen libjvm 失败: %s", dlerror());
        return -3;
    }

    CreateJavaVM_t create = (CreateJavaVM_t) dlsym(handle, "JNI_CreateJavaVM");
    if (!create) {
        LOGE("取不到 JNI_CreateJavaVM: %s", dlerror());
        return -4;
    }

    /* 组装 JVM 参数 */
    int optCount = (*env)->GetArrayLength(env, jOpts);
    int extra = 8;
    JavaVMOption *opts = (JavaVMOption *) calloc(optCount + extra, sizeof(JavaVMOption));
    int n = 0;

    char line[8192];
    snprintf(line, sizeof(line), "-Djava.home=%s", jre);
    opts[n++].optionString = strdup(line);
    snprintf(line, sizeof(line), "-Djava.class.path=%s", cp);
    opts[n++].optionString = strdup(line);
    snprintf(line, sizeof(line), "-Djava.library.path=%s/lib", jre);
    opts[n++].optionString = strdup(line);
    snprintf(line, sizeof(line), "-Djava.io.tmpdir=%s", jre);
    opts[n++].optionString = strdup(line);
    opts[n++].optionString = strdup("-Dfile.encoding=UTF-8");
    opts[n++].optionString = strdup("-Duser.language=zh");
    opts[n++].optionString = strdup("-Duser.country=CN");
    opts[n++].optionString = strdup("-Xmx1G");

    for (int i = 0; i < optCount && n < optCount + extra; i++) {
        jstring o = (jstring) (*env)->GetObjectArrayElement(env, jOpts, i);
        const char *os = (*env)->GetStringUTFChars(env, o, NULL);
        opts[n++].optionString = strdup(os);
        (*env)->ReleaseStringUTFChars(env, o, os);
    }

    JavaVMInitArgs args;
    args.version = JNI_VERSION_1_6;
    args.nOptions = n;
    args.options = opts;
    args.ignoreUnrecognized = JNI_TRUE;

    for (int i = 0; i < n; i++) LOGI("opt[%d] %s", i, opts[i].optionString);

    JNIEnv *jenv = NULL;
    jint rc = create(&g_vm, (void **) &jenv, &args);
    if (rc != JNI_OK) {
        LOGE("JNI_CreateJavaVM 失败 rc=%d", rc);
        return -5;
    }
    LOGI("JVM 已创建");

    /* 回调 main() */
    jclass cls = (*jenv)->FindClass(jenv, mainCls);
    if (!cls) {
        (*jenv)->ExceptionDescribe(jenv);
        (*jenv)->ExceptionClear(jenv);
        LOGE("找不到类 %s", mainCls);
        return -6;
    }
    jmethodID mid = (*jenv)->GetStaticMethodID(jenv, cls, "main", "([Ljava/lang/String;)V");
    if (!mid) {
        (*jenv)->ExceptionDescribe(jenv);
        (*jenv)->ExceptionClear(jenv);
        LOGE("找不到 main 方法");
        return -7;
    }
    jclass strCls = (*jenv)->FindClass(jenv, "java/lang/String");
    int argc = jArgs == NULL ? 0 : (*env)->GetArrayLength(env, jArgs);
    jobjectArray jarr = (*jenv)->NewObjectArray(jenv, argc, strCls, NULL);
    for (int i = 0; i < argc; i++) {
        jstring a = (jstring) (*env)->GetObjectArrayElement(env, jArgs, i);
        (*jenv)->SetObjectArrayElement(jenv, jarr, i, a);
        LOGI("arg[%d] %s", i, (*env)->GetStringUTFChars(env, a, NULL));
    }
    (*jenv)->CallStaticVoidMethod(jenv, cls, mid, jarr);
    if ((*jenv)->ExceptionCheck(jenv)) {
        (*jenv)->ExceptionDescribe(jenv);
        (*jenv)->ExceptionClear(jenv);
        LOGE("main 抛异常");
        return -8;
    }

    LOGI("main 执行完毕");
    return 0;
}

/** 给界面用：JVM 是否已经起来过。 */
JNIEXPORT jboolean JNICALL
Java_com_mclite_mobile_JvmBridge_nativeVmAlive(JNIEnv *env, jclass clazz) {
    return g_vm != NULL ? JNI_TRUE : JNI_FALSE;
}
