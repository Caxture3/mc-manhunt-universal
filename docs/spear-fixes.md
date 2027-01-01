# 长矛 Bug 修复

`fix-spear-bugs: true` 默认开启，位于 `/mhu config` 的「世界与规则」分组。它对全服生效，包括未开局时、倒计时和局外玩家。支持点击切换及扩展配置覆盖。无需安装客户端模组。

```text
/mhu config fix-spear-bugs false
/mhu config fix-spear-bugs true
```

## 修复范围

- [MC-310857](https://report.bugs.mojang.com/servicedesk/customer/portal/2/MC-310857) 移动目标漏判。玩家持长矛刺击或蓄力时保留实时命中，额外用最近 3 个游戏刻内首次移动前的碰撞箱补判。复用原版已按方块裁剪的射线、攻击距离、边距和目标过滤。已经命中的目标不会再次受击。历史记录只存于内存，每刻最多记录 16384 个变化实体。候选范围额外扩展 8 格，极高速移动超出范围或延迟很高时仍可能漏判。传送和载入时清除旧位置。
- [MC-310858](https://report.bugs.mojang.com/servicedesk/customer/portal/2/MC-310858) 未命中提前消耗接触冷却。目标仅进入范围、速度不足时不会进入冷却。原版攻击返回成功时才记录该目标，保留原有冷却时长及有效的击退和卸乘效果。
- [MC-310859](https://report.bugs.mojang.com/servicedesk/customer/portal/2/MC-310859) 击退附魔对玩家无效。Paper 26.3 在基础与附魔击退计算完成后统一同步速度，沿用原版抗性和 Paper 事件。1.21.11 原版已合并计算，保留该行为。

前两项的思路参考 [H2OLCCL/Spearfix](https://github.com/H2OLCCL/Spearfix)。本项目独立实现 Paper 适配，无需另装 Spearfix。

## 安装与排查

插件在首次开启时后台加载与对局恢复共用的内置 Java Agent。看到 `Spear fixes enabled` 后生效。关闭会立即停用修复并清除位置记录，已加载的 Agent 会随 JVM 退出。长矛修复不会开启对局快照。若两项功能均关闭且没有可恢复点，则无需自动加载。

若出现 `Spear fixes unavailable`，先确认 Paper 与插件的游戏版本一致。托管环境禁止动态加载时，请按[启动参数说明](recovery.md)使用当前 Paper 插件 JAR 作为 `-javaagent`，无需额外 JAR。若缺少匹配的底层方法，修复保持关闭，游戏沿用原版行为。

外部语言文件不会自动更新。如需自定义，请在 `lang/zh_cn.yml`、`lang/en_us.yml` 的 `config.name` 下分别添加 `fix-spear-bugs`，内置文本为「长矛 Bug 修复」和「Fix spear bugs」。
