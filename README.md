<div align="center">

# Download Desk Manager v3

مدير تحميلات عصري وسريع لنظامي **Windows** و**Android**، مبني بمحرك **Rust** — الإصدار **v3.0.0**

تطوير **SaBou**

![Windows](https://img.shields.io/badge/Windows-10%20%2C%2011-0078D6?style=flat-square&logo=windows11&logoColor=white)
![Android](https://img.shields.io/badge/Android-7.0%2B-3DDC84?style=flat-square&logo=android&logoColor=white)
![Rust](https://img.shields.io/badge/Engine-Rust-B7410E?style=flat-square&logo=rust&logoColor=white)
![Kotlin](https://img.shields.io/badge/Android%20UI-Kotlin%20%2B%20Compose-7F52FF?style=flat-square&logo=kotlin&logoColor=white)
![Language](https://img.shields.io/badge/UI-8%20Languages%20%7C%20عربي%20%26%20English-success?style=flat-square)

</div>

---

## 📌 نبذة عن المشروع

**Download Desk Manager** مدير تحميلات متكامل لنظامي **ويندوز** و**أندرويد**، يعتمد على محرك سريع مكتوب بلغة **Rust** لتقسيم التحميلات على عدة اتصالات متوازية والاستئناف التلقائي عند انقطاع الشبكة، مع دعم الفيديو والصوت والتورنت وإضافة المتصفح.

تدعم واجهة البرنامج **ثماني لغات**: العربية، English، Français، Español، Deutsch، Português، Türkçe، Русский.

> [!IMPORTANT]
> يتحمّل المستخدم مسؤولية احترام حقوق الملكية وشروط استخدام أي محتوى يتعامل معه من خلال البرنامج.

---

## ✨ المزايا الرئيسية

### 🖥️ نسخة الحاسوب (Windows — Rust + Slint)

| الميزة | التفاصيل |
|---|---|
| 🔀 **اتصالات متعددة فائقة السلاسة** | تقسيم الملف حتى 32 اتصالًا متوازيًا مع كتابة متجمعة عالية الأداء بدون تقطيع عند السرعات العالية |
| 🎨 **14 ثيمًا عصريًا (ثيم Neon Glass الافتراضي)** | تصميم **Neon Glass** الزجاجي الداكن المتوهج بأصول 3D عالية الدقة، مع الحفاظ على جميع الثيمات الـ13 السابقة |
| ⏯️ **الاستئناف الذكي** | إيقاف مؤقت واستئناف في أي وقت حتى بعد إغلاق البرنامج |
| 🌐 **إضافة للمتصفح** | التقاط تلقائي للروابط والوسائط لـ Chrome و Edge و Brave و Opera و Firefox عبر `ddm-host` |
| 🎬 **الفيديو والصوت والبث المباشر** | دعم YouTube وقوائم التشغيل والقصّ الزمني ومواقع البث (HLS/DASH و uqload وغيرها) مع اختيار الجودة والترجمة |
| 🧲 **تورنت مدمج + استكمال الملفات** | محرك BitTorrent مدمج (`librqbit`) مع بث مباشر وفحص SHA-1 لاستكمال الملفات غير المكتملة |
| 🗂️ **تصنيف تلقائي + قوائم انتظار وجدولة** | تصنيف الملفات حسب النوع، قوائم انتظار، جدولة، تحديد سرعة، Site Grabber، وفحص SHA-256 |

### 📱 نسخة الأندرويد (`android/` — Kotlin + Jetpack Compose + Rust + Chaquopy)

| الميزة | التفاصيل |
|---|---|
| 🚀 **محرك Rust مدمج (`libddm.so`)** | نفس محرك التحميل المتعدد والتورنت المدمج يعمل محليًا على الهاتف (ARM64 و ARMv7) |
| 🌍 **متصفح مدمج + مانع نوافذ منبثقة خفي** | تصفح مع التقاط الفيديو والملفات تلقائيًا ومانع Pop-up غير مكشوف للمواقع |
| 🎵 **مشغل صوتيات ومشغل فيديو متكامل** | مشغل صوتيات عصري مع قوائم تشغيل وتشغيل في الخلفية، ومشغل فيديو بمزايا شبيهة بـ MX Player وزر ملء الشاشة المستقل |
| 📂 **تصنيف التحميلات حسب الصيغة** | تصفية ذكية للفيديو، الصوت، الملفات المضغوطة، الوثائق، والتطبيقات |

---

## 📦 التحميل والتثبيت

يمكنك تحميل النسخ الجاهزة مباشرة من صفحة **[GitHub Releases](https://github.com/sadekfcb2/download-desk-manager/releases)**:

- **Windows (64-bit):** `DownloadDeskManager-Setup.exe` (تثبيت للمستخدم الحالي دون الحاجة لصلاحيات المسؤول)
- **Android (7.0+):** `DownloadDeskManager-Android-v3.0.0.apk`

### البناء من الشيفرة المصدرية

- **ويندوز:** شغّل الملف **`BUILD.bat`** لبناء `dist\DownloadDeskManager-Setup.exe`.
- **أندرويد:** راجع مجلد `android/` (`build-rust.sh` ثم `./gradlew assembleRelease`).

---

## 🗂️ هيكل المشروع

```
├─ crates/
│  ├─ engine/          محرك التحميل والتورنت المشترك (Rust)
│  ├─ app/             تطبيق سطح المكتب لنظام ويندوز (Slint UI + ترجمات 8 لغات)
│  └─ host/            الوسيط المحلي لإضافة المتصفح (ddm-host)
├─ android/            تطبيق الأندرويد (Kotlin + Jetpack Compose + Chaquopy + Rust JNI)
├─ extension/          إضافة المتصفح (Chrome / Edge / Brave / Opera / Firefox)
├─ installer/          سكربت المثبّت لنظام ويندوز (Inno Setup 6)
└─ BUILD.bat           أداة البناء السريع لنظام ويندوز
```

---

## 🔍 الشفافية والخصوصية

- يفتح التطبيق منفذًا محليًا فقط على `127.0.0.1` للتواصل مع إضافة المتصفح.
- البرنامج **لا يجمع ولا يرسل** أي بيانات استخدام أو إحصاءات إلى أي جهة خارجية.
- التراخيص الخاصة بالمكونات مفتوحة المصدر متوفرة في [THIRD-PARTY-NOTICES.txt](THIRD-PARTY-NOTICES.txt).

---

## © حقوق الملكية / Copyright

- **All Rights Reserved © SaBou**
- **جميع الحقوق محفوظة © SaBou**
