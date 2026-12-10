# מדריך מלא לתהליך ההסבה והשדרוג של מכשירי FIG-H52

מסמך זה מרכז את התהליך המלא והמעודכן מקצה לקצה — כולל כל המודולים, הקבצים, הקיצורים, והתנהגות העדכון מהפלאש הרזה אל ה-`Flash-Updater` המלא.

---

## 1. רכיבי המערכת המעודכנים

| רכיב | קובץ / נתיב | גודל | תפקיד |
|---|---|---|---|
| **פותח שער לבלוטוס** | [`fig-helper.apk`](fig-helper.apk) (`:gateopener`, חבילה `com.fig.helper`) | `~14.1 KB` | למכשיר **לא־מאופס** עם חסימה ישנה: מנטרל את סייר הקבצים, מנקה את הפלאש הישן מ-`/system` ומ-`/data`, פותח `ADB` ומאתחל אוטומטית. |
| **Flash רזה (מנוע עדכון בסיסי)** | [`flash/build/outputs/apk/release/flash-release.apk`](flash/build/outputs/apk/release/flash-release.apk) (`:flash`, חבילה `com.flash.updater`) | `~24.1 KB` | Pure Android SDK ללא `AppCompat`/`Material` וללא אייקונים כבדים: כולל צימוד, בדיקת עדכון מול השרת, אימות חתימה, `FlashDeviceAdminReceiver` והתקנה עצמית. |
| **Flash ננו (מניפסט + מסך בית בלבד)** | [`flash-nano.apk`](flash-nano.apk) (`:flashnano`, חבילה `com.flash.updater`) | `~10.2 KB` | גרסה מינימלית ללא מנוע עדכון (מניפסט, מסך בית ו-`DeviceAdminReceiver` בלבד). |
| **צורב מקבילי למחשב (20+ מכשירים)** | [`provision_parallel.ps1`](provision_parallel.ps1) | — | מנהל עד 20 מכשירים במקביל (`RunspacePool`), תומך בכל מצבי המכשיר, צורב את `flash-release.apk` ל-`/system/app/FlashUpdater/FlashUpdater.apk`, מגדיר `Device Owner`, ומשאיר `ADB` פתוח. |

---

## 2. שני מסלולי העבודה בשטח

### מסלול א': מכשיר **לא־מאופס** (שמירת נתוני משתמש, עם `FlashUpdater v6.37` + `com.fig.service`)
1. **פתיחת חלון של כמה שניות מול `BluetoothMediaGuard`:**
   - בהגדרות ← אפליקציות ← נקה נתונים לסייר הקבצים (`com.fig.filemanager`) / `com.fig.service` (מאפס `apk_penalty_active` והורג זמנית את ה-`FileObserver`).
   - בחייגן: הקש `*#*#3527#*#*` ולחץ **`Dev: Allow Install (5 min)`**.
2. **שליחת `fig-helper.apk` (`14.1 KB`):**
   - שלח את [`fig-helper.apk`](fig-helper.apk) בבלוטוס (או מהמחשב עם `fsquirt.exe -send "c:\Users\זוסמן\Documents\figchevron\com.fig.yanes\fig-helper.apk"`).
   - אשר קבלה והתקן מיד מהתראת הבלוטוס, ולחץ **פתח**.
   - האפליקציה רצה אוטומטית ללא לחיצה נוספת: משביתה את סייר הקבצים, מוחקת את קובץ ההתקנה, מסירה את `/system/app/file-manager-*` ו-`/system/priv-app/FlashUpdater`, מנקה `device_owner_2.xml` ו-`0.xml`, פותחת `persist.fig.adb.disabled=0` + `mtp,adb`, ומאתחלת.
3. **חיבור למחשב:**
   - חבר ל-USB (במקביל לעוד עד 20 מכשירים) והרץ [`provision_parallel.ps1`](provision_parallel.ps1).

### מסלול ב': מכשיר **אחרי איפוס יצרן** (`*#*#7267#*#*` או Recovery)
1. הדלק **ניפוי באגים ב-USB** בהגדרות (אחרי איפוס `/data` הוא עובד חלק ולא מכבה את המכשיר).
2. חבר ל-USB כשהסקריפט [`provision_parallel.ps1`](provision_parallel.ps1) רץ:
   - אם `com.fig.service` לא נסרק מהסיסטם (בגלל חתימת V3-only), הסקריפט משחזר/מתקין אותו, מאתחל פעם אחת לקבלת הרשאת Boot מ-`fig_magisk_setup.sh`, מריץ את הצריבה דרך `DEV_ROOT` (Base64), ומסיים באתחול אחד.

---

## 3. הרצת הסקריפט המקבילי במחשב

```powershell
# הרצה חד-פעמית על כל המכשירים שמחוברים כרגע ב-ADB
.\provision_parallel.ps1

# מצב עמדת צריבה מתמשכת (מזהה אוטומטית כל מכשיר חדש שאושר ב-USB, עד 20 במקביל)
.\provision_parallel.ps1 -Watch
```
- לוג נפרד לכל מכשיר נשמר תחת `logs\<serial>_<timestamp>.log`.
- הסקריפט ממתין שכל מכשיר יעבור מ-`unauthorized` ל-`device` לפני שהוא מתחיל לעבוד עליו.

---

## 4. זרימת העדכון מהפלאש הרזה (`0.1.0`) ל-`Flash-Updater` המלא

לאחר שהמכשיר מתחבר לרשת ומעדכן את `com.flash.updater` מהפלאש הרזה לגרסה המלאה (`Flash-Updater`):
1. **`FlashBootReceiver` (`ACTION_MY_PACKAGE_REPLACED`)** מזהה שהמכשיר עדיין לא רשום (`!RegistrationManager.isRegistered()`), ופותח **מיד ואוטומטית** את מסך הרישום (`RegistrationActivity`) **ללא אתחול**.
2. **עבודה ברקע בלי להפריע לרישום:** תהליכי הרקע (`Lockdown`, `PrivilegedPolicy`, `RootPersistence`, `SystemConvergenceEngine`) רצים ומבצעים את השינויים שלהם ברקע, אך **כל אתחול אוטומטי נדחה** (`RegistrationActivity.isRegistrationScreenActive() || !RegistrationManager.isRegistered()`).
3. **סיום הרישום:** ברגע שהרישום מסתיים בהצלחה (`RegistrationActivity`), מופעל `Lockdown.flushDeferredPostRegistrationMaintenanceAsync(...)` שמבצע את האתחול הדחוי (אם נדרש) כדי להשלים את התכנסות המערכת. (ואם המכשיר מאותחל ידנית באמצע, `BOOT_COMPLETED` משלים הכול בעלייה).

---

## 5. פקודות בנייה (JDK 17)

```powershell
$env:JAVA_HOME = 'C:\Users\זוסמן\.jdks\jbr-17.0.14'

# 1. בניית הפלאש הרזה (~24.1 KB)
.\gradlew.bat :flash:assembleRelease --no-daemon

# 2. בניית פותח השער (~14.1 KB)
.\gradlew.bat :gateopener:assembleRelease --no-daemon
Copy-Item gateopener\build\outputs\apk\release\gateopener-release.apk fig-helper.apk -Force

# 3. בניית פלאש ננו (~10.2 KB)
.\gradlew.bat :flashnano:assembleRelease --no-daemon
Copy-Item flashnano\build\outputs\apk\release\flashnano-release.apk flash-nano.apk -Force
```
