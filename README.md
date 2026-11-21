# Spectral GI

双击相邻实例里的 [Play.cmd](../Spectral-1.21.1/Play.cmd)，即可用随附的 Java 21 进入单人世界 **Spectral Atrium**。出生观景台面向水池、透明玻璃和染色玻璃，左侧展厅用于观察墙面反光。游戏中按 **F8** 切换光追。要打开 Minecraft 主菜单、创建或选择其他世界，可以运行 `Play.cmd -Menu`。

这里包含 Minecraft 1.21.1、Fabric Loader 0.20.1、Windows x64 客户端模组和独立存档。随附启动器使用本地单人角色。使用个人账号时，可以在 Prism Launcher 的实例导入界面选择打包好的 ZIP。[Prism 格式实例包](../SpectralGI-Prism-1.21.1.zip) · [Prism 官方导入说明](https://prismlauncher.org/wiki/getting-started/command-line-interface/)

### 画质与性能

| 启动参数 | 内部分辨率上限 | 路径与太阳光子 | 分辨率调整 |
| --- | --- | --- | --- |
| 默认均衡档 | 窗口宽度的 80%，最高 1280 像素 | 5 段，320 × 320 个发射位置 | 按实测 GPU 时间调整，预算 15 ms |
| `-Preset Performance` | 65%，最高 960 像素 | 4 段，224 × 224 | 预算 11 ms |
| `-Preset Quality` | 100%，最高 1920 像素 | 7 段，448 × 448 | 固定内部分辨率 |

三个档位均启用 GI、焦散、三波段色散和 OptiX HDR 降噪。默认窗口为 1280 × 720。例如，`Play.cmd -Width 1920 -Height 1080` 会使用均衡档输出 1080p。默认启用动态分辨率，报告中的内部尺寸和输出尺寸分别列出。[实机截图、逐帧数据和光学测试](../verification/index.html)

在展示世界里输入 `/function spectral_atrium:water`、`glass`、`gallery`、`underwater` 或 `overview` 可以切换机位。每次都使用完整命令，例如 `/function spectral_atrium:gallery`。

### 渲染管线

Java 在原版地形区段重建完成时取得顶点、图集 UV、顶点色和材质。原生端为每个区段建立 OptiX 三角形加速结构，并在同一 CUDA 流上更新实例索引。近景使用光追，边缘渐变回原版地形。默认光追范围是玩家周围水平方向各 5 个区段，远距离光照和镜面内容受已载入几何限制。

玻璃与水使用菲涅耳反射、斯涅尔折射、全内反射和按光程计算的 Beer–Lambert 吸收。玻璃和水的折射率随三个代表波段变化。太阳光子经过折射或反射后，在第一个漫反射接收面沉积能量，正向光子与相机路径读取同一水面波纹。光子集中在相机前方约 36 × 36 方块的区域，边缘过渡到透射阴影。

漫反射路径追踪天空光和表面反弹，发光方块按面采样。分辨率调整使用 CUDA 计时，显示通过 CUDA/OpenGL 共享缓冲区进行。历史重投影检查深度与法线，再用首个漫反射表面的反照率引导 HDR 降噪。

当前追踪方块地形、常见玻璃、水和已识别的发光材质。生物、手持物、动态方块实体和粒子沿用原版绘制，在玻璃反射、折射及 GI 中缺少这些动态对象。水面扰动作用在光学法线上，水体轮廓沿用游戏网格。资源包的自定义光学材质需要补充材质映射。

### 源码与复现

| 文件 | 用途 |
| --- | --- |
| [SpectralClient.java](src/main/java/dev/spectralgi/SpectralClient.java) | 游戏入口、缓冲区提交与分辨率选择 |
| [host.cpp](native/host.cpp) | JNI、OptiX 管线与 BVH、降噪及 OpenGL 互操作 |
| [pathtrace.cu](native/pathtrace.cu) | 光子发射与接收、路径积分、重投影与输出 |
| [optics.cuh](native/optics.cuh) | 吸收、色散、介质界面与波纹法线 |
| [OpticsCheck.java](tools/OpticsCheck.java) | 使用发布版 GPU 内核验证能量、色散和全内反射 |

构建环境为 Windows x64、Python 3.10+、JDK 21+ 和 64 位 MinGW-w64。在此源码目录执行下列命令。构建脚本下载固定版本的 SDK 头文件和 NVIDIA CUDA 12.9 编译组件，发布 JAR 内已包含 DLL 和 PTX。正常游玩只依赖兼容的 NVIDIA 显卡驱动。[NVIDIA OptiX 头文件](https://github.com/NVIDIA/optix-dev/tree/v8.1.0) · [Fabric 1.21.1 映射](https://maven.fabricmc.net/docs/yarn-1.21.1+build.3/)

```powershell
python tools/build-device.py --sdk ../../work/sdk
./tools/build-native.ps1
python tools/build-java.py --cache ../../work/java --deploy
java -cp build/libs/spectralgi-1.0.0.jar tools/OpticsCheck.java
```

`build-native.ps1` 支持 `-Compiler`、`-Jdk`、`-OptixRoot` 和 `-CudaRoot`。重新生成测试场景的脚本在 [tools/instance](tools/instance)。在独立实例目录运行 `./Launch.ps1 -Suite -Frames 600` 可以在一次游戏会话中保存八组固定机位的截图与逐帧时间。每组文件保存在该实例的 `.minecraft/screenshots/spectral-qa` 中。
