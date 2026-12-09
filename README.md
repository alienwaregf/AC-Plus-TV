<div align="center">

<img src="app/src/main/res/mipmap-xxxhdpi/ic_launcher.png" width="96" alt="AC+ TV Launcher 图标">

# AC+ TV Launcher

**Aerial + CleanYourTV，二合一，一次装好。**

打开电视，先看到想看的；系统臃肿，电视上自己就能瘦。<br>
无广告、无推荐流，带资深影迷预告片轮播、Top Shelf 订阅卡片、和风天气与内置系统瘦身。

[四大原创](#四大原创) · [对比](#对比) · [安装](#安装) · [致谢](#致谢)

<a href="https://github.com/alienwaregf/AC-Plus-TV/releases/latest"><img alt="下载 APK" src="https://img.shields.io/badge/%E4%B8%8B%E8%BD%BD%20APK-34a853?style=for-the-badge&logo=android&logoColor=white"></a>
<a href="#安装"><img alt="安装" src="https://img.shields.io/badge/%E5%AE%89%E8%A3%85-d97757?style=for-the-badge&logo=gnubash&logoColor=white"></a>

<a href="https://github.com/alienwaregf/AC-Plus-TV/releases/latest"><img alt="版本" src="https://img.shields.io/github/v/release/alienwaregf/AC-Plus-TV?style=flat-square&label=%E7%89%88%E6%9C%AC&color=2997ff"></a>
<img alt="包名 com.acplus.tv" src="https://img.shields.io/badge/%E5%8C%85%E5%90%8D-com.acplus.tv-555555?style=flat-square">
<img alt="Android TV 5.0+" src="https://img.shields.io/badge/Android%20TV-5.0%2B-3ddc84?style=flat-square&logo=android&logoColor=white">
<a href="#致谢"><img alt="鸣谢 Aerial·CleanYourTV" src="https://img.shields.io/badge/%E9%B8%A3%E8%B0%A2-Aerial%C2%B7CleanYourTV-555555?style=flat-square"></a>

![AC+ TV Launcher 主屏幕实拍：YouTube Top Shelf 大卡片](screenshot/TopShelf_YouTube_115XR90M2.png)

*打开电视就是这样：YouTube 订阅卡片在上，玻璃底板在下*

</div>

---

## 为什么叫 AC+

- **A** = **[Aerial](https://github.com/pengchujin/aerial-tv)**：干净的 Apple TV 风格 Android TV 桌面底子
- **C** = **[CleanYourTV](https://github.com/Gathin23/cleanyourtv)**：按电视型号匹配的内置系统瘦身能力
- **+** = **两者都没有的独占功能**：资深影迷预告片自动轮播、Top Shelf 订阅大卡片、和风天气页、电视端免电脑一键瘦身等原创体验

---

## 四大原创

下面四样，Aerial 和 CleanYourTV 原版都没有，是这个版本自己做的。

### 1. 🎬 资深影迷：热门影视轮播，预告片自动播

TMDB 今日趋势，电影和电视剧共 20 部，8 秒换一张。先出剧照，随后原地自动播预告片，不用点、不用等。

- **轮播**：剧照只取无文字、1080p 以上的，4K 优先，同档随机；片单缓存 30 分钟，:00 / :30 刷新
- **自动播**：切到资深影迷壁纸，大图先出剧照，随后原地自动播预告片（有声，不跳 App）；播的时候不切，播完切下一部；焦点移到第一排 App 只静音，回来续播
- **按 OK**：桌面上按 OK 跳 YouTube App 播当前这部，没预告片、没装 YouTube 都不弹字；屏保上按 OK 提示照旧；屏保里只轮剧照，不播视频
- **挑片**：音频按原始语言 → 中文 → 英文，字幕按简体中文 → 繁体中文 → 英文 → 日文；每档先找官方 Trailer，再找普通 Trailer、Teaser，同档随机
- **评分**：TMDB 分、IMDb 分（OMDb）、烂番茄影评人分 / 观众分（Trakt），播出平台也一起显示
- **屏保也是它**：全屏轮播剧照 + 简介，左右可切

| ![资深影迷壁纸实拍](screenshot/%E8%B5%84%E6%B7%B1%E5%BD%B1%E8%BF%B7%E5%A3%81%E7%BA%B8_115XR90M2.png) | ![资深影迷屏保实拍](screenshot/%E8%B5%84%E6%B7%B1%E5%BD%B1%E8%BF%B7%E5%B1%8F%E4%BF%9D_115XR90M2.png) |
| :---: | :---: |
| 桌面：带 Dock 与状态胶囊 | 屏保：全屏轮播 |

> 资深影迷要填 TMDB Key，手机页填一次，存在每台电视自己的设置里。没 Key 拉不到片单和预告片。

### 2. 🍎 Top Shelf：内容卡片高度自定义

把壁纸切到 Top Shelf，桌面第一排上方就是大卡片行。卡片内容按优先级来：

**App 自带的功能卡片 > 自己填的图片链接 > App 自己的海报图**

四个订阅源直接在桌面上刷卡片，不用先进 App 里翻：

- **YouTube 订阅**：手机页加频道，最多 30 个频道、30 张卡，汇成一池按时间排，每频道至少保一条最新；也支持关键词模式，每个关键词至少保三条；Shorts 是 9:16 竖卡，同作者同标题的 Shorts 和长视频只留长视频
- **哔哩热门**：哔哩热门榜，每 10 分钟刷一次
- **虎牙直播**：只上真正在播的房间，按当前人气取前 30，卡片标题前加主播名；按确认直达直播间
- **AfuseKtV**：没聚焦是 2:3 海报，聚焦变宽成 16:9 剧照；海报和剧照都从 TMDB 按片名精确匹配，同名分不清就改静态 16:9 卡

| ![YouTube Top Shelf 实拍](screenshot/TopShelf_YouTube_115XR90M2.png) | ![哔哩 Top Shelf 实拍](screenshot/TopShelf_%E4%BA%91%E8%A7%86%E5%90%AC%E5%B0%8F%E7%94%B5%E8%A7%86_115XR90M2.png) |
| :---: | :---: |
| YouTube 订阅 | 哔哩热门 |
| ![虎牙 Top Shelf 实拍](screenshot/TopShelf_%E4%BA%91%E8%A7%86%E5%90%AC%E8%99%8E%E7%94%B5%E7%AB%9E_115XR90M2.png) | ![AfuseKtV Top Shelf 实拍](screenshot/TopShelf_AfuseKtV_115XR90M2.png) |
| 虎牙直播 | AfuseKtV |

自定义不只在卡片来源：

- **第一排 App 背景**：聚焦时显示你指定的背景图（像 Apple TV 那样），图片地址自己填，不打包进 APK
- **App 图标**：一个 App 多个精选图，点哪个换哪个，也能从图标库选、自己上传
- **天气 tile**：自带图能换成自己的图
- **订阅**：手机页加，手机和电视连同一 Wi-Fi，浏览器打开 `http://<电视 IP>:8799` 就行，不用在电视上打字
- **没装就不拉**：哔哩、虎牙没装 App 就不拉数据，不白跑请求

> 哔哩的卡片目前按确认只能打开 App，因为哔哩不提供直跳链接；YouTube、虎牙按确认直达内容。

### 3. 🌦️ 和风天气：内置天气页

数据源接和风（QWeather），Key 和 Host 在手机页填；也留着默认源可选。桌面右上角胶囊常驻时间 + 天气，信号源聚焦预览时胶囊也显示。

点天气 tile 进全屏天气页（暗色）：

- 城市、状况、大温度，体感、穿衣、洗车、空气质量都在左上
- 七天预报：风向按和风官方 16 方位显示中文，带风速，温度最低在前，用 `~` 连
- 整点预报、日出 / 日落、天气预警药丸（按级别着色，没预警不显示）
- 更多数据：湿度、气压、能见度、紫外线、月相等 9 格；生活指数用和风官方文字，整段显示
- 只留一个城市；和首页天气同一份缓存、同一刷新节奏（10 分钟），打开直接显示缓存，不用每次现拉

![天气 Shelf 实拍：七天预报、空气质量条、日出日落、预警药丸](screenshot/%E5%A4%A9%E6%B0%94_115XR90M2.png)

<p align="center"><em>Top Shelf 模式下的天气 Shelf：七天预报在上，空气质量条在下，Dock 留在下面、内容避开它</em></p>

### 4. 🧹 系统瘦身：电视上直接做

不用电脑、不用敲命令，电视上打开瘦身页，拿遥控器就能做完：

- **清单按电视型号联网现拉**：显示匹配度，建议停用和自选分两列；图里这台索尼 BRAVIA 4K VH2，建议停用 31 个、自选 22 个
- **一键停用建议清单**，也可以逐个自选；**后悔药一键恢复**；只停用、不卸载
- **ADB 授权状态直接写在页上**：没授权时按钮点不了，并告诉你去开发者选项开；已授权才让动手，执行时会弹授权、选允许
- 能手动选别的型号清单，清单自动更新开关也在页上

![系统瘦身页实拍](screenshot/%E7%B3%BB%E7%BB%9F%E7%98%A6%E8%BA%AB%E9%A1%B5_115XR90M2.png)

<p align="center"><em>按型号现拉的清单：建议停用 31 个、自选 22 个，一键停用，后悔药一键恢复</em></p>

---

## 还有这些

### 📡 信号源：不用切就能看

第一排的信号源（HDMI、电视直播等）聚焦时直接全屏预览画面，不用真的切过去；同时左边的时钟隐藏，右上角胶囊显示时间 + 天气。

### 📱 手机页：拿手机改设置

手机和电视连同一 Wi-Fi，浏览器打开 `http://<电视 IP>:8799` 就能改设置：加 YouTube 订阅频道、给第一排 App 换背景图、填 TMDB Key 和和风 Key……不用在电视上打字。

### 📦 两个包 + 软件内更新

- **标准版**：可设为默认桌面（索尼等大多数电视）
- **NoHome 版**：给装不上桌面类 App 的电视（部分 TCL、海信），靠无障碍服务接管主页键，开机自动进
- 新版发布后电视自己提示更新，更新说明只显示更新日志那一段

### 🖼️ 航拍壁纸 / 屏保

Aerial 那套：航拍片单每天现拉新目录；屏保还有视频、资深影迷、待机显示（纯黑时钟，白天纯白、夜里 18:00–06:00 暗红）。

| ![航拍壁纸实拍](screenshot/%E8%88%AA%E6%8B%8D%E5%A3%81%E7%BA%B8_115XR90M2.png) | ![航拍屏保实拍](screenshot/%E8%88%AA%E6%8B%8D%E5%B1%8F%E4%BF%9D_115XR90M2.png) |
| :---: | :---: |
| 航拍壁纸：俯瞰纽约时代广场 | 航拍屏保：俯瞰纽约时代广场 |

### 📺 机型适配

持续跟上游同步，不只索尼：小米、TCL、海信等机型的设置页与 Home 键修法也在跟。

---

## 对比

先看一眼换桌面之前和之后：

| ![电视原装首页实拍](screenshot/%E8%87%AA%E5%B8%A6%E6%A1%8C%E9%9D%A2_115XR90M2.png) | ![AC+ TV Launcher 主屏幕实拍](screenshot/%E8%88%AA%E6%8B%8D%E5%A3%81%E7%BA%B8_115XR90M2.png) |
| :---: | :---: |
| 电视原装首页 | AC+ TV Launcher |

|  | AC+ TV Launcher（我们） | Aerial | CleanYourTV |
|---|---|---|---|
| **资深影迷轮播 + 预告片自动播** | ✅ | ❌ | ❌ |
| **Top Shelf 自定义内容卡片** | ✅ | ❌ | ❌ |
| **和风天气 + 内置天气页** | ✅ | ✅（自带天气源） | 插件提供 |
| **系统瘦身（电视上直接做）** | ✅ | ❌ | ✅（独立 App） |
| **电视桌面 + 屏保** | ✅ | ✅ | ✅ |
| **两个包（标准 / NoHome）** | ✅ | — | — |
| **软件内更新** | ✅ | 覆盖安装 | — |

---

## 安装

电脑和电视连同一个网络。不用 root。

### 1. 打开电视的 ADB 调试

设置 → 设备偏好设置 → 关于 → 连按「内部版本号」7 次，再在开发者选项里打开「USB 调试」（有无线调试的也打开）。电视的 IP 在「设置 → 网络 → 已连接的网络」里。第一次连接时电视会问是否允许调试，选「始终允许」。

### 2. 选一个 APK

两个包是同一个软件，只差桌面声明，按电视选一个（链接永远指向最新版）：

| 电视 | 下载 |
|---|---|
| 📺 支持换桌面（大多数电视，如索尼） | [![APK](https://img.shields.io/badge/APK-ARMv7%20%7C%20ARMv8%20%7C%20x64-green?logo=android)](https://github.com/alienwaregf/AC-Plus-TV/releases/latest/download/ACPlus-TV-Launcher.apk) |
| 📺 不支持换桌面（装不上桌面类 App，如部分 TCL、海信） | [![APK](https://img.shields.io/badge/APK-ARMv7%20%7C%20ARMv8%20%7C%20x64-green?logo=android)](https://github.com/alienwaregf/AC-Plus-TV/releases/latest/download/ACPlus-TV-Launcher-NoHome.apk) |

然后装到电视上（文件名换成你下的那个）：

```bash
adb kill-server && adb start-server && adb connect <电视IP>:5555
adb -s <电视IP>:5555 install -r ACPlus-TV-Launcher.apk
```

装完按主页键，进的就是 AC+ TV Launcher。NoHome 版靠无障碍服务接管主页键，开机自动进。

### 3. 装完先填两个 Key

手机页（`http://<电视 IP>:8799`）填 TMDB Key 和和风 Key，不然资深影迷和和风天气拉不到数据。

---

## 致谢

- **[pengchujin/aerial-tv](https://github.com/pengchujin/aerial-tv)**：Aerial 桌面本体（MIT 协议）。没有它，就没有这个桌面。
- **[Gathin23/cleanyourtv](https://github.com/Gathin23/cleanyourtv)**：CleanYourTV 瘦身清单数据与思路。电视型号的瘦身清单（如 `sony-bravia-4k-vh2`）来自这个仓库的 `examples/`。
- **Flow Launcher**：Top Shelf 大卡片的灵感来源（闭源，仅 Releases 发 APK）。
- **Hume Launcher**：TMDB「资深影迷」轮播的灵感来源。
- **TMDB / OMDb / Trakt / 和风天气**：片单、评分、预告片、天气数据来源。
- 壁纸与航拍影片来自 Apple TV 与必应，版权归各自所有者。

<p align="center"><em>本页截图均为电视实拍，套 TCL 115XR90M2 外框展示；界面随版本更新会有变化，以最新版为准</em></p>
