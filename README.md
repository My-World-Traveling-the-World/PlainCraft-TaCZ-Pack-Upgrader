<div align="center">

# PlainCraft TACZ Pack Upgrader

**在游戏启动初始化阶段自动备份并迁移旧版 TaCZ 枪包至 Minecraft 1.21.1 格式**

![Minecraft 1.21.1](https://img.shields.io/badge/Minecraft-1.21.1-62B47A?style=flat-square)
![Loader Fabric](https://img.shields.io/badge/Loader-Fabric-DBD0B4?style=flat-square)
![Java 21+](https://img.shields.io/badge/Java-21%2B-ED8B00?style=flat-square)
![Version 0.1.0-local](https://img.shields.io/badge/Version-0.1.0--local-2F81F7?style=flat-square)
![Status 归档 / 未启用](https://img.shields.io/badge/%E7%8A%B6%E6%80%81-%E5%BD%92%E6%A1%A3%20%2F%20%E6%9C%AA%E5%90%AF%E7%94%A8-orange?style=flat-square)
![License 未声明](https://img.shields.io/badge/License-%E6%9C%AA%E5%A3%B0%E6%98%8E-lightgrey?style=flat-square)
[![GitHub Stars](https://img.shields.io/github/stars/My-World-Traveling-the-World/PlainCraft-TaCZ-Pack-Upgrader?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-TaCZ-Pack-Upgrader/stargazers)
[![GitHub Issues](https://img.shields.io/github/issues/My-World-Traveling-the-World/PlainCraft-TaCZ-Pack-Upgrader?style=flat-square)](https://github.com/My-World-Traveling-the-World/PlainCraft-TaCZ-Pack-Upgrader/issues)

</div>

---

> [!WARNING]
> **状态：⚠️ 归档 / 当前整合包未启用**
>
> 当前「云游四海」整合包已不再包含 TaCZ 枪械模组，本仓库作为历史枪包迁移工具模组归档保留。

## 简介

`PlainCraft TACZ Pack Upgrader` 是一个在 Fabric `main` 阶段执行的自动化枪包迁移与修复模组。启动时，[PlainCraftTaczPackUpgrader.java](src/main/java/local/plaincraft/taczupgrader/PlainCraftTaczPackUpgrader.java) 会调用 [PackUpgrader.java](src/main/java/local/plaincraft/taczupgrader/PackUpgrader.java) 扫描 `<gameDir>/tacz` 目录下的 `.zip` / `.jar` 枪包压缩包，按「先备份、后原子替换」的原则执行迁移与清理。

## 核心处理流程

```mermaid
flowchart TD
    A["ModInitializer 扫描 tacz/ 目录"] --> B["1. 清理缺失的自定义枪包配方原料"]
    B --> C["2. 检测含 gunpack.meta.json 且未标记的旧版枪包"]
    C --> D["移入 tacz+1.20.1/ 备份，输出 *+1.21.1.zip 并写入升级标记"]
    D --> E["3. 校验索引对应的展示配置、模型与贴图资源"]
    E --> F["隐藏缺失展示资源的条目并移除关联配方"]
    F --> G["4. 若存在 wemql_w_0.0.8+1.21.1.zip 则应用定制经济配方"]
```

1. **缺失自定义配方原料清理（`removeMissingCustomRecipeIngredients`）**
   - 索引全部枪包中 `data/*/index/(guns|attachments|ammo)/*.json` 声明的自定义 ID；
   - 检查 `tacz:gun_smith_table_crafting` 配方中的 `tacz:nbt` 材料（`AmmoId` / `AttachmentId` / `GunId`），移除指向不存在自定义 ID 的原料条目（原版物品与标签保留给运行时注册表解析），修改前备份至 `tacz-resource-repair-backups/`。
2. **1.20.1 -> 1.21.1 格式迁移（`upgrade`）**
   - 跳过已含 `.plaincraft-tacz-1.21.1-upgraded.json` 标记的文件；检测含 `gunpack.meta.json` 且仍存在 `forge:nbt`、`forge:partial_nbt`、`minecraft:set_nbt` 或旧式 `item`+`nbt` 结构的包；
   - 将原始枪包移至 `tacz+1.20.1/` 备份目录，输出新包（自动补全 `+1.21.1.zip` 后缀）并写入升级标记；
   - 执行目录与 JSON 转换：`/recipes/` -> `/recipe/`；战利品函数 `minecraft:set_nbt` -> `minecraft:set_components`（`minecraft:custom_data`）；枪械台原料 `forge:nbt`/`forge:partial_nbt` -> `tacz:nbt`；原版合成表剥离不支持的 NBT；`forge:` 标签迁移为 `c:`（含 `c:leather` -> `c:leathers`、`c:glass` -> `c:glass_blocks`、`c:gunpowder` -> `c:gunpowders` 等已知单复数映射）；物品堆叠 `item`+`nbt` -> `id`+`components`。
3. **残缺展示资源过滤（`sanitizeConvertedPacks`）**
   - 跨包汇总可用资源路径，校验枪械、配件、弹药与方块索引指向的 `display` JSON、`geo_models/*.json` 模型以及 `textures/*.png` 贴图/槽位图标是否齐全；
   - 对缺失资源导致无法正常显示或渲染异常的条目予以剔除，并移除引用这些无效 ID 的配方，修改前备份至 `tacz-resource-repair-backups/`。
4. **Wemql W 经济配方适配（`applyManualWemqlWPrices`）**
   - 仅当存在 `wemql_w_0.0.8+1.21.1.zip` 时生效，先备份至 `tacz-manual-economy-backups/`，随后为预设的 12 个枪械/配件配方写入基于 `wemql_w:hfb`（`tacz:ammo`）的兑换材料表。

## 模组信息与依赖

| 项目 | 值 |
| --- | --- |
| **Mod ID** | `plaincraft_tacz_pack_upgrader` |
| **构建产物基名** | `plaincraft-tacz-pack-upgrader-fabric` |
| **当前版本** | `0.1.0-local` |
| **运行环境** | `*`（双端通用） |
| **维护状态** | `⚠️ 归档 / 当前整合包未启用` |
| **强制依赖** | `fabricloader >= 0.16.10`、`minecraft = 1.21.1`、`java >= 21` |
| **元数据定义** | [fabric.mod.json](src/main/resources/fabric.mod.json) |

## 构建说明

本工程使用 **Gradle + Fabric Loom（Intermediary 映射）** 与 **JDK 21** 构建：

```powershell
.\gradlew build
```

构建产物输出至 `build/libs/plaincraft-tacz-pack-upgrader-fabric-0.1.0-local.jar`。

## 目录结构

```text
plaincraft-tacz-pack-upgrader/
├── .github/
│   ├── ISSUE_TEMPLATE/
│   │   ├── bug_report.md
│   │   └── feature_request.md
│   └── PULL_REQUEST_TEMPLATE.md
├── src/main/
│   ├── java/local/plaincraft/taczupgrader/
│   │   ├── PackUpgrader.java                  # 枪包迁移、资源修复与经济表覆写核心逻辑
│   │   └── PlainCraftTaczPackUpgrader.java    # ModInitializer 入口
│   └── resources/
│       └── fabric.mod.json
├── .gitignore
├── build.gradle
├── gradle.properties
└── settings.gradle
```

> 注：仓库源码树中残留两处空目录（`src/main/java/local/plaincraft/wingsdimensionrecovery/mixin` 与 `src/main/java/local/plaincraftwingstaczpunchy/mixin`），不包含任何 Java 文件。

## 许可证

本仓库源码与构建配置中未包含 `LICENSE` 文件，[fabric.mod.json](src/main/resources/fabric.mod.json) 亦未声明 `license` 字段（**未声明**），仅限 PlainCraft /「云游四海」整合包归档参考。
---

## 🧩 云游四海生态

本项目属于 **[云游四海（PlainCraft）](https://github.com/My-World-Traveling-the-World)** Minecraft 1.21.1 Fabric 开源模组生态：

- 🌏 **[云游四海组织主页](https://github.com/My-World-Traveling-the-World)** — 全生态 44 个公开模组/组件索引与世界生成架构总览
- 🔌 **[PlainCraft-Worldgen-API](https://github.com/My-World-Traveling-the-World/PlainCraft-Worldgen-API)** — 公共世界生成与负载协同前置契约（`roadweaver_api`）
- 🌊 **[Streams-Reflowing](https://github.com/My-World-Traveling-the-World/Streams-Reflowing)** → 🏯 **[PlainCraft-Great-Wall](https://github.com/My-World-Traveling-the-World/PlainCraft-Great-Wall)** → 🛤️ **[Roadweaver-Remastered](https://github.com/My-World-Traveling-the-World/Roadweaver-Remastered)** — 主世界严格串行生成核心三部曲
