<div align="center">

<img src="screenshot/app_icon.png" width="96" alt="AC+ TV Launcher 아이콘">

# AC+ TV Launcher

[简体中文](README.md) · [繁體中文](README.zh-TW.md) · [English](README.en.md) · [日本語](README.ja.md) · **한국어** · [العربية](README.ar.md)

**Aerial + CleanYourTV. 둘을 하나로, 한 번에 설치.**

TV를 켜면 보고 싶은 콘텐츠가 바로 눈앞에. 불필요한 시스템 앱도 TV에서 직접 정리하세요.<br>
광고 없음, 추천 피드 없음 — 시네필 예고편 자동 재생, Top Shelf 대형 카드, 날씨 예보, 내장 시스템 경량화 지원.

</div>

> [!IMPORTANT]
> **무료 오픈소스 · 개인 및 가정용 비상업적 이용 전용**: 저작권자의 사전 서면 동의 없이 APK 재판매, 영리 재배포 또는 상업용 TV 박스 사전 탑재 판매를 엄격히 금지합니다. 자세한 내용은 [라이선스 및 비상업적 이용 안내](#라이선스-및-비상업적-이용-안내)를 참조하세요.

<div align="center">

[4가지 오리지널 기능](#4가지-오리지널-기능) · [비교](#비교) · [설치](#설치) · [커뮤니티](#커뮤니티-및-후원-) · [감사의 말](#감사의-말)

<a href="https://acplus-tv.github.io"><img alt="공식 웹사이트" src="https://img.shields.io/badge/Website-2997ff?style=for-the-badge&logo=safari&logoColor=white"></a>
<a href="https://github.com/alienwaregf/AC-Plus-TV/releases/latest"><img alt="APK 다운로드" src="https://img.shields.io/badge/Download%20APK-34a853?style=for-the-badge&logo=android&logoColor=white"></a>
<a href="https://t.me/AC_Plus_TV"><img alt="Telegram 그룹" src="https://img.shields.io/badge/Telegram-Join%20Group-2AABEE?style=for-the-badge&logo=telegram&logoColor=white"></a>
<a href="#설치"><img alt="설치" src="https://img.shields.io/badge/Install-d97757?style=for-the-badge&logo=gnubash&logoColor=white"></a>

<a href="https://github.com/alienwaregf/AC-Plus-TV/releases/latest"><img alt="Release" src="https://img.shields.io/github/v/release/alienwaregf/AC-Plus-TV?style=flat-square&label=Release&color=2997ff"></a>
<img alt="Package com.acplus.tv" src="https://img.shields.io/badge/Package-com.acplus.tv-555555?style=flat-square">
<img alt="Android TV 5.0+" src="https://img.shields.io/badge/Android%20TV-5.0%2B-3ddc84?style=flat-square&logo=android&logoColor=white">
<a href="#감사의-말"><img alt="Credits Aerial & CleanYourTV" src="https://img.shields.io/badge/Credits-Aerial%20%C2%B7%20CleanYourTV-555555?style=flat-square"></a>
<a href="#라이선스-및-비상업적-이용-안내"><img alt="비상업적 용도 전용" src="https://img.shields.io/badge/License-Non--Commercial-d93025?style=flat-square"></a>

![AC+ TV Launcher 홈 화면: YouTube Top Shelf 카드](screenshot/TopShelf_YouTube_115XR90M2.png)

*TV를 켜면 바로 만나는 화면: 상단 YouTube 구독 카드, 하단 반투명 유리 Dock*

</div>

---

## 왜 “AC+”인가요

- **A** = **[Aerial](https://github.com/pengchujin/aerial-tv)**: 깔끔한 Apple TV 스타일 Android TV 런처 기반
- **C** = **[CleanYourTV](https://github.com/Gathin23/cleanyourtv)**: 기기 모델별 시스템 경량화 목록을 런처 내부에 통합
- **+** = **독자 기능**: 시네필 예고편 자동 재생, Top Shelf 콘텐츠 카드, 전체 화면 날씨, TV 원클릭 시스템 경량화

---

## 4가지 오리지널 기능

기존 Aerial이나 CleanYourTV에는 없는 AC+ TV Launcher만의 독자 기능입니다.

### 1. 🎬 시네필: 인기 영화·시리즈 및 예고편 자동 재생

오늘의 트렌딩 영화·시리즈 고해상도 스틸컷을 전체 화면으로 슬라이드하고, 홈 화면을 벗어나지 않고 자막이 포함된 예고편을 자동 재생합니다. TMDB / IMDb / Rotten Tomatoes 평점과 스트리밍 플랫폼 정보도 함께 표시되며, OK 키로 YouTube 전체 예고편으로 바로 이동할 수 있습니다. macOS 스타일 포스터 타일 화면 보호기도 지원합니다.

| ![시네필 배경화면](screenshot/%E8%B5%84%E6%B7%B1%E5%BD%B1%E8%BF%B7%E5%A3%81%E7%BA%B8_115XR90M2.png) | ![시네필 예고편 재생 중](screenshot/%E8%B5%84%E6%B7%B1%E5%BD%B1%E8%BF%B7%E5%A3%81%E6%A1%8C-%E6%92%AD%E6%94%BE%E4%B8%AD_115XR90M2.png) | ![시네필 화면 보호기](screenshot/%E8%B5%84%E6%B7%B1%E5%BD%B1%E8%BF%B7%E5%B1%8F%E4%BF%9D_115XR90M2.png) |
| :---: | :---: | :---: |
| 홈 화면: Dock 및 상태 표시 | 홈 화면: 예고편 자동 재생 중 | 화면 보호기: 전체 화면 슬라이드 |

> 휴대폰 설정 페이지에서 TMDB API Key를 한 번만 입력하면 활성화됩니다. 콘텐츠 언어와 예고편 자막은 TV 시스템 언어를 자동으로 따릅니다.

### 2. 🍎 Top Shelf: 앱을 열기 전에 콘텐츠 미리보기

Apple TV처럼 상단 행 앱에 포커스하면 Dock 위에 콘텐츠 카드가 펼쳐집니다:

- **YouTube 구독**: 구독 채널 또는 키워드의 최신 영상을 바로 탐색하고 OK로 즉시 재생
- **Bilibili / Huya / AfuseKtV**: 인기 영상, 라이브 방송, 미디어 라이브러리 포스터를 홈 화면에서 확인
- **자유로운 커스터마이징**: 휴대폰에서 포커스 배경, 앱 아이콘, 날씨 타일을 손쉽게 변경

| ![YouTube Top Shelf](screenshot/TopShelf_YouTube_115XR90M2.png) | ![Bilibili Top Shelf](screenshot/TopShelf_%E4%BA%91%E8%A7%86%E5%90%AC%E5%B0%8F%E7%94%B5%E8%A7%86_115XR90M2.png) |
| :---: | :---: |
| YouTube 구독 | Bilibili 인기 |
| ![MyBV Top Shelf](screenshot/TopShelf-MyBV_115XR90M2.png) | ![Huya Top Shelf](screenshot/TopShelf_%E4%BA%91%E8%A7%86%E5%90%AC%E8%99%8E%E7%94%B5%E7%AB%9E_115XR90M2.png) |
| MyBV | Huya 라이브 |
| ![AfuseKtV Top Shelf 1](screenshot/TopShelf_AfuseKtV-1_115XR90M2.png) | ![AfuseKtV Top Shelf 2](screenshot/TopShelf_AfuseKtV-2_115XR90M2.png) |
| AfuseKtV 1 | AfuseKtV 2 |
| ![BrowseHere Top Shelf](screenshot/TopShelf_BrowseHere_115XR90M2.png) | ![포스터 월](screenshot/%E6%B5%B7%E6%8A%A5%E5%A2%99%E5%B1%8F%E4%BF%9D_115XR90M2.png) |
| BrowseHere | 포스터 월 |

### 3. 🌦️ 날씨: 상태 표시 + 전체 화면 예보

오른쪽 상단에 시계와 날씨가 깔끔하게 표시됩니다. 내장 날씨 타일을 열면 다크 톤의 전체 화면 예보(현재 기온, 체감 온도, 대기질 AQI, 기상 특보, 시간별·7일 예보, 일출/일몰, 생활 지수)를 확인할 수 있습니다.

![날씨 Top Shelf](screenshot/TopShelf_%E5%A4%A9%E6%B0%94_115XR90M2.png)

<p align="center"><em>날씨 Top Shelf: 상단 7일 예보, 하단 대기질 바</em></p>

### 4. 🧹 시스템 경량화: TV에서 바로 원클릭 정리

PC나 터미널 없이 TV 리모컨만으로 불필요한 시스템 앱을 정리할 수 있습니다. TV 모델에 맞는 권장 비활성화 목록을 자동 매칭하며, 일괄 비활성화·개별 토글·원클릭 복원을 지원합니다(삭제가 아닌 비활성화라 안전합니다).

![시스템 경량화 화면](screenshot/%E7%B3%BB%E7%BB%9F%E7%98%A6%E8%BA%AB%E9%A1%B5_115XR90M2.png)

<p align="center"><em>모델 자동 매칭 목록: 원클릭 비활성화, 개별 전환, 언제든 복원 가능</em></p>

---

## 추가 주요 기능

- **🛍️ 내장 앱 스토어**: Emotn Store / Open Shelf / Aptoide TV 공식 직링크 다운로드 및 자동 업데이트 확인
- **📡 외부입력 실시간 미리보기**: 상단 HDMI / 실시간 TV 타일에 포커스하면 즉시 전체 화면 미리보기
- **📱 휴대폰 웹 설정**: 같은 Wi-Fi에서 `http://<TV-IP>:8799`로 접속해 앱 정렬, 아이콘/배경 변경, API Key 입력, Android 11+ 무선 디버깅 페어링 지원
- **📦 듀얼 APK + 앱 내 OTA 업데이트**: 일반 버전(Standard)과 HOME 앱 설치가 차단된 펌웨어용(NoHome Guard) 제공
- **🖼️ 항공 배경화면 및 포스터 타일 화면 보호기**: Apple TV 스타일 항공 영상(1080p / 4K / 4K Dolby Vision), 내 동영상, 시네필, macOS 스타일 포스터 타일 지원
- **📺 지속적인 다기종 호환**: Sony / Xiaomi / TCL / Hisense / Philips / XGIMI 등 다양한 TV 지속 대응

---

## 비교

| ![기본 TV 홈](screenshot/%E8%87%AA%E5%B8%A6%E6%A1%8C%E9%9D%A2_115XR90M2.png) | ![AC+ TV Launcher](screenshot/%E8%88%AA%E6%8B%8D%E5%A3%81%E7%BA%B8_115XR90M2.png) |
| :---: | :---: |
| 기본 TV 홈 | AC+ TV Launcher |

|  | AC+ TV Launcher | Aerial | CleanYourTV |
|---|---|---|---|
| **시네필 + 예고편 자동 재생** | ✅ | ❌ | ❌ |
| **Top Shelf 커스텀 카드** | ✅ | ❌ | ❌ |
| **날씨 + 전체 화면 예보** | ✅ | ✅ (내장 소스) | 플러그인 |
| **내장 시스템 경량화 (TV 내 실행)** | ✅ | ❌ | ✅ (별도 앱) |
| **TV 런처 + 화면 보호기** | ✅ | ✅ | ✅ |
| **Standard / NoHome 듀얼 APK** | ✅ | — | — |
| **앱 내 OTA 업데이트** | ✅ | 수동 덮어쓰기 | — |

---

## 설치

루팅 불필요, **설치 방법 제한 없음** — USB 메모리, 휴대폰 전송, 클라우드, 브라우저 다운로드, PC ADB 등 어떤 방식으로든 **TV / 셋톱박스 / 프로젝터**에 APK를 설치하면 됩니다.

### 1. APK 선택 및 설치

| 기기 유형 | 다운로드 |
|---|---|
| 📺 일반 Android TV (Sony, Xiaomi, 대부분의 TV·셋톱박스·프로젝터) | [![APK](https://img.shields.io/badge/APK-ARMv7%20%7C%20ARMv8-green?logo=android)](https://github.com/alienwaregf/AC-Plus-TV/releases/latest/download/ACPlus-TV-Launcher.apk) |
| 📺 HOME 앱 설치를 차단하는 펌웨어 (일부 TCL / Hisense) | [![APK](https://img.shields.io/badge/APK-ARMv7%20%7C%20ARMv8-green?logo=android)](https://github.com/alienwaregf/AC-Plus-TV/releases/latest/download/ACPlus-TV-Launcher-NoHome.apk) |

> **선택 사항 (ADB 설치 시)**: 설정 → 정보 → 빌드 번호 7회 탭 후 USB/무선 디버깅을 켜고 아래 명령어로 설치할 수 있습니다.
> ```bash
> adb kill-server && adb start-server && adb connect <TV-IP>:5555
> adb -s <TV-IP>:5555 install -r ACPlus-TV-Launcher.apk
> ```

앱을 열고 제어 센터에서 **기본 홈으로 설정**을 누르면 기본 런처, 접근성 가드, 알림 권한, 0.5x 애니메이션 속도를 원클릭으로 설정할 수 있습니다.

---

## 감사의 말

- **[pengchujin/aerial-tv](https://github.com/pengchujin/aerial-tv)**: Aerial TV Launcher 기반 (MIT License)
- **[Gathin23/cleanyourtv](https://github.com/Gathin23/cleanyourtv)**: CleanYourTV 모델별 경량화 목록 및 설계
- **TMDB / OMDb / Trakt / QWeather**: 영화 메타데이터, 평점, 예고편 및 날씨 데이터

---

## 라이선스 및 비상업적 이용 안내

- 본 프로젝트는 [pengchujin/aerial-tv](https://github.com/pengchujin/aerial-tv)(MIT License)를 기반으로 하며, 업스트림 코드는 원본 MIT 저작권 및 허가 고지를 유지합니다(자세한 내용은 [LICENSE](LICENSE) 참조).
- **AC+ TV Launcher의 오리지널 기능 코드, UI 리소스, 브랜드 명칭 및 공식 배포 APK는 개인 학습 및 가정용 비상업적 용도로만 사용할 수 있습니다.**
- **저작권자의 사전 서면 동의 없이 모든 상업적 이용을 엄격히 금지합니다**(APK·번들 재판매, 출처 제거·리브랜딩을 통한 영리 배포, 상업용 TV 박스·하드웨어 사전 탑재 판매 등 포함).
- 이를 위반하여 영리 목적으로 사용할 경우, 관련 법률에 따라 법적 책임을 물을 수 있습니다.

---

## 커뮤니티 및 후원 ☕️

> 💬 **공식 Telegram 그룹**: [**t.me/AC_Plus_TV**](https://t.me/AC_Plus_TV) — 업데이트 소식, TV 기종별 피드백, 거실 세팅 공유 등 누구나 환영합니다!

AC+ TV Launcher는 영구 무료 오픈소스입니다. 도움이 되셨다면 자발적으로 커피 한 잔 후원해 주시면 큰 힘이 됩니다:

<div align="center">

| 그룹 참여 / 유료 원격 설정 | 후원 (WeChat) | 후원 (Alipay) |
| :---: | :---: | :---: |
| <img src="app/src/main/res/drawable-nodpi/qr_author_wechat.png" width="160" alt="Author WeChat"> | <img src="app/src/main/res/drawable-nodpi/qr_buy_coffee.png" width="160" alt="WeChat Coffee"> | <img src="app/src/main/res/drawable-nodpi/qr_buy_coffee_alipay.png" width="160" alt="Alipay Coffee"> |

</div>
