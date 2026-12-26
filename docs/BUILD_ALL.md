# 全版本构建指南

一条命令构建 **全部 MC 版本 × fabric/forge** 的发布 jar，不需要再找人手工拼 gradle 命令。

## 最常用

```bash
./gradlew buildAll
```

Windows 直接双击/执行 `build-all.bat` 即可（会自己 `cd` 到项目目录）：

```bat
build-all.bat
```

产物统一落在 `build/release/`：

```
Nanbin-<版本号>+<MC版本>+fabric+mtr4.jar
Nanbin-<版本号>+<MC版本>+forge+mtr4.jar
```

例如 `Nanbin-3.1.261220+1.20.1+fabric+mtr4.jar`。

## 全部聚合任务

| 命令 | 作用 |
| --- | --- |
| `./gradlew buildAll` | 构建全部 MC 版本 × fabric/forge |
| `./gradlew buildAllFabric` | 只构建全部 fabric 节点 |
| `./gradlew buildAllForge` | 只构建全部 forge 节点 |
| `./gradlew releaseList` | 列出 `build/release/` 里的发布 jar（名字 / 大小 / 时间） |
| `./gradlew cleanRelease` | 只删 `build/release/` 里的 `Nanbin-*.jar`，不动清单文件 |

这些任务定义在 `gradle/aggregate-build.gradle`，由 `gradle/root-project.gradle` 引入。

## 内存与并发

同时构建 14 个节点很吃内存。默认脚本用 `--max-workers=2`，机器内存小可以再降：

```bat
set NANBIN_MAX_WORKERS=1 && build-all.bat
```

Linux / macOS：

```bash
NANBIN_MAX_WORKERS=1 ./build-all.sh
```

Gradle 自身的堆大小在 `gradle.properties` 的 `org.gradle.jvmargs`（当前 `-Xmx5G`）。

## 版本号从哪来

`gradle.properties` → `version`，由 `setupFiles` 任务注入到每个节点的
`nanbin_version.properties` 和 `fabric.mod.json` / `mods.toml`，Java 侧不手写。
改版本号只改 `gradle.properties` 一处。

## 支持的 MC 版本从哪来

`gradle.properties` 的 `stonecutterVersions` 与 `libs/` 里的 MTR jar 合并去重，
在 `settings.gradle` 里算出 `gradle.ext.nanbinNodeVersions`，聚合任务直接读它。

所以：

- 新增一个 MC 版本 → 改 `gradle.properties` 的 `stonecutterVersions`，
  再跑 `./gradlew buildAll` 即可，**聚合任务不用改**。
- `libs/` 里的 MTR jar 在 `settings.gradle` 阶段自动从 Modrinth 下载，
  不用手工准备。

## 只构建某一个版本

单个节点还是老写法：

```bash
./gradlew :fabric:1.20.1:build :forge:1.20.1:build
```

## 与 CI 的关系

`.github/workflows/build.yml` 用 matrix 把每个 MC 版本拆成独立 job 并行构建，
产物同样收集自 `build/release/`。本地 `buildAll` 是一条龙串行/并行跑完所有版本，
两者产物路径一致。
