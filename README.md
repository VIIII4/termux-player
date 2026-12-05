# Termux Player

在 Termux 里构建、在 Android 上运行的原生音乐播放服务。没有 gradle、没有依赖库——`aapt2 + javac + d8 + apksigner` 直出 APK。

通过 `android:sharedUserId="com.termux"` + Termux 公开测试密钥签名，服务与 Termux 共享 UID，**可以直接读取 Termux `$HOME` 下的音频文件**（如 `~/Music`）。

## 特性

- 前台服务 + MediaSession：通知栏/锁屏控制、专辑封面（内嵌图 → 同目录封面文件回退）
- `127.0.0.1:8430` 本地 HTTP 控制（`/state`、`/cmd`），无任何遥测，不出本机回环
- `m` CLI 控制器：状态、fzf 选歌、seek、音量、随机/循环、临时播放不落盘
- 播放列表持久化于 `~/.config/termux-player/playlist.json`（含播放进度），可 `m edit` 直接 vim 编辑
- 开机自启（BootReceiver）；targetSdk 28，允许后台拉起前台服务
- 支持格式由系统 MediaPlayer 决定（mp3/flac/ogg/opus/m4a/wav…）

## 构建（Termux 内）

依赖：`aapt2 openjdk-17 d8 apksigner zip`（运行 CLI 另需 `jq`、可选 `fzf`）

```bash
./build.sh          # 产出 player-signed.apk
```

`sdk/android.jar`（含 resources.arsc，target 28）已包含在仓库中，无需另配 SDK。

安装（root）：

```bash
su -c 'pm install -r player-signed.apk'
```

## m 用法速查

```
m                 状态(无曲库时自动扫描 ~/Music)
m pick            fzf 选歌         m ls       列出播放列表
m t / n / p       播放暂停/下一首/上一首
m seek +30|-30|90|50%
m vol 0.7         m sh on|off      m rp off|all|one
m sync            重扫 MUSIC_DIR 合并进播放列表(保留手动排序)
m play <文件|目录>  临时播放(不动播放列表)
m edit / m reload 编辑/重读 playlist.json
```

环境变量：`MUSIC_DIR`（默认 `~/Music`）、`EDITOR`（默认 vi）。

## ⚠️ 安全声明

- APK 使用 **Termux 社区公开测试密钥**（`testkey_untrusted.jks`，GitHub 上公开可下载）签名。任何人都能用相同密钥签出相同签名的 APK，**该签名不代表可信来源**——请勿将其视为发布签名分发。
- 因 `sharedUserId="com.termux"`，安装后本应用与 Termux 同 UID，可读 Termux 私有数据。**只安装自己构建的 APK**，来源不明的"Termux Player"请勿安装。
