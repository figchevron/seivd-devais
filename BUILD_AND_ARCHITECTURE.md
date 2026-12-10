# סיכום תהליך הבנייה, הארכיטקטורה ונקודות קריטיות

## 1. מבנה הפרויקט (שני מודולים)
- **`:flash` (`com.flash.updater`) — אפליקציית העדכונים הרזה:**
  - הוסרו ממנה כל מנגנוני החסימה, ההגבלות וה־Watchdog (`Lockdown`, `PrivilegedPolicy`, `AppWatchdog`, `InstallerEngine`, `StoreRepository`, `StoreAppItem`).
  - נשארו רק: צימוד ובדיקת עדכונים מול השרת (`UpdateActivity`, `FlashServerClient`), התקנה עצמית (`InstallResultReceiver`), הגדרת מנהל IT נקי ללא חסימות (`FlashDeviceAdminReceiver`), ותשתית Root (`DirectRoot`, `Cmds`) לגרסאות עתידיות.
- **`:app` (`com.fig.yanes`) — אפליקציית האינסטולר:**
  - מריצה בלחיצת כפתור אחת את כל תהליך ההחלפה, ניקוי החסימות והצריבה, עם הודעות סטטוס בעברית בכל שלב וסיכום בסיום.

---

## 2. תהליך הבנייה (Build)
1. **דרישת JDK:** יש להשתמש ב־JDK 17+ (למשל `C:\Program Files\Android\Android Studio\jbr`), כיוון ש־AGP 8.5.2 דורש Java 11 ומעלה.
2. **בניית `:flash` הרזה והטמעתו:**
   ```powershell
   $env:JAVA_HOME = "C:\Program Files\Android\Android Studio\jbr"
   .\gradlew.bat :flash:assembleRelease -x lintVitalAnalyzeRelease
   Copy-Item -Force "flash\build\outputs\apk\release\flash-release.apk" "app\src\main\assets\flash-new.apk"
   ```
3. **בניית `:app` (`com.fig.yanes`):**
   ```powershell
   .\gradlew.bat :app:assembleRelease -x lintVitalAnalyzeRelease
   ```
   - פלט סופי: `app\build\outputs\apk\release\app-release.apk`.

---

## 3. מה שחשוב שיהיה באפליקציה (זרימת העבודה)
1. **קבלת Root עצמי ל־`com.fig.yanes`:**
   - שליחת פקודה חד-פעמית דרך `com.fig.service.DEV_ROOT` (עם מנגנון `CMD_OUT` שמחזיר פלט וקוד יציאה) להוספת ה־UID של `com.fig.yanes` ל־Magisk (`policy=2`).
2. **הרצת שאר השלבים ישירות דרך `su`:**
   - אימות `uid=0(root)` וגיבוי קבצי המערכת (`0.xml`, `device_owner_2.xml`, `device_policies.xml`) ל־`/sdcard/fig_policy_backup/`.
   - פתיחת `/system` לכתיבה (`remount rw`) ובדיקת כתיבה בפועל (`touch`).
   - מחיקת `/system/preload/soundcore.apk` לפינוי מקום.
   - מחיקת ה־Flash הישן (`/system/priv-app/FlashUpdater`) + `pm uninstall com.flash.updater` + ניקוי `/data/app/*/com.flash.updater*` ו־`/data/data/com.flash.updater`.
   - שחרור כל ה־`user-restrictions` מ־`/data/system/users/0.xml` ואיפוס `persist.fig.adb.disabled=0` (ללא כפיית `mtp,adb`).
   - צריבה אטומית של `flash-new.apk` ל־`/system/app/FlashUpdater/FlashUpdater.apk` (כאפליקציית מערכת רגילה ששורדת איפוס מפעל ללא התנגשות חתימה), וידוא גודל קובץ, הרשאות, `sync`, וסגירת `/system` חזרה ל־`ro`.
   - הגדרת `com.flash.updater` כ־Device Owner נקי (`FlashDeviceAdminReceiver`) ומתן הרשאת Root ב־Magisk (`policy=2`) גם עבור `com.flash.updater`.
   - הצגת סיכום בעברית והנחיה לבצע **הפעלה מחדש (Reboot)**.

---

## 4. בעיות קריטיות שצריך להימנע מהן
- **נתיב `su` לא נמצא ב־`PATH`:** במכשיר הזה `su` יושב ב־`/debug_ramdisk/su`. קריאה ל־`"su"` בלבד נכשלת — חובה לנסות `/debug_ramdisk/su` תחילה.
- **מיסוך קודי שגיאה ב־Shell:** אסור לשים `echo ...` בסוף פקודה מורכבת בלי לבדוק שגיאות לפני כן, כי `echo` מחזיר `exit code 0` ומסתיר כישלון של `remount` או `rm -rf`.
- **מבנה `/data/app` באנדרואיד 11+:** אפליקציות מעודכנות יושבות ב־`/data/app/~~<random>/com.flash.updater-...`, ולכן `rm -rf /data/app/*com.flash.updater*` לבדו מפספס אותן. חייבים להריץ `pm uninstall com.flash.updater` וגם `rm -rf /data/app/*/com.flash.updater*`.
- **השארת `/system` פתוח לכתיבה:** תמיד לסגור חזרה ל־`ro` (`mount -o ro,remount /system`) בסיום הצריבה.
- **אי־דילוג על `lintVitalAnalyzeRelease`:** עלול להיכשל ב־AGP 8.5.2 עקב באג פנימי של UAST/MessageBus; יש להריץ עם `-x lintVitalAnalyzeRelease`.

---

## 5. ממצאי שטח, לקחים קריטיים ומסלול ההסבה המקבילי (`:gateopener` + `provision_parallel.ps1`)

### א. אנטומיית מכשיר FIG-H52 עם חסימה ישנה (`FlashUpdater v6.37` + `FIGService v1.2.29`)
1. **שכבת חסימת ה-ADB:**
   - `FlashUpdater v6.37` מחיל כ-Device Owner את `no_debugging_features`. הכפתור `Dev: Allow Install (5 min)` ב-`*#*#3527#*#*` (`StatusActivity`) מסיר זמנית את `no_install_apps`, `no_install_unknown_sources`, ו-`no_debugging_features` ל-5 דקות, אבל **לא** מדליק `adbd` ולא משנה את `persist.fig.adb.disabled=1`.
   - בעלייה, `BootRestrictionsProvider` של `v6.37` בודק `dev_install_until` רק עבור התקנות ולא עבור `no_debugging_features`, ו-`fig_adb_control.sh` עוצר את `adbd` כל עוד `persist.fig.adb.disabled=1` (ששמור ב-`/data/property/` ונמחק רק באיפוס יצרן או שינוי יזום כ-Root).
   - **ללא איפוס יצרן**, אין קוד חייגן שמדליק `adbd`; נדרש APK זעיר שרץ על המכשיר ומשתמש בגשר `DEV_ROOT` (`fig2024dev`) של `com.fig.service`.
2. **שמירת ה-APK בבלוטוס מול `BluetoothMediaGuard`:**
   - בתוך `com.fig.service` רץ `BluetoothMediaGuard` עם `FileObserver` על `/sdcard/Bluetooth` שמוחק קובצי APK לפי סיומת או חתימת `PK` ומדווח `com.fig.filemanager.APK_FOUND` (מה שמפעיל את מסך הקנס `ApkPenaltyActivity` ל-10 דקות).
   - **ניקוי נתונים** של `com.fig.filemanager` / `com.fig.service` מאפס את `apk_penalty_active` והורג זמנית את תהליך השומר — מה שפותח חלון של כמה שניות לפני שה-`FileObserver` עולה מחדש, שבהן ניתן להתקין את `fig-helper.apk` (`~14 KB`) אחרי `*#*#3527#*#*`.
3. **Magisk ו-FIGService לאחר איפוס:**
   - הדמון ב-`boot.img` הוא Magisk `30.7` (`30700`) ב-`/debug_ramdisk/su`. אסור ללחוץ "Direct Install" באפליקציית Magisk (שובֵר `boot_a` ב-Virtual A/B).
   - `/system/priv-app/FIGService/FIGService.apk` חתום ב-V3 בלבד (`v1=false`), ולכן אחרי איפוס אנדרואיד מדלג עליו בסריקת `/system` — יש לשחזרו (`pm install -r /system/priv-app/FIGService/FIGService.apk`) או להתקין גשר `com.fig.service`.

### ב. לקחים קריטיים שאומתו בבדיקה על מכשיר אמיתי (חובה לשמור!)
1. **אסור לערוך את `/data/system/users/0/package-restrictions.xml` עם `sed`:**
   - שורת `sed '/<pkg name="com\.flash\.updater"/,/<\/pkg>/d'` מחקה בהרצה הראשונה את שאר הקובץ (כאשר תגית `<pkg ... />` הייתה סגורה בשורה אחת), שברה את ה-XML של `PackageManagerService`, והכניסה את המכשיר ל-**`RescueParty` → `Recovery`**. לעולם לא לגעת ב-`package-restrictions.xml` עם `sed`.
2. **אסור לערוך את `com.fig.filemanager` בתוך `packages.xml` ואסור לדלג על בדיקות ספירת תגיות:**
   - להסרת `com.fig.filemanager` מוחקים רק את תיקיית `/system/app/file-manager-*` + `pm uninstall` / `pm disable-user` + ניקוי `/data/app` ו-`/data/data` (כמו ב-`testswap/src/main/assets/swap_steps.sh`).
   - עריכת `packages.xml` (אם נדרשת עבור `com.flash.updater`) מותרת **רק** עם אימות `AFTER == BEFORE - HAS_PKG`, סיומת `</packages>` וקיום `android`, ולעולם **בלי למחוק את `package_cache`** (שמחיקתו מזיזה UIDs ושוברת את הרשאות Magisk).
3. **`fig_magisk_setup.sh` מאפס את `uid=2000` (`adb shell`) ל-`policy=1` בכל הדלקה:**
   - בעליית המכשיר `fig_magisk_setup.sh` מעניק `policy=2` ל-`com.fig.service` וחוסם את `uid=2000`.
   - לכן סקריפט המחשב **לא מסתמך** על `su` ל-`uid=2000` אחרי אתחול: אם `su` ישיר לא פעיל, הוא מפעיל את הפקודות **ישירות דרך `com.fig.service.DEV_ROOT` בקידוד Base64** (`echo <b64> | base64 -d | sh`), מה שמונע גם שיבושי גרשיים של `adb shell`.
4. **המתנה לאתחול (`Wait-DeviceBoot`) חייבת Timeout:**
   - `adb wait-for-device` החוסם עלול להיתקע לנצח אם המכשיר עלה עם `persist.fig.adb.disabled=1`. יש לבדוק `adb get-state` + `sys.boot_completed` בלולאה עם מגבלת זמן (150 שניות).
5. **אימות Device Owner ללא Root:**
   - קובץ `/data/system/device_owner_2.xml` הוא בהרשאת `600 system:system` (`grep` מ-`adb shell` רגיל נכשל). האימות לאחר אתחול מתבצע דרך `dumpsys device_policy`.

### ג. שימוש במסלול המקבילי (`:gateopener` + `provision_parallel.ps1`)
1. **מודול `:gateopener` (`fig-helper.apk`, ~14.1 KB, `com.fig.helper`):**
   - נבנה ללא תלויות חיצוניות (`Pure Android SDK`), נפתח ורץ אוטומטית ללא לחיצות: עוצר ומשבית את `com.fig.filemanager`, מוחק מתקינים מ-`Download`/`bluetooth`, מסיר את `/system/app/file-manager-*` ו-`/system/priv-app/FlashUpdater`, מנקה `device_owner_2.xml` ו-`0.xml`, פותח `persist.fig.adb.disabled=0` + `mtp,adb`, ומאתחל.
   - בנייה (JDK 17 מ-`C:\Users\זוסמן\.jdks\jbr-17.0.14`):
     ```powershell
     $env:JAVA_HOME = 'C:\Users\זוסמן\.jdks\jbr-17.0.14'
     .\gradlew.bat :gateopener:assembleRelease --no-daemon
     Copy-Item gateopener\build\outputs\apk\release\gateopener-release.apk fig-helper.apk -Force
     ```
2. **סקריפט המחשב המקבילי (`provision_parallel.ps1`):**
   - תומך בעד `20` מכשירים במקביל (`RunspacePool`), שומר לוג נפרד לכל מכשיר תחת `logs\`, ומטפל אוטומטית בכל המצבים (מכשיר שעבר `fig-helper.apk`, מכשיר אחרי איפוס עם או בלי `com.fig.service`, מכשיר מוכן, והמשך לאחר ניתוק).
   - צורב את `flash\build\outputs\apk\release\flash-release.apk` (או `app\src\main\assets\flash-new.apk`) אל `/system/app/FlashUpdater/FlashUpdater.apk` עם `Device Owner` ומשאיר `ADB` פתוח:
     ```powershell
     .\provision_parallel.ps1         # הרצה חד-פעמית על כל המכשירים המחוברים
     .\provision_parallel.ps1 -Watch  # מצב האזנה רציפה לחיבור מכשירים חדשים
     ```
