# =====================================================================
# 🏷️ 核心改动文件 8：SSH 远程唤醒 - 终极多设备全平台强行放行混淆白名单
# =====================================================================

# 1. 强行保留 JSch 内部的所有类、反射方法和多平台连接通信加密算法
-keep class com.jcraft.jsch.** { *; }
-keep class com.github.mwiede.jsch.** { *; }

# 2. 强行保留硬件和多资产平台加密凭证库底层依赖
-keep class org.bouncycastle.** { *; }

# 3. 强制命令 R8 编译器在任何打包阶段都必须忽略跨平台缺失类，防止编译报错
-dontwarn com.sun.jna.**
-dontwarn javax.naming.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.ietf.jgss.**

# 4. 完美拦截并忽略后量子算法组件在各种 Linux 环境下的缺失警告
-dontwarn org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
-dontwarn org.bouncycastle.crypto.kems.MLKEMExtractor
-dontwarn org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
-dontwarn org.bouncycastle.crypto.params.MLKEMParameters
-dontwarn org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
-dontwarn org.bouncycastle.crypto.params.MLKEMPublicKeyParameters

# 5. 保留我们自定义的多资产数据模型类，防止 DataStore 反序列化失败
-keep class ltd.aibit.candywake.model.** { *; }
