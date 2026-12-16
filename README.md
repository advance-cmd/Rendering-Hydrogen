# <img src="src/main/resources/META-INF/pluginIcon.svg" width="36" alt=""> Rendering - Hydrogen

**Rider / CLion 的 HLSL 与 Unreal Engine Shader 辅助插件** · [advance-cmd](https://github.com/advance-cmd) · [MIT](LICENSE)

在 `.ush` 里写一个函数调用，即使声明来自上层 `.usf` 先前包含的生成文件，也能查找函数、查看参数、跳到源码。支持独立 HLSL、Unity 光线追踪着色器和 UE 项目。

[安装与升级](#安装与升级) · [UE 示例](#ue-示例) · [入口与宏](#入口与宏) · [HLSL & Unity reference](docs/HLSL.md) · [构建与测试](#构建与测试)

## 安装与升级

1. 使用 [Releases](https://github.com/advance-cmd/Rendering-Hydrogen/releases) 中的插件 ZIP，若没有对应版本，可按下文在本机构建。GitHub 的 **Source code** 压缩包不能直接安装。
2. 在 Rider 打开 **Settings → Plugins → ⚙ → Install Plugin from Disk…**，选择 `Rendering - Hydrogen-1.12.4.zip`，按提示重启。
3. 在 **Installed** 搜索 **Rendering - Hydrogen**，确认版本为 `1.12.4`、开发者为 **advance-cmd**。

本分支保留 `com.hlsl.dx12.support`，可从 **HLSL Language Support (DX12) 1.11.9** 直接升级。旧目录名可能是 `CLionHlslPlugin`。请使用 IDE 的升级流程，不要将两个版本并排解压进插件目录。若单独安装了上游插件 `com.hlsl.plugin`，请先禁用其中一个，避免重复注册 HLSL 语言。

| 文件 | 使用方式 |
| --- | --- |
| `.usf`、`.ush` | 保留 Rider 的 USF、USH、HLSL Header 等原有关联。在 C++、纯文本或本插件的 HLSL 语言通道补充候选，保留原生提供器。 |
| `.hlsl`、`.hlsli`、`.urtshader` | 使用本插件的 HLSL 高亮、补全、参数提示、导航和可选 DXC 检查。若关联冲突，可按编辑器提示选择 **Open … with Rendering - Hydrogen**。 |

插件描述符兼容范围为 JetBrains 平台 `241` 至 `261.*`，编译基线为 IntelliJ Community 2024.1。UE 测试以 Rider 2025.3 的 C++ 前端和 UE 5.7.4 为主。不同版本的原生补全与快捷键行为可能不同。

## UE 示例

打开 `Engine/Shaders/Private/ShadingModelsMaterial.ush`。首次使用需等待后台扫描，可右键选择 **Rendering - Hydrogen: Shader Context** 查看状态。

| 在编辑器中操作 | 可检查的结果 |
| --- | --- |
| 输入 `GetMaterial`，或按 `Ctrl+J` / `Ctrl+Space` | 候选包含 `GetMaterialSubsurfaceDataRaw` 和 `GetMaterialCustomData0`，显示参数和返回类型 |
| 输入左括号或在参数中按 `Ctrl+P` | 查看 `FPixelMaterialInputs PixelMaterialInputs`，当前参数高亮 |
| 在函数名上按 `Ctrl+B` 或 `Ctrl+Click` | 未提供实际生成代码时跳到 `MaterialTemplate.ush`，候选注明 `template fallback` |
| 在 `FGBufferData` 变量后输入 `.` | 可选 `CustomData` 等字段，能跳到结构体声明内的对应字段 |
| 在 `#if MATERIAL_SHADINGMODEL_SUBSURFACE` 的宏名上跳转 | 对照 `Definitions.usf` 中的默认定义和 `HLSLMaterialTranslator.cpp` 中的 `SetDefine` 候选 |

Rider 的 Visual Studio 键位可用 `Ctrl+J` 调出补全。中文输入法可能占用 `Ctrl+Space`。如果 Rider 拦截某个快捷键，可将光标放在符号或实参上，从 **Tools** 或右键菜单打开 **Rendering - Hydrogen: Shader Context** 直接查看签名和跳转目标。

没有 UE 源码也可以试 [独立样例](examples/ue/Engine/Shaders/Private/Layer.ush)。在 `Layer.ush` 里补全 `SampleLayer`、查看 `input.`，再从 `USE_LAYER_TINT` 跳到两处来源。样例只用于编辑器验证，无需编译。

### 独立头文件里的全局常量

在尚未接进入口的 `.ush` 中输入 `P` 或 `PI`。自动补全和 `Ctrl+Space` 都能从着色器索引发现 `PI`，显示声明、`MaterialFloat` 类型及 `/Engine/Private/Common.ush` 来源。`visibility unconfirmed` 表示当前包含链尚未证明这个常量可用。接受候选只插入符号名，跳转可查看原声明。

若真实入口在包含这个 helper 前已经直接或间接包含 `Common.ush`，补全会使用该入口的可见声明。索引支持 `const static`、`static const` 及自定义类型名。局部常量、结构体字段和 C++ 同名常量不会作为跨文件全局常量推荐。若 Rider 为已知着色器常量推荐同名 C++ 头，插件会根据弹窗中的符号名尝试收起提示。首次索引期间可能短暂显示，索引就绪后会再检查。原生分析的波浪线和手动打开的快速修复列表仍由 Rider 管理，无需为了补全给着色器添加 C++ 头文件。

## 入口与宏

例如，桌面 Base Pass 的可见性由以下顺序决定。

```text
BasePassPixelShader.usf
  ├─ /Engine/Generated/Material.ush  → 生成代码或 MaterialTemplate.ush
  ├─ DeferredShadingCommon.ush       → FGBufferData
  └─ ShadingModelsMaterial.ush       → 当前编辑位置
```

插件在后台读取着色器包含关系和 C++ 着色器注册点。沿入口到当前文件的路径，只导入每个父文件在对应 include 之前的声明。没有注册信息时，使用包含图推断的顶层 `.usf`。多个入口的候选默认合并，**Shader Context → Pin entry** 可固定入口，**Pin capture** 可选择一次编译记录。选择会保存在当前项目的本地工作区。

| 标签 | 含义 |
| --- | --- |
| `HLSL default` | `#ifndef` 下的默认定义，编译器可能已传入其他值 |
| `SetDefine candidate` | C++ 可能设置的值或表达式，插件不执行 C++ |
| `capture candidate` | 与入口匹配的 ShaderDebugInfo 转储，可能属于其他材质或排列 |
| `selected capture` | 所选转储里实际记录的值或代码，仅代表这一次编译 |
| `template fallback` | UE 材质模板中可定位的声明，无法据此还原具体材质图 |

因此同一宏同时出现默认值 `0` 和候选值 `1` 是正常的。打开着色器建立索引后，还能从 C++ 的 `SetDefine` 宏名字符串反查可见的 HLSL 默认定义。插件也可识别遵循相同模式的自定义着色模型，无需为补全向引擎注入代码。

### 设置与排查

**Settings → Tools → Rendering - Hydrogen / Unreal Engine** 的各项均可留空。

- **Engine / Project** 从打开的引擎文件、项目目录和 UBT 生成的 `Intermediate/ProjectFiles/UE5.vcxproj` 尝试定位。源码引擎与游戏分盘时，可手工选择含 `Engine` 的目录和含 `.uproject` 的目录。
- **Shader entry** 可填文件名或完整虚拟路径。**Platform** 例如 `PCD3D_SM6`，用于筛选 `Intermediate/ShaderAutogen` 和项目的调试转储。
- **Generated Material.ush** 可指定已导出的生成头。**ShaderDebugInfo .usf capture** 可指定 `Saved/ShaderDebugInfo` 中与入口同名的 UE 转储。读取带 `DumpShaderDefinesAsCommentedCode` 标记的宏和 `#line` 指向生成材质的片段。未记录的符号仍可回退到模板。
- **Virtual directories** 每行一个映射，例如 `/Plugin/Example=D:/Example/Shaders`。默认处理相对路径、`/Engine`、`/Project` 和当前着色器所属插件的常规目录。自定义虚拟前缀需显式映射。
- 文件改动及未保存的编辑会触发延迟刷新。如果外部工具重新生成了文件而 IDE 尚未识别，使用 **Shader Context → Rebuild shader index**。

分析器不运行完整 UE 预处理器，不会计算任意条件表达式、展开所有宏或模拟 ShaderCompileWorker。条件分支、重载和不同入口可能同时给出候选。C++ 扫描集中在项目源码和引擎的 Materials、Renderer、RenderCore 相关目录。默认最多合并 32 个入口，自动读取最多 64 份转储，单文件上限 4 MiB。缺少实物的其他虚拟头可能无法解析。对 `.usf` 和 `.ush` 不运行独立 DXC 诊断。

## 构建与测试

Windows 上需要 JDK 17 或 21。仓库包含 Gradle Wrapper，首次构建需下载平台依赖。

```powershell
.\gradlew.bat test buildPlugin
```

安装包位于 `build/distributions/`。默认测试使用独立样例。要额外验证本机 UE 和 Rider，可在 PowerShell 中替换下面的示例路径。

```powershell
$env:HYDROGEN_UE_ROOT = 'D:\UE'
$env:HYDROGEN_UE_PROJECT = 'D:\Projects\ExampleGame'
$env:HYDROGEN_RIDER_HOME = 'D:\JetBrains\Rider'
.\gradlew.bat test --tests 'com.hlsl.unreal.*'
```

可选测试在 IntelliJ 平台测试环境中加载 Rider 2025.3 自带的 JBR、文件类型、C++ 词法器和解析器，用只读查看器检查本机 UE 源码。此测试不启动完整的 Rider 后端。可用 `HYDROGEN_TEST_MACRO` 额外检查 helper 中某个自定义着色模型宏的默认值与 C++ 设置点。另可设置 `HYDROGEN_TEST_HEADER` 指向使用 `(PI` 表达式的本地测试头文件，检查两种补全触发方式。独立 HLSL 和 Unity 的额外私有样例可通过 `HLSL_TEST_SOURCE_DIR` 与 `HLSL_UNITY_PROJECT` 提供。不需要将这些文件提交到仓库。

## 许可与致谢

由 [advance-cmd](https://github.com/advance-cmd) 维护。基于 [efimco/CLion-Rider-HLSL-Plugin](https://github.com/efimco/CLion-Rider-HLSL-Plugin)，保留 DOCC 的原始版权声明和 [MIT 许可证](LICENSE)。本仓库不分发 Unreal Engine 源码、材质或本地编译转储。
