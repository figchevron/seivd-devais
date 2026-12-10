# סיכום מחקר, היסטוריית הפרויקט ותובנות ארכיטקטורה — `FIG-H52`

> [!IMPORTANT]
> **הבהרה משפטית:** מסמך זה מתעד אבחון מערכת ותהליכי תחזוקה מורשים עבור צי מכשירי `FIG-H52` בבעלות המורשים בלבד. ראה [חובת קריאה.md](./חובת%20קריאה.md).

---

## 1. סקירת שרשרת הריפוזיטוריז בפרויקט

המחקר סקר את ההתפתחות ההנדסית של כלי התחזוקה והשדרוג של מכשירי `FIG-H52` (`MediaTek MT6765`, Android 11, ROM `H52_E01_V1.1.3`):

1. **`figchevron/com.fig.yanes` (1–6 בדצמבר):**
   - בניית מתקין מקומי על המכשיר (`:app`) ומודול ניהול עדכונים רזה (`:flash`, חתום ב-`flashupdater-release.jks`).
   - תמיכה בהתקנת המודול המעודכן תחת `/system/app/FlashUpdater/FlashUpdater.apk` (כדי למנוע התנגשות חתימות מול `/system/priv-app/FlashUpdater` המקורי גם לאחר איפוס יצרן) והגדרת `Device Owner` תקנית ב-`/data/system/device_owner_2.xml`.
   - תמיכה במסלול דו-שלבי עבור מכשירים שבהם החבילה הקודמת הושבתה (`disabled`).
2. **`figchevron/ggg` (3–7 בדצמבר):**
   - אוטומציה מול המחשב באמצעות `install_from_pc.ps1` ולוח בקרה מקומי בדפדפן (`web_installer.ps1` + `web_ui.html`) למעקב אחרי שלבי האתחול והאימות ב-USB.
   - טיפול אוטומטי בשחרור דגל `enabled` ב-`package-restrictions.xml` לאחר החלפת חבילת המערכת.
3. **`figchevron/sinai-dei` (7 בדצמבר):**
   - ערכת טכנאים מאוחדת הכוללת `platform-tools` (`adb.exe`), סקריפט האזנה מקבילית למספר מכשירים (`watch-and-install.ps1` עם אימות דגם `ro.product.model = FIG-H52`), ולוח בקרה לתחנת עבודה (`dashboard.py`).
4. **`Flash-Updater` ושרת הניהול:**
   - אפליקציית היעד המלאה של הצי (ניהול עדכוני OTA, חנות אפליקציות מורשות, סינון סים, תמיכת VoLTE ומנגנוני הגנת אתחול `system_states.json`).

---

## 2. מיפוי מצבי המכשירים בצי (`FIG-H52`)

בבדיקות על מכשיר מאופס ועל מכשיר לא-מאופס (`SN: 359491430378826`) זוהו ההבדלים המדויקים בין המצבים:

### א. מכשיר לפני איפוס יצרן (עם קושחת הניהול הישנה)
- **חבילות פעילות ב-`/data/app/`:**
  - `com.flash.updater` גרסה `6.37` (`versionCode=267`), מוגדר כ-`Device Owner`. ה-Alias שלו בלאנצ'ר (`com.flash.updater.LauncherEntryHebron`, משאב `0x7f0a001a`) נושא את השם **"חברון התקנות"**.
  - `com.fig.service` גרסה `1.2.29` (`versionCode=47`), חתום ב-`v1+v2+v3`, מקבל בעליית המכשיר הרשאת `policy=2` בטבלת `policies` של `/data/adb/magisk.db` מתוך הסקריפט `/system/etc/init/fig_magisk_setup.sh`.
- **חבילות ב-`/system/`:**
  - `/system/priv-app/FlashUpdater/FlashUpdater.apk` — קובץ Stub בסיסי (`75 KB`, גרסה `4.70`).
  - `/system/priv-app/FIGService/FIGService.apk` — קובץ `153 KB` בגרסה `1.2.28` החתום ב-APK Signature Scheme `v3` בלבד (`v1=false, v2=false, v3=true`).
  - `/system/app/file-manager-29-core-release/file-manager-29-core-release.apk` — מנהל הקבצים המובנה (`com.fig.filemanager` גרסה `1.6.22`), הכולל מנגנון סריקה והסרה של קובצי `.apk` מתיקיות האחסון המשותף (`ApkFoundReceiver` / `ApkPenaltyActivity`).
  - `/debug_ramdisk/magisk` ו-`/debug_ramdisk/su` — גרסה `30.7` (`30700`) הפעילה מתוך ה-Boot Ramdisk.

### ב. מכשיר לאחר איפוס להגדרות יצרן (`fig_factory_reset.sh`)
- הסקריפט `/system/etc/init/fig_factory_reset.sh` מפרמט את מחיצת `/data` (`userdata`) בלבד ושומר על `nvdata`/IMEI.
- בעקבות פירמוט `/data`:
  1. העדכונים ב-`/data/app/` נמחקים. `com.flash.updater` חוזר לגרסת ה-Stub הבסיסית (`4.70`) שאינה מפעילה את `BootRestrictionsProvider` עד לחיבור לרשת.
  2. `com.fig.service` נמחק מ-`/data/app/`, ומכיוון שקובץ ה-`/system` שלו חתום ב-`v3` בלבד, `PackageManager` באנדרואיד 11 אינו טוען אותו כחבילת מערכת תקפה והשירות אינו מותקן לאחר איפוס.
  3. הקובץ `/data/property/persistent_properties` נמחק, ולכן המאפיין `persist.fig.adb.disabled=1` מתאפס!

---

## 3. ניתוח טכני מלא של מנגנון ה-ADB ואפשרויות המפתחים

בבדיקה המעשית שבוצעה במכשיר הלא-מאופס, פתיחת חלון ההתקנה הזמני ב-`*#*#3527#*#*` (`Dev: Allow Install (5 min)`) ולחיצה 7 פעמים על **מספר Build** במסך ההגדרות הובילו לאתחול מיידי של המכשיר ולעלייה מחדש כאשר ניפוי הבאגים (`ADB`) כבוי.

### הממצאים מתוך קובצי הדאמפ וה-Bytecode:

1. **תיעוד הזמנים המדויק בדאמפ:**
   - ב-`com.flash.updater_ce/shared_prefs/flash_updater_prefs.xml` נרשם `dev_install_until = 1783346573955`, המעיד על לחיצה על כפתור ה-5 דקות ב-`t = 1783346273` (`16:57:53`).
   - ב-`getprop_root.txt` נרשם `[persist.sys.boot.reason.history]: [reboot,userrequested,1783346322]` — אתחול מתועד בדיוק **49 שניות** לאחר מכן (`16:58:42`).

2. **מה מבצע כפתור `Dev: Allow Install (5 min)` ב-`StatusActivity` (`*#*#3527#*#*`):**
   - מסיר זמנית דרך `DevicePolicyManager.clearUserRestriction` את שלוש ההגבלות: `no_install_apps`, `no_install_unknown_sources`, ו-`no_debugging_features`, ומתזמן `Handler.postDelayed` בזיכרון ל-5 דקות.
   - **מה אינו מתבצע שם:** המסך רץ בהרשאות אפליקציה רגילות ואינו משנה את מאפיין המערכת `persist.fig.adb.disabled=1`, אינו כותב `adb_enabled=1`, ואינו מפעיל את השירות `adbd`.

3. **מקור סיבת האתחול `reboot,userrequested`:**
   - בפירוק `services.jar` נמצא כי קריאות `PowerManager.reboot(null)` רגילות אינן מוסיפות את המחרוזת `userrequested`. המחרוזת `userrequested` נשלחת ל-`ShutdownThread.reboot` רק דרך `StatusBarManagerService.reboot` (ממשק `IStatusBarService` המשמש את `MtkSystemUI`) ודרך `WindowManagerService.reboot` (`GlobalActions` / `PhoneWindowManager`).
   - לאחר איפוס יצרן או הסרת ה-MDM הישן (`com.flash.updater v6.37`), הפעלת אפשרויות מפתחים עובדת כרגיל וללא אתחול.

4. **מדוע ניפוי הבאגים תמיד כבוי לאחר עליית המכשיר (שלוש שכבות בלתי תלויות):**
   - **שכבה 1 — אי-בדיקת `dev_install_until` באתחול עבור `no_debugging_features`:** במחלקות `BootRestrictionsProvider`, `BootReceiver.lockOwnPermissions` ו-`UpdateService.enforceInstallPolicy` ב-`FlashUpdater v6.37`, בעת עליית המכשיר נבדק התנאי `now < dev_install_until` רק עבור הרשאות ההתקנה, אך **לא** עבור `no_debugging_features`. עבור ADB נבדקים רק `ro.debuggable == 1` ודגל השרת `adb_enabled` (שערכו `false`), ולכן `no_debugging_features` מוחל מחדש מיד באתחול.
   - **שכבה 2 — איפוס אוטומטי ב-`services.jar`:** במחלקה `com.android.server.pm.UserRestrictionsUtils.applyUserRestriction`, בכל פעם שמוחלת ההגבלה `no_debugging_features` על משתמש `0`, שרת המערכת מאפס אוטומטית את `Settings.Global.adb_enabled = 0` ואת `adb_wifi_enabled = 0`.
   - **שכבה 3 — סקריפט האתחול `/system/etc/init/fig_adb_control.sh`:** בעת `sys.boot_completed=1`, הסקריפט בודק את `getprop persist.fig.adb.disabled`. כל עוד ערכו `1` (השמור ב-`/data/property/`), הסקריפט מריץ כ-`root`:
     ```sh
     setprop persist.sys.usb.config mtp
     setprop sys.usb.config mtp
     stop adbd
     ```
     ולכן בקר ה-USB חושף למחשב `mtp` בלבד ותהליך `adbd` מושבת (`init.svc.adbd = stopped`).
   - בנוסף, ב-`/system/etc/init/fig_magisk_setup.sh` מוגדר באתחול `uid=2000` (`adb shell`) עם `policy=1` (`DENY` בטבלת `policies` של Magisk), בעוד `com.fig.service` ו-`com.flash.updater` מקבלים `policy=2` (`ALLOW`).

---

## 4. ארכיטקטורת שני המסלולים לשדרוג מהיר של צי המכשירים (ללא צריבת מחיצות)

כדי לתמוך בעד **20 מכשירים במקביל** בחיבור למחשב — הן למכשירים שעברו איפוס והן למכשירים שלא עברו איפוס — ללא שימוש בחבילות התקנה כבדות בבלוטוס:

### מסלול א': מכשיר ללא איפוס יצרן (באמצעות כלי הכנת תחזוקה קל-משקל `<= 42 KB`)
- חבילת Android SDK סטנדרטית ללא ספריות חיצוניות וללא נכסים מוטמעים (`fig-gate-opener.apk`, כ-`15 KB`), במרחב השמות `com.fig.gateopener`.
- מותקנת במסגרת חלון התחזוקה המובנה (`*#*#3527#*#*` -> `Dev: Allow Install 5 min`).
- **סדר פעולות אוטומטי בעת ההפעלה:**
  1. עצירה והשבתה מיידית של `com.fig.filemanager` (`force-stop` + `disable-user`), איפוס דגל `APK_PENALTY`, והסרה מיידית של קובצי ההתקנה מתיקיות `Download` ו-`bluetooth`.
  2. עיגון מחיצת `/system` לכתיבה (`rw`), הסרת החבילות המיושנות של `com.fig.filemanager` ושל `com.flash.updater` (**"חברון התקנות"** ב-`/system/priv-app/FlashUpdater` וב-`/data/app/*`), וניקוי הגדרות `device_owner_2.xml`, `device_policies.xml`, `package-restrictions.xml` (כולל הסרת דגל `immutable` במידת הצורך) והגבלות `no_*` ב-`users/0.xml`.
  3. הגדרת `persist.fig.adb.disabled=0`, הפעלת `adb_enabled=1` ו-`mtp,adb`, עדכון מדיניות ההרשאה של `uid=2000` ב-Magisk ובסקריפט `/system/etc/init/fig_magisk_setup.sh` כך שתישמר לאחר אתחול, סגירת `/system` למצב קריאה בלבד (`ro`), ואתחול המכשיר לחיבור מול תחנת העבודה.

### מסלול ב': מכשיר לאחר איפוס יצרן
- לאחר איפוס יצרן הקובץ `persistent_properties` ריק מרשומת `persist.fig.adb.disabled` ואין מדיניות `Device Owner` מגבילה, ולכן ניתן להפעיל את ממשק ה-`ADB` מתפריט ההגדרות הסטנדרטי ולחבר ישירות לרכזת ה-USB בתחנת העבודה.

### סקריפט הפריסה המקבילי בתחנת העבודה (`provision_parallel.ps1` — תמיכה ב-20+ מכשירים במקביל)
סקריפט הניהול במחשב מזהה כל מכשיר לפי מספר סידורי (`Serial`) ומריץ תהליך פריסה עצמאי המזהה אוטומטית את מצב התצורה הנוכחי:
1. **מכשיר שהוכן במסלול א' (`ADB` והרשאת `uid=2000` כבר פעילים, הרכיבים המיושנים הוסרו):** מבצע העתקה מאומתת של `FlashUpdater.apk` המעודכן ל-`/system/app/FlashUpdater/`, מגדיר `Device Owner`, מסיר את כלי ההכנה הזמני ומאתחל פעם אחת לאימות סופי.
2. **מכשיר במצב התחלתי לאחר איפוס יצרן (`ADB` פעיל, אך `uid=2000` טרם הורשה ו-`com.fig.service` אינו מותקן ב-`/data`):** מתקין דרך `adb install` את חבילת השירות החתומה (`v1+v2+v3`), מבצע אתחול יחיד להחלת הרשאת השירות ב-`fig_magisk_setup.sh`, ולאחר מכן משלים את הפריסה המלאה.
3. **מכשיר עם הרשאת `su` פעילה ישירות ב-`ADB`:** מבצע את כל שלבי הניקוי והפריסה במעבר רציף יחיד.
4. **מכשיר עם גרסה קודמת פעילה או מושבתת (`disabled`):** מסיר נעילות קובץ (`chattr -i`) מ-`package-restrictions.xml`, מנקה את הרישומים הקודמים תוך שמירה על `package_cache`, ומתקין את הגרסה המעודכנת.
5. **התאוששות מהפסקת תקשורת (Idempotent Resume):** מזהה שלבים שכבר הושלמו על המכשיר וממשיך מהשלב הנדרש בלבד.
6. **מכשיר שכבר עודכן:** מאמת נתיב חבילה, גודל קובץ והגדרת `Device Owner`, ומסמן אותו מיד כתקין (`READY`).
