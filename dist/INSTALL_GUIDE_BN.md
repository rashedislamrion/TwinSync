# TwinSync ব্যবহার ও ইনস্টলেশন নির্দেশিকা (সংস্করণ: 1.1.0)

ফাইল: `TwinSync-1.1.3.apk` • সাইজ: `1,851,479 bytes` • SHA-256: `7e8f1f6ccd670d05cc618a11de90142280fa8ce1b65d4848a8d3cd731b1f09e6`

---

## QUICK START (১০ ধাপে দ্রুত শুরু)

১. কম্পিউটার বা ADB ছাড়াই Bluetooth / Quick Share / USB দিয়ে দুটি ফোনে `TwinSync-1.1.3.apk` কপি করে ইনস্টল করুন (Samsung-এ আগে **Auto Blocker** সাময়িকভাবে বন্ধ রাখুন)। আগে `1.0.0` রিলিজ ইনস্টল থাকলে সরাসরি আপডেট দিন — পুরোনো পেয়ারিং কী অক্ষুণ্ণ থাকবে (debug থেকে আসলে আগে আনইনস্টল করুন)।
২. উভয় ফোনে `TwinSync` খুলে উপরের ডানদিকের **Diagnostics** আইকনে ট্যাপ করে **Nearby Wi-Fi**, **Notifications**, এবং **Record Audio** অনুমতি **Allow** করুন। *(ক্যামেরা অনুমতি শুধু **SCAN QR CODE** চাপলে চাওয়া হবে)*।
৩. **পকেটের ফোনে (Pocket Host)**: **Settings > Apps > TwinSync > ⋮ > Allow restricted settings** (Samsung-এ) চালু করে **Notification Listener (`TwinSync`)**, **Accessibility (`TwinSync Remote Control`)** ও **Battery Unrestricted / Don't optimize** অন করুন।
৪. **Tecno Pop 6 Pro (2 GB RAM)** ফোনে **Phone Master > Auto-start > TwinSync ON** করুন এবং **Recent Apps**-এ অ্যাপটি **Lock** রাখুন।
৫. উভয় ফোনে Diagnostics-এর নিচে **"RUN DEVICE CHECK"** চাপুন (সতর্কতা: এখানে **PASS** শুধু ফোনের কোডেক ও ক্রিপ্টো ঠিক আছে তা দেখায়, দুই ফোনের লাইভ স্ট্রিম নয়)। সমস্যা হলে **"SESSION REPORT • COPY"** বা **"COPY REPORT"** চাপুন।
৬. দুটি ফোনকে একই Wi-Fi রাউটারে বা একটি ফোনের অফলাইন **Mobile Hotspot**-এ যুক্ত করুন (ইন্টারনেট ছাড়াই চলবে)।
৭. পকেটের ফোনে **"Pocket Host Standby"** ট্যাব -> **QR/Pairing আইকন** -> **"Open Pairing Mode (120s)"** চাপুন; স্ক্রিনে **QR কোড** ও `IP:Port` (যেমন `192.168.43.1:45873`) দেখাবে।
৮. হাতের ফোনে **"Control Pocket Device"** ট্যাব -> **QR/Pairing আইকন** -> **"SCAN QR CODE"** চেপে হোস্টের QR স্ক্যান করুন (অথবা তালিকা / **RECENT HOSTS** / `IP:Port` থেকে বেছে নিন)।
৯. QR স্ক্যানে **SAS কোড ছাড়াই স্বয়ংক্রিয়ভাবে নিরাপদ পেয়ারিং সম্পন্ন হবে**। হাতে IP লিখলে স্ক্রিনে আসা ৬-সংখ্যার কোড (SAS) মিলিয়ে উভয় ফোনে **"Match"** চাপুন।
১০. পকেটের ফোন আনলক রেখে হাতের ফোনে **"Start Screen Share"** চাপুন এবং পকেটের ফোনে পপ-আপ এলে **"Start now" / "Allow"** দিন।

---

এই নির্দেশিকাটি কোনো কম্পিউটার বা অ্যান্ড্রয়েড স্টুডিও ছাড়াই **Samsung Galaxy S23 (Android 14+)** এবং **Tecno Pop 6 Pro (2 GB RAM, Android 12 Go)**-এ **TwinSync `1.1.0`** ইনস্টল ও দৈনন্দিন ব্যবহারের জন্য লেখা। TwinSync কেবল লোকাল Wi-Fi বা মোবাইল হটস্পটের মাধ্যমে সরাসরি AES-256-GCM এনক্রিপ্টেড সংযোগ তৈরি করে — কোনো ইন্টারনেট, ক্লাউড সার্ভার, বা ডিস্ক লগিং নেই।

---

## ১. পিসি ছাড়াই `TwinSync-1.1.3.apk` ইনস্টল ও Play Protect নির্দেশনা

১. Quick Share, Bluetooth বা পেনড্রাইভ দিয়ে উভয় ফোনে `TwinSync-1.1.3.apk` কপি করুন।
২. ফোনের **Files** বা **My Files** থেকে `TwinSync-1.1.3.apk`-এ ট্যাপ করুন।
৩. **"Install unknown apps"** চাইলে **Settings > Allow from this source** অন করে **Install** দিন।
৪. **Google Play Protect সতর্কবার্তা এলে**:
   - **"Unsafe app blocked"** দেখলে: নিচের বামদিকে **"More details"** -> **"Install anyway"** চাপুন।
   - **"Play Protect hasn't seen this app"** দেখলে: **"Scan app"** বা নিচের **"Install without scanning"** বেছে নিন।

---

## ২. Wi-Fi না থাকলে অফলাইন Hotspot দিয়ে সংযোগ (`NO WI-FI? USE PHONE HOTSPOT`)

১. Host বা Controller — যেকোনো একটি ফোনে **Mobile Hotspot** চালু করুন এবং দ্বিতীয় ফোনটি সেই Hotspot Wi-Fi-তে যুক্ত করুন।
২. Pairing ডায়ালগের ভেতরে **"NO WI-FI? USE PHONE HOTSPOT"** চাপলে হটস্পট সেটিংস ও ধাপগুলো দেখতে পাবেন।
৩. Host ফোনে **Open Pairing Mode (120s)** চালু করলে `192.168.43.1:45873` (বা `ap0/swlan0` আইপি) এবং **QR কোড** তৈরি হবে।
৪. Controller ফোন থেকে সরাসরি **SCAN QR CODE** চাপুন অথবা **RECENT HOSTS** / **"Find phone on network"** / গেটওয়ে `192.168.43.1` ব্যবহার করে যুক্ত হন।

---

## ৩. ডিভাইস অনুযায়ী জরুরি সেটিংস

### ক. Samsung Galaxy S23 (Android 14+ / One UI)
১. **Auto Blocker বন্ধ রাখা**: ইনস্টলের সময় **Settings > Security and privacy > Auto Blocker** সাময়িকভাবে **Turn off** করুন।
২. **Restricted Settings আনলক (অ্যাক্সেসিবিলিটি ও নোটিফিকেশনের জন্য জরুরি)**:
   - **Settings > Apps > TwinSync** খুলুন -> উপরের ডানদিকে **৩টি ডট (⋮)** -> **"Allow restricted settings"** চাপুন -> ফোনের PIN/ফিঙ্গারপ্রিন্ট দিন।
   - এরপর **Settings > Accessibility > Installed apps > TwinSync Remote Control** চালু (ON) করুন।
   - পকেটের ফোন হিসেবে ব্যবহার করলে **Notification access (`TwinSync`)** চালু করুন।
৩. **ব্যাটারি সীমাহীন রাখা**: **Settings > Apps > TwinSync > Battery > Unrestricted** সিলেক্ট করুন।

### খ. Tecno Pop 6 Pro (Android 12 Go / 2 GB RAM)
১. **HiOS Auto-start**: **Phone Master > Auto-start management > TwinSync** চালু (ON) করুন।
২. **Battery Optimization বন্ধ**: **Settings > Apps & notifications > Special app access > Battery optimization > All apps > TwinSync > Don't optimize** দিন।
৩. **অ্যাক্সেসিবিলিটি সার্ভিস**: পকেটের ফোন হলে **Settings > Accessibility > TwinSync Remote Control** চালু করুন।
৪. **Recents-এ লক**: Recent Apps খুলে TwinSync কার্ডের উপর ট্যাপ করে **Lock** আইকন অন করুন।

---

## ৪. প্রথমবার চালানোর ক্রম ও `DEVICE CHECK` / `SESSION REPORT`

১. **Diagnostics** বাটনে (উপরের ডানদিকের আইকন) ট্যাপ করে অনুমতি দিন: **Nearby Wi-Fi**, **Notifications**, **Notification Listener**, **Accessibility (`TwinSync Remote Control`)**, **Battery Unrestricted**, এবং **Record Audio**।
২. **"RUN DEVICE CHECK"** চাপলে হার্ডওয়্যার, কোডেক ও ক্রিপ্টো প্রোব চলবে; লাইভ সমস্যার লগ পাঠাতে Diagnostics বা Mirror Info Sheet (`ⓘ` বাটন) থেকে **"SESSION REPORT • COPY"** চাপুন (এতে কোনো পাসওয়ার্ড, SAS কোড, QR টোকেন বা মেসেজের লেখা থাকে না)।

> **সতর্কতা (Honest Caveat):** **"RUN DEVICE CHECK"** সবুজ (`PASS`) হলে শুধু বোঝায় আপনার ফোনের ভেতরে ক্রিপ্টো, TCP লুপব্যাক, ভিডিও/অডিও কোডেক ও পারমিশন ঠিক আছে। এটি **দুই ফোনের আসল Wi-Fi স্ক্রিন শেয়ারিংয়ের প্রমাণ নয়** — এর জন্য অবশ্যই দুটি ফোনে পেয়ারিং ও **"Start Screen Share"** পরীক্ষা করতে হবে।

---

## ৫. দৈনন্দিন ব্যবহার ও সৎ সীমাবদ্ধতা (Honest Daily-Use Rules)

১. **শুরু করার সময় হোস্ট ফোনের স্ক্রিন অন ও আনলক থাকতে হবে**: কন্ট্রোলার থেকে **"Start Screen Share"** চাপার মুহূর্তে পকেটের ফোন আনলক না থাকলে সিস্টেম কনসেন্ট ডায়ালগ খোলা যাবে না।
২. **হোস্ট স্ক্রিন অফ বা লক হলেই স্ট্রিম বন্ধ**: নিরাপত্তা ও ব্যাটারির জন্য পকেটের ফোনের পাওয়ার বাটন চাপলে বা স্ক্রিন লক হলে শেয়ারিং সঙ্গে সঙ্গে থেমে যাবে এবং কন্ট্রোলার পুনরায় স্ট্যান্ডবাই-এ ফিরে আসবে।
৩. **গোপনীয় (`FLAG_SECURE`) অ্যাপ**: ব্যাংকিং অ্যাপ, পাসওয়ার্ড ম্যানেজার ও DRM ভিডিও অ্যাপ Android নীতির কারণে কালো পর্দা দেখাবে।
৪. **অডিও আচরণ**: `AudioPlaybackCapture` গেম/মিডিয়া শব্দের একটি কপি হাতের ফোনে পাঠায় — পকেটের ফোনের স্পিকার স্বয়ংক্রিয়ভাবে মিউট হয় না। সেলুলার ভয়েস কল ও DRM অডিও Android সিস্টেম দ্বারা ব্লক থাকে।

---

## ৬. ১০টি সমস্যার তাৎক্ষণিক সমাধান (10-Scenario Troubleshooting Table)

| # | সমস্যা | আসল কারণ | করণীয় / সমাধান |
|---|--------|-----------|----------------|
| ১ | APK ইনস্টল ব্লক / `"Unsafe app blocked"` | Samsung Auto Blocker বা Google Play Protect সাইডলোড ব্লক করেছে | Samsung-এ **Auto Blocker** অফ করুন; Play Protect-এ **More details > Install anyway** অথবা **Install without scanning** চাপুন। |
| ২ | Accessibility বা Notification access ধূসর (Greyed out) | Android 13/14+-এ সাইডলোড APK-এর **Restricted Settings** লক থাকে | **Settings > Apps > TwinSync > ⋮ (উপরে ডানে) > Allow restricted settings** দিন, তারপর আবার অন করুন। |
| ৩ | ভিডিও দেখা যায় কিন্তু টাচ কাজ করে না / `"HOST ACCESSIBILITY OFF"` ব্যানার | পকেটের ফোনে **`TwinSync Remote Control`** বন্ধ বা হোস্টের **Remote control** সুইচ OFF | পকেটের ফোনে `TwinSync Remote Control` অন করুন এবং Host ট্যাবের **Remote control** টগল **ON** রাখুন। |
| ৪ | ব্যাংকিং অ্যাপ বা ভিডিওতে পুরো কালো স্ক্রিন | অ্যাপটি Android `FLAG_SECURE` প্রোটেকশন ব্যবহার করে | এটি Android-এর নিরাপত্তা ব্যবস্থা; সাধারণ অ্যাপে ব্যবহার করুন। |
| ৫ | `"host screen turned off"` দেখিয়ে স্ট্রিম বন্ধ হয় | পকেটের ফোনের স্ক্রিন লক/অফ হয়েছে | পকেটের ফোন আনলক করে কন্ট্রোলার থেকে আবার **"Start Screen Share"** চাপুন। |
| ৬ | অডিও শোনা যাচ্ছে না বা `"HOST NEEDS MICROPHONE PERMISSION"` দেখায় | হোস্ট ফোনে `RECORD_AUDIO` অনুমতি দেওয়া হয়নি বা মিডিয়া চুপ (5s SILENT) | হোস্ট ফোনের Diagnostics থেকে **Record Audio** allow করুন এবং মিডিয়া চালু আছে কি না দেখুন। |
| ৭ | Tecno Pop 6 Pro ব্যাকগ্রাউন্ডে কানেকশন কেটে দেয় | Android 12 Go / HiOS **Phone Master** ব্যাকগ্রাউন্ড অ্যাপ কিল করে | **Phone Master > Auto-start > TwinSync ON**, **Battery > Don't optimize**, এবং Recents-এ কার্ড লক করুন। |
| ৮ | `"RECONNECTING..."` দেখায় বা হটস্পটে ফোন খুঁজে পায় না | Wi-Fi বিচ্ছিন্ন বা mDNS/NSD হটস্পটে ব্লক হচ্ছে | `"NO WI-FI? USE PHONE HOTSPOT"` দেখে হটস্পট সংযুক্ত করুন, Host QR স্ক্যান করুন অথবা `"Find phone on network"` চাপুন। |
| ৯ | `"Pairing Temporarily Locked"` দেখায় | ৫ বার ভুল চেষ্টা বা মেয়াদোত্তীর্ণ (120s) QR টোকেন | প্রায় ২ মিনিট অপেক্ষা করে হোস্টে আবার **"Open Pairing Mode (120s)"** চাপুন ও নতুন QR স্ক্যান করুন। |
| ১০ | আপডেট করতে গেলে `"App not installed as package appears to be invalid"` | আগের ভার্সনটি Android Studio debug কী দিয়ে সাইন করা ছিল বা ডাউনগ্রেড হচ্ছে | আগের debug ভার্সন আনইনস্টল করে `TwinSync-1.1.3.apk` ইনস্টল করুন (একই `~/.twinsync` রিলিজ `1.0.0` থাকলে সরাসরি আপডেট হবে)। |

---

## ৭. আপডেট, কী ব্যাকআপ ও কম্পিউটার (ADB) বিকল্প

- **আনইনস্টল ছাড়াই আপডেট করুন**: একই রিলিজ কীস্টোর (`~/.twinsync`) দিয়ে সাইন করা `1.0.0` থেকে `1.1.0` সরাসরি ইনস্টল করলে Android Keystore পেয়ারিং কী অক্ষুণ্ণ থাকবে।
- **`~/.twinsync` সাইনিং কী ব্যাকআপ সতর্কতা (অত্যন্ত জরুরি)**: রিলিজ সাইনিং কীস্টোরটি বিল্ড কম্পিউটারের **`~/.twinsync/`** ডিরেক্টরিতে সংরক্ষিত — অবশ্যই নিরাপদ ব্যাকআপ রাখুন।
- **ADB দিয়ে আপডেটের বিকল্প**: পিসিতে USB Debugging অন থাকলে চালান:
  `adb install -r TwinSync-1.1.3.apk`
