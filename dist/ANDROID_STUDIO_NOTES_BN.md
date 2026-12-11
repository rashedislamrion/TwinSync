# Android Studio থেকে TwinSync চালানোর সংক্ষিপ্ত নিয়ম

১. **Gradle JDK সেট করুন**: **Android Studio > Settings > Build, Execution, Deployment > Build Tools > Gradle > Gradle JDK** থেকে **`jbr-21`** (বা Android Studio-এর Embedded JDK) সিলেক্ট করুন।
২. **Build Variant নির্বাচন**: নিচে বামদিকে **Build Variants** ট্যাব থেকে `app` মডিউলটি **`release`** সেট করুন (debug ও release আলাদা সাইনিং ব্যবহার করতে পারে এবং release অনেক হালকা)।
৩. **আগের অ্যাপ আগে আনইনস্টল করুন**: ফোনে আগে অন্য সাইনিং/debug অ্যাপ থাকলে তা আগে **Uninstall** করে নিন, নাহলে নতুন রিলিজ ইনস্টল হবে না।
৪. **প্রতিবার ইনস্টলের পর Accessibility চালু করুন**: অ্যাপ পুনরায় ইনস্টল বা আপডেট হলে Android নিরাপত্তার কারণে **Settings > Accessibility > TwinSync Remote Control** আবার অন (ON) করে নিন।
৫. **Run চাপুন**: কেবল পিসি থেকে সরাসরি চালাতে **Run (`▶`)** বা টার্মিনালে `./gradlew installRelease` ব্যবহার করুন (কীস্টোর `~/.twinsync` থেকে অটো-সাইন হবে)।
