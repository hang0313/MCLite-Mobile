package com.mclite.launcher;

/**
 * 注册所有接口模块。顺序有讲究：
 *   - 转换器的 /api/bedrock/save-converted 要在基岩版模块之前，
 *     否则会被基岩版模块当成未知路径返回。
 *   - 系统接口放最前，避免别的模块误吞 /api/status。
 */
public final class ApiBootstrap {

    private static boolean done;

    private ApiBootstrap() { }

    public static synchronized void init() {
        if (done) return;
        done = true;
        Api.register(new SystemApi());
        Api.register(new BackupApi());
        Api.register(new DoctorApi());
        Api.register(new RecipeApi());
        Api.register(new MobileApi());
        Api.register(new SelfCheckApi());
        Api.register(new AuthApi());
        Api.register(new MojangApi());
        Api.register(new LoaderApi());
        Api.register(new ConvertApi());
        Api.register(new ModpackApi());
        Api.register(new DevApi());
        Api.register(new SyncApi());
        Api.register(new FeedbackApi());
        Api.register(new ModsApi());
        Api.register(new BedrockApi());
        Api.register(new WanApi());
        Api.register(new LanApi());
        Api.register(new CrossplayApi());
        Api.register(new TerracottaApi());
    }
}
