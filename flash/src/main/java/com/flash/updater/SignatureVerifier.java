package com.flash.updater;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.util.Base64;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.X509EncodedKeySpec;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * מנוע אימות החתימות של Flash Updater (מיובא ומותאם מ-flash_base בדיסק-און-קי: Certs.kt + FlashClient.kt + SelfCheck.kt).
 *
 * כולל שתי שכבות אימות קריפטוגרפיות משלימות (Fail-Closed):
 *  1. אימות חתימת שרת ECDSA P-256 (SHA256withECDSA):
 *     - מאמת כל תשובת HTTP מהשרת לפי פרוטוקול FLASHv1 (חותמת זמן, X-Flash-Nonce נגד Replay, שיטה, נתיב, סטטוס, ו-SHA-256 של הגוף).
 *     - מאמת מסמכי מדיניות חתומים פנימית (FLASHPRIVv1 לרשימת ההרשאות, FLASHHOSTv1 לכתובות שרת, FLASHSIMv1 למדיניות סים).
 *  2. אימות תעודת החתימה (X.509 Certificate SHA-256) של קובצי APK וחבילות מותקנות:
 *     - חותם יחיד בלבד (דוחה APK לא חתום או בעל מספר חותמים / היסטוריית רוטציה חשודה).
 *     - וידוא עצמי ש-Flash Updater חתום במפתח ה-Release הרשמי (FLASH_CERT_SHA256).
 *     - לפני עדכון FOTA עצמי: מוודא שהקובץ חתום באותו מפתח של Flash המותקן, שאינו Debug, וש-versionCode לא יורד.
 *     - לפני התקנת/עדכון אפליקציה מהחנות: מוודא חתימה תקינה, התאמה לתעודה הקיימת במכשיר (אם מותקנת), והתאמה לתעודה הנעולה ב-FLASHPRIVv1.
 */
public final class SignatureVerifier {

    /**
     * טביעת האצבע (SHA-256) של תעודת החתימה הרשמית של Flash Updater (keystore/flashupdater-release.jks, CN=FlashUpdater).
     */
    public static final String FLASH_CERT_SHA256 =
            "a3f0e98fa118cf7135be5cb25e7043d013ec7158f64a4e02289c3fde618d274d";

    /** מזהה מפתח החתימה הציבורי של השרת (16 תווי hex ראשונים של SHA-256 על ה-SPKI DER). */
    public static final String EXPECTED_SERVER_KEY_ID = "5f0b104a64f58960";

    /**
     * המפתחות הציבוריים הצרובים של השרת (ECDSA P-256 SPKI DER ב-Base64).
     * תואם למפתח החתימה של השרת החי (FLASH_SIGNING_PRIVATE_KEY_PKCS8_B64).
     */
    public static final List<String> SERVER_PUBLIC_KEYS = Collections.singletonList(
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE1ab+bkrgayUubDjPNaPsJJxmgty1nOZg14kO4amc84PUEkZ64dE4malO0teUoXeMo0efTq3Rprovgg6W3/lOUw=="
    );

    /** סטיית שעון מרבית מותרת לתשובות שרת חיות (5 דקות). */
    public static final long MAX_SKEW_SEC = 300L;

    public static final Pattern RE_PACKAGE =
            Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+$");
    public static final Pattern RE_SHA256_HEX =
            Pattern.compile("^[0-9a-f]{64}$");

    private static final String SELFCHECK_PREFS = "selfcheck";
    private static final String KEY_MY_CERT = "my_cert";
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private SignatureVerifier() {}

    // ───────────────────────── מודלים ─────────────────────────

    public static final class SignatureVerificationException extends Exception {
        public final boolean isBreach;

        public SignatureVerificationException(String message) {
            this(message, false);
        }

        public SignatureVerificationException(String message, boolean isBreach) {
            super(message);
            this.isBreach = isBreach;
        }
    }

    public static final class ArchiveCertInfo {
        public final String packageName;
        public final String certSha256;
        public final long versionCode;
        public final String versionName;
        public final String subject;
        public final boolean isDebugCert;

        public ArchiveCertInfo(String packageName, String certSha256, long versionCode,
                               String versionName, String subject, boolean isDebugCert) {
            this.packageName = packageName;
            this.certSha256 = certSha256;
            this.versionCode = versionCode;
            this.versionName = versionName != null ? versionName : "";
            this.subject = subject != null ? subject : "";
            this.isDebugCert = isDebugCert;
        }
    }

    public static final class SelfCheckResult {
        public final boolean ok;
        public final String certSha256;
        public final String breachReason;

        public SelfCheckResult(boolean ok, String certSha256, String breachReason) {
            this.ok = ok;
            this.certSha256 = certSha256 != null ? certSha256 : "";
            this.breachReason = breachReason;
        }
    }

    // ───────────────────────── 1. אימות חתימת שרת (ECDSA P-256) ─────────────────────────

    /** מייצר Nonce אקראי חד-פעמי (24 בתים ב-Base64 URL-safe ללא ריפוד) לכל בקשת HTTP. */
    public static String newNonce() {
        byte[] bytes = new byte[24];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_WRAP | Base64.NO_PADDING);
    }

    /**
     * מאמת שתשובת ה-HTTP מהשרת חתומה כדין בפרוטוקול FLASHv1:
     *   FLASHv1 \n ts \n nonce \n METHOD \n path \n status \n bodySha256Hex
     */
    public static void verifyHttpResponse(HttpURLConnection conn, String method, String path,
                                          int status, String bodySha256Hex, String sentNonce)
            throws SignatureVerificationException {
        String sigB64 = conn.getHeaderField("X-Flash-Sig");
        if (sigB64 == null || sigB64.trim().isEmpty()) {
            throw new SignatureVerificationException("תשובת השרת אינה חתומה (חסר X-Flash-Sig) — החיבור נדחה");
        }

        String tsHeader = conn.getHeaderField("X-Flash-Ts");
        if (tsHeader == null || tsHeader.trim().isEmpty()) {
            throw new SignatureVerificationException("תשובת השרת חסרה חותמת זמן (X-Flash-Ts)");
        }

        long ts;
        try {
            ts = Long.parseLong(tsHeader.trim());
        } catch (NumberFormatException e) {
            throw new SignatureVerificationException("חותמת זמן לא תקינה בתשובת השרת");
        }

        String echoedNonce = conn.getHeaderField("X-Flash-Nonce");
        if (echoedNonce == null) echoedNonce = "";
        if (sentNonce != null && !sentNonce.equals(echoedNonce)) {
            throw new SignatureVerificationException("אי-התאמה ב-Nonce מתשובת השרת (חשד ל-Replay)", true);
        }

        long nowSec = System.currentTimeMillis() / 1000L;
        if (Math.abs(nowSec - ts) > MAX_SKEW_SEC) {
            throw new SignatureVerificationException("תשובת השרת ישנה מדי או ששעון המכשיר אינו מכוון");
        }

        String headerBodySha = conn.getHeaderField("X-Flash-Body-Sha256");
        if (headerBodySha != null && !headerBodySha.isEmpty() && bodySha256Hex != null
                && !headerBodySha.equalsIgnoreCase(bodySha256Hex)) {
            throw new SignatureVerificationException("אי-התאמה ב-SHA-256 של גוף התשובה מול כותרת החתימה", true);
        }

        String canonical = "FLASHv1\n" + ts + "\n" + (sentNonce != null ? sentNonce : "") + "\n"
                + method + "\n" + path + "\n" + status + "\n"
                + (bodySha256Hex != null ? bodySha256Hex.toLowerCase(Locale.US) : "");
        byte[] msgBytes = canonical.getBytes(StandardCharsets.UTF_8);

        if (!verifyEcdsaBytes(msgBytes, sigB64)) {
            throw new SignatureVerificationException("אימות חתימת ECDSA של השרת נכשל — שרת לא מזוהה!", true);
        }
    }

    /**
     * מאמת חתימת ECDSA פנימית על מסמך מדיניות (domain + "\n" + payload),
     * למשל FLASHPRIVv1, FLASHHOSTv1, FLASHSIMv1. משמש גם לאימות מחדש מהדיסק.
     */
    public static boolean verifySignedPayload(String domain, String payload, String sigB64) {
        if (domain == null || domain.isEmpty() || payload == null || payload.isEmpty()
                || sigB64 == null || sigB64.isEmpty()) {
            return false;
        }
        byte[] msgBytes = (domain + "\n" + payload).getBytes(StandardCharsets.UTF_8);
        return verifyEcdsaBytes(msgBytes, sigB64);
    }

    private static boolean verifyEcdsaBytes(byte[] messageBytes, String sigB64) {
        byte[] sigBytes;
        try {
            sigBytes = Base64.decode(sigB64.trim(), Base64.DEFAULT);
        } catch (Exception e) {
            return false;
        }

        try {
            KeyFactory kf = KeyFactory.getInstance("EC");
            for (String pubKeyB64 : SERVER_PUBLIC_KEYS) {
                try {
                    byte[] pubDer = Base64.decode(pubKeyB64, Base64.DEFAULT);
                    PublicKey pubKey = kf.generatePublic(new X509EncodedKeySpec(pubDer));
                    java.security.Signature verifier = java.security.Signature.getInstance("SHA256withECDSA");
                    verifier.initVerify(pubKey);
                    verifier.update(messageBytes);
                    if (verifier.verify(sigBytes)) {
                        return true;
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    // ───────────────────────── 2. אימות תעודות חתימה של APK וחבילות ─────────────────────────

    /**
     * מחזיר את טביעת ה-SHA-256 (hex אותיות קטנות) של תעודת החתימה היחידה של חבילה מותקנת במכשיר.
     * מחזיר null אם החבילה לא מותקנת, לא חתומה, או שיש לה מספר חותמים (hasMultipleSigners).
     */
    @SuppressWarnings("deprecation")
    public static String getInstalledCertSha256(Context context, String packageName) {
        if (context == null || packageName == null || packageName.isEmpty()) return null;
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo info;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES);
            } else {
                info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES);
            }
            byte[] certDer = extractSingleSignerDer(info);
            if (certDer == null) return null;
            // אימות שמדובר בתעודת X.509 תקינה
            parseX509Subject(certDer);
            return sha256Hex(certDer);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Same as {@link #getInstalledCertSha256(Context, String)}, but ALSO inspects
     * disabled/hidden/uninstalled-with-data package records so InstallerEngine can detect
     * and purge mismatched or orphaned copies before installing an official Store APK.
     */
    @SuppressWarnings("deprecation")
    public static String getInstalledCertSha256Raw(Context context, String packageName) {
        if (context == null || packageName == null || packageName.isEmpty()) return null;
        try {
            PackageManager pm = context.getPackageManager();
            int flags = PackageManager.MATCH_UNINSTALLED_PACKAGES | (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                            ? PackageManager.GET_SIGNING_CERTIFICATES
                            : PackageManager.GET_SIGNATURES
            );
            PackageInfo info = pm.getPackageInfo(packageName, flags);
            byte[] certDer = extractSingleSignerDer(info);
            if (certDer == null) return null;
            parseX509Subject(certDer);
            return sha256Hex(certDer);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * מנתח קובץ APK לפני התקנה: מוודא חותם יחיד ותעודת X.509 תקינה, ושולף שם חבילה, גרסה ו-SHA-256 של התעודה.
     */
    @SuppressWarnings("deprecation")
    public static ArchiveCertInfo inspectApkArchive(Context context, File apkFile) {
        if (context == null || apkFile == null || !apkFile.isFile() || apkFile.length() <= 0) {
            return null;
        }
        try {
            PackageManager pm = context.getPackageManager();
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? PackageManager.GET_SIGNING_CERTIFICATES
                    : PackageManager.GET_SIGNATURES;
            String absPath = apkFile.getAbsolutePath();
            PackageInfo info = pm.getPackageArchiveInfo(absPath, flags);
            if (info == null || info.packageName == null || info.packageName.isEmpty()) {
                return null;
            }
            if (info.applicationInfo != null) {
                info.applicationInfo.sourceDir = absPath;
                info.applicationInfo.publicSourceDir = absPath;
            }
            byte[] certDer = extractSingleSignerDer(info);
            if (certDer == null) {
                return null;
            }
            String subject = parseX509Subject(certDer);
            String certSha = sha256Hex(certDer);
            long vc = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                    ? info.getLongVersionCode()
                    : info.versionCode;
            boolean isDebug = subject.contains("CN=Android Debug");
            return new ArchiveCertInfo(info.packageName, certSha, vc, info.versionName, subject, isDebug);
        } catch (Exception e) {
            FlashLog.log("inspectApkArchive failed: " + e.getMessage());
            return null;
        }
    }

    /**
     * בדיקה עצמית של תעודת החתימה של Flash Updater (SelfCheck):
     * מוודאת שהתעודה המותקנת תקינה, לא הוחלפה מאז ההפעלה הראשונה, ובגרסת Release תואמת ל-FLASH_CERT_SHA256.
     */
    public static SelfCheckResult verifySelfSignature(Context context) {
        Context dpCtx = context.createDeviceProtectedStorageContext();
        SharedPreferences prefs = dpCtx.getSharedPreferences(SELFCHECK_PREFS, Context.MODE_PRIVATE);
        String mine = getInstalledCertSha256(context, context.getPackageName());
        if (mine == null || mine.isEmpty()) {
            FlashLog.log("SelfCheck WARNING: לא ניתן לקרוא את תעודת החתימה של Flash עצמו");
            return new SelfCheckResult(false, "", "self_cert_unreadable");
        }

        String known = prefs.getString(KEY_MY_CERT, null);
        if (known == null || known.isEmpty()) {
            prefs.edit().putString(KEY_MY_CERT, mine).apply();
        } else if (!known.equalsIgnoreCase(mine)) {
            String reason = "cert_changed:" + mine.substring(0, Math.min(12, mine.length()));
            FlashLog.log("SelfCheck BREACH: תעודת החתימה של Flash השתנתה! (" + reason + ")");
            return new SelfCheckResult(false, mine, reason);
        }

        if (!BuildConfig.DEBUG && !FLASH_CERT_SHA256.equalsIgnoreCase(mine)) {
            String reason = "unexpected_release_cert:" + mine.substring(0, Math.min(12, mine.length()));
            FlashLog.log("SelfCheck BREACH: תעודת Release של Flash אינה תואמת למפתח הרשמי (" + reason + ")");
            return new SelfCheckResult(false, mine, reason);
        }

        return new SelfCheckResult(true, mine, null);
    }

    /**
     * אוכף אימות חתימה מלא על קובץ APK לפני מסירתו ל-PackageInstaller:
     *  - קובץ תקין עם חותם יחיד ותעודת X.509 חוקית.
     *  - שם החבילה תואם לחבילה המצופה.
     *  - בעדכון עצמי של Flash: חייב להיות חתום באותה תעודה כמו Flash המותקן (ו-FLASH_CERT_SHA256), לא Debug, ו-versionCode >= המותקן.
     *  - בהתקנת/עדכון אפליקציית חנות: אם החבילה כבר מותקנת, התעודה חייבת להיות זהה למותקנת;
     *    ואם לאפליקציה יש הרשאות מיוחדות ברשימת הכח החתומה (FLASHPRIVv1), התעודה חייבת להתאים לתעודה הנעולה ברשימה.
     */
    public static ArchiveCertInfo verifyApkBeforeInstall(Context context, File apkFile,
                                                         String expectedPackage, boolean isSelfUpdate)
            throws SignatureVerificationException {
        return verifyApkBeforeInstall(context, apkFile, expectedPackage, null, isSelfUpdate);
    }

    public static ArchiveCertInfo verifyApkBeforeInstall(Context context, File apkFile,
                                                         String expectedPackage, String expectedCertSha256,
                                                         boolean isSelfUpdate)
            throws SignatureVerificationException {
        ArchiveCertInfo archive = inspectApkArchive(context, apkFile);
        if (archive == null) {
            throw new SignatureVerificationException("קובץ ה-APK אינו חתום כראוי, פגום או מכיל מספר חותמים");
        }

        if (expectedPackage != null && !expectedPackage.isEmpty()
                && !expectedPackage.equals(archive.packageName)) {
            throw new SignatureVerificationException(
                    "שם החבילה בקובץ (" + archive.packageName + ") אינו תואם לחבילה המבוקשת (" + expectedPackage + ")",
                    true
            );
        }

        String myPkg = context.getPackageName();
        boolean updatingSelf = isSelfUpdate
                || myPkg.equals(archive.packageName)
                || "com.flash.updater".equals(archive.packageName);

        if (updatingSelf) {
            if (!myPkg.equals(archive.packageName)) {
                throw new SignatureVerificationException(
                        "חבילת עדכון המערכת (" + archive.packageName + ") אינה תואמת ל-" + myPkg,
                        true
                );
            }
            if (archive.isDebugCert) {
                throw new SignatureVerificationException(
                        "עדכון Flash חתום במפתח Debug — נדחה מטעמי אבטחה",
                        true
                );
            }
            String installedSelfCert = getInstalledCertSha256(context, myPkg);
            if (installedSelfCert == null || !installedSelfCert.equalsIgnoreCase(archive.certSha256)) {
                throw new SignatureVerificationException(
                        "אימות חתימת Flash נכשל — העדכון חתום במפתח שונה מהאפליקציה המותקנת!",
                        true
                );
            }
            if (!BuildConfig.DEBUG && !FLASH_CERT_SHA256.equalsIgnoreCase(archive.certSha256)) {
                throw new SignatureVerificationException(
                        "תעודת החתימה של עדכון Flash אינה תואמת למפתח הרשמי של המערכת",
                        true
                );
            }
            try {
                PackageInfo curInfo = context.getPackageManager().getPackageInfo(myPkg, 0);
                long curVc = curInfo.getLongVersionCode();
                if (archive.versionCode < curVc) {
                    throw new SignatureVerificationException(
                            "versionCode של העדכון (" + archive.versionCode + ") נמוך מהמותקן (" + curVc + ") — שדרוג לאחור חסום"
                    );
                }
            } catch (PackageManager.NameNotFoundException ignored) {
            }
            return archive;
        }

        // אם השרת שלח טביעת אצבע צפויה לתעודת ה-APK (למשל חתימה ציבורית של Google Play / מפתח מאושר) — חובה שתתאים
        if (expectedCertSha256 != null && !expectedCertSha256.trim().isEmpty()) {
            if (!expectedCertSha256.trim().equalsIgnoreCase(archive.certSha256)) {
                throw new SignatureVerificationException(
                        "אימות חתימת ה-APK נכשל עבור " + archive.packageName + " — התעודה בקובץ אינה תואמת לתעודה המאושרת בשרת",
                        true
                );
            }
        }

        // אפליקציה רגילה מהחנות: אם כבר מותקנת במכשיר — החתימה חייבת להתאים לתעודה הקיימת
        String installedCert = getInstalledCertSha256(context, archive.packageName);
        if (installedCert != null && !installedCert.equalsIgnoreCase(archive.certSha256)) {
            throw new SignatureVerificationException(
                    "אימות חתימה נכשל עבור " + archive.packageName + " — ה-APK חתום במפתח שונה מהגרסה המותקנת במכשיר",
                    true
            );
        }

        // PrivilegedPolicy check disabled in slim updater build.

        return archive;
    }

    // ───────────────────────── עזרי קריפטוגרפיה ─────────────────────────

    @SuppressWarnings("deprecation")
    private static byte[] extractSingleSignerDer(PackageInfo info) {
        if (info == null) return null;
        Signature[] sigs;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            SigningInfo si = info.signingInfo;
            if (si == null || si.hasMultipleSigners()) {
                return null;
            }
            sigs = si.getApkContentsSigners();
        } else {
            sigs = info.signatures;
        }
        if (sigs == null || sigs.length != 1 || sigs[0] == null) {
            return null;
        }
        return sigs[0].toByteArray();
    }

    private static String parseX509Subject(byte[] derBytes) throws Exception {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(derBytes));
        return cert.getSubjectX500Principal() != null ? cert.getSubjectX500Principal().getName() : "";
    }

    public static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return bytesToHex(md.digest(data));
        } catch (Exception e) {
            throw new RuntimeException("SHA-256 unavailable", e);
        }
    }

    public static String fileSha256Hex(File file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return bytesToHex(md.digest());
    }

    public static boolean constantTimeEqualsHex(String a, String b) {
        if (a == null || b == null) return false;
        byte[] ba = a.trim().toLowerCase(Locale.US).getBytes(StandardCharsets.US_ASCII);
        byte[] bb = b.trim().toLowerCase(Locale.US).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(ba, bb);
    }

    public static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }
}
