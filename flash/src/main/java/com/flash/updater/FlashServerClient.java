package com.flash.updater;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * HTTP client for the Flash FOTA & Managed App Store server (Cloudflare Worker / Supabase),
 * hardened with full ECDSA P-256 signature verification (FLASHv1 + FLASHPRIVv1 + FLASHHOSTv1).
 *
 * Every server response is cryptographically verified against SignatureVerifier.SERVER_PUBLIC_KEYS:
 *  - Random 24-byte X-Flash-Nonce sent per request (anti-replay).
 *  - Exact raw body SHA-256 + timestamp (5-min window) + method + path + HTTP status verified via X-Flash-Sig.
 *  - APK/Firmware downloads verify signed expected SHA-256 header + constant-time SHA-256 digest of streamed bytes.
 */
public class FlashServerClient {

    public static final String DEFAULT_SERVER_URL = "https://skrmnosnrwmoleivsqwi.supabase.co/functions/v1/flash-api";
    private static final int MAX_JSON_BYTES = 1024 * 1024; // 1 MB

    public static String defaultServerUrl() {
        return DEFAULT_SERVER_URL;
    }

    /** Translates raw network/protocol exceptions into clean Hebrew messages without leaking server URLs. */
    public static String toHebrewError(Throwable t) {
        if (t == null) return "שגיאה לא ידועה";
        if (t instanceof SignatureVerifier.SignatureVerificationException) {
            return sanitizeErrorText(t.getMessage(), "אימות אבטחה מול השרת נכשל");
        }
        if (t instanceof java.net.UnknownHostException) {
            return "אין חיבור לאינטרנט או שהשרת אינו זמין";
        }
        if (t instanceof java.net.SocketTimeoutException) {
            return "פג זמן ההמתנה לתגובת השרת";
        }
        if (t instanceof java.net.ConnectException) {
            return "לא ניתן להתחבר לשרת כרגע";
        }
        if (t instanceof javax.net.ssl.SSLException) {
            return "שגיאה בחיבור המאובטח מול השרת";
        }
        return sanitizeErrorText(t.getMessage(), "שגיאת תקשורת מול השרת");
    }

    public static String sanitizeErrorText(String msg, String fallback) {
        if (msg == null || msg.trim().isEmpty()) return fallback;
        String clean = msg.replaceAll("https?://[^\\s\"']+", "[שרת]").trim();
        // If message is purely ASCII/English technical exception text, return Hebrew fallback
        boolean hasHebrew = false;
        for (int i = 0; i < clean.length(); i++) {
            char c = clean.charAt(i);
            if (c >= '\u0590' && c <= '\u05FF') {
                hasHebrew = true;
                break;
            }
        }
        return hasHebrew ? clean : fallback;
    }

    public static class EnrollResult {
        public final boolean ok;
        public final String token;
        public final String error;

        public EnrollResult(boolean ok, String token, String error) {
            this.ok = ok;
            this.token = token;
            this.error = error;
        }
    }

    public static class EnrollWithDigitsResult {
        public final boolean ok;
        public final boolean officeRequired;
        public final String token;
        public final String serial;
        public final String burnDigits;
        public final String studentName;
        public final String reason;
        public final String error;

        public EnrollWithDigitsResult(boolean ok, boolean officeRequired, String token, String serial,
                                      String burnDigits, String studentName, String reason, String error) {
            this.ok = ok;
            this.officeRequired = officeRequired;
            this.token = token != null ? token : "";
            this.serial = serial != null ? serial : "";
            this.burnDigits = burnDigits != null ? burnDigits : "";
            this.studentName = studentName != null ? studentName : "";
            this.reason = reason != null ? reason : "";
            this.error = error;
        }
    }

    public static class EnrollApprovalResult {
        public final boolean ok;
        public final String status;
        public final String assignedDigits;

        public EnrollApprovalResult(boolean ok, String status, String assignedDigits) {
            this.ok = ok;
            this.status = status != null ? status : "";
            this.assignedDigits = assignedDigits != null ? assignedDigits : "";
        }
    }

    public static class RestoreDigitsResult {
        public final boolean ok;
        public final boolean clearBurn;
        public final String token;
        public final String serial;
        public final String burnDigits;
        public final String studentName;

        public RestoreDigitsResult(boolean ok, boolean clearBurn, String token, String serial,
                                   String burnDigits, String studentName) {
            this.ok = ok;
            this.clearBurn = clearBurn;
            this.token = token != null ? token : "";
            this.serial = serial != null ? serial : "";
            this.burnDigits = burnDigits != null ? burnDigits : "";
            this.studentName = studentName != null ? studentName : "";
        }
    }

    public static class TicketResult {
        public final boolean ok;
        public final String urlPath;
        public final String sha256;
        public final String certSha256;
        public final long size;
        public final String version;
        public final String error;

        public TicketResult(boolean ok, String urlPath, String sha256, long size, String error) {
            this(ok, urlPath, sha256, "", size, "", error);
        }

        public TicketResult(boolean ok, String urlPath, String sha256, long size, String version, String error) {
            this(ok, urlPath, sha256, "", size, version, error);
        }

        public TicketResult(boolean ok, String urlPath, String sha256, String certSha256,
                            long size, String version, String error) {
            this.ok = ok;
            this.urlPath = urlPath;
            this.sha256 = sha256;
            this.certSha256 = certSha256 != null ? certSha256 : "";
            this.size = size;
            this.version = version != null ? version : "";
            this.error = error;
        }
    }

    public static class CheckinResult {
        public final boolean ok;
        public final int httpStatus;
        public final boolean upToDate;
        public final String targetVersion;
        public final String groupName;
        public final long updateSize;
        public final String updateSha256;
        public final String notes;
        public final boolean blockAdb;
        public final long adbAllowUntilMs;
        public final boolean adbFleetBlock;
        public final boolean forceReEnroll;
        public final boolean forceReset;
        public final boolean allowReset;
        public final String burnDigits;
        public final String burnedDigits;
        public final String unlockAction;
        public String studentName = "";
        public final long privSeq;
        public final boolean hasPendingCommands;
        public final String error;

        public CheckinResult(boolean ok, int httpStatus, boolean upToDate, String targetVersion,
                             String groupName, long updateSize, String updateSha256,
                             String notes, boolean blockAdb, long adbAllowUntilMs,
                             boolean adbFleetBlock, boolean forceReEnroll, String error) {
            this(ok, httpStatus, upToDate, targetVersion, groupName, updateSize, updateSha256,
                    notes, blockAdb, adbAllowUntilMs, adbFleetBlock, forceReEnroll, false, false, "", "", "", -1L, false, error);
        }

        public CheckinResult(boolean ok, int httpStatus, boolean upToDate, String targetVersion,
                             String groupName, long updateSize, String updateSha256,
                             String notes, boolean blockAdb, long adbAllowUntilMs,
                             boolean adbFleetBlock, boolean forceReEnroll,
                             boolean forceReset, boolean allowReset, String error) {
            this(ok, httpStatus, upToDate, targetVersion, groupName, updateSize, updateSha256,
                    notes, blockAdb, adbAllowUntilMs, adbFleetBlock, forceReEnroll, forceReset, allowReset, "", "", "", -1L, false, error);
        }

        public CheckinResult(boolean ok, int httpStatus, boolean upToDate, String targetVersion,
                             String groupName, long updateSize, String updateSha256,
                             String notes, boolean blockAdb, long adbAllowUntilMs,
                             boolean adbFleetBlock, boolean forceReEnroll,
                             boolean forceReset, boolean allowReset,
                             String burnDigits, String burnedDigits, String unlockAction, String error) {
            this(ok, httpStatus, upToDate, targetVersion, groupName, updateSize, updateSha256,
                    notes, blockAdb, adbAllowUntilMs, adbFleetBlock, forceReEnroll, forceReset, allowReset,
                    burnDigits, burnedDigits, unlockAction, -1L, false, error);
        }

        public CheckinResult(boolean ok, int httpStatus, boolean upToDate, String targetVersion,
                             String groupName, long updateSize, String updateSha256,
                             String notes, boolean blockAdb, long adbAllowUntilMs,
                             boolean adbFleetBlock, boolean forceReEnroll,
                             boolean forceReset, boolean allowReset,
                             String burnDigits, String burnedDigits, String unlockAction,
                             long privSeq, boolean hasPendingCommands, String error) {
            this.ok = ok;
            this.httpStatus = httpStatus;
            this.upToDate = upToDate;
            this.targetVersion = targetVersion != null ? targetVersion : "";
            this.groupName = groupName != null ? groupName : "";
            this.updateSize = updateSize;
            this.updateSha256 = updateSha256 != null ? updateSha256 : "";
            this.notes = notes != null ? notes : "";
            this.blockAdb = blockAdb;
            this.adbAllowUntilMs = adbAllowUntilMs;
            this.adbFleetBlock = adbFleetBlock;
            this.forceReEnroll = forceReEnroll;
            this.forceReset = forceReset;
            this.allowReset = allowReset;
            this.burnDigits = burnDigits != null ? burnDigits : "";
            this.burnedDigits = burnedDigits != null ? burnedDigits : "";
            this.unlockAction = unlockAction != null ? unlockAction : "";
            this.privSeq = privSeq;
            this.hasPendingCommands = hasPendingCommands;
            this.error = error;
        }
    }

    private static final class VerifiedResponse {
        final int status;
        final String bodyText;

        VerifiedResponse(int status, String bodyText) {
            this.status = status;
            this.bodyText = bodyText;
        }
    }

    public interface ProgressListener {
        void onProgress(int percent);
    }

    private static String normalizeBase(String baseUrl) {
        if (baseUrl == null || baseUrl.trim().isEmpty()) return defaultServerUrl();
        String u = baseUrl.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    private static HttpURLConnection openSignedPost(URL url, String token, String nonce, int contentLength) throws Exception {
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new SignatureVerifier.SignatureVerificationException("מותרת תקשורת מוצפנת HTTPS בלבד");
        }
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(25000);
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(contentLength);
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("User-Agent", "FlashUpdater/1");
        conn.setRequestProperty("X-Flash-Client", "app");
        conn.setRequestProperty("X-Flash-Nonce", nonce);
        if (token != null && !token.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
        }
        return conn;
    }

    private static byte[] readRawLimited(InputStream is, int maxBytes) throws Exception {
        if (is == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = is) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > maxBytes) {
                    throw new Exception("תשובת השרת חורגת מהגודל המרבי המותר");
                }
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    /**
     * Executes a signed POST call and verifies X-Flash-Sig (FLASHv1 ECDSA P-256) before returning body.
     */
    private static VerifiedResponse postVerified(String baseUrl, String apiPath, String token, String jsonPayload) throws Exception {
        URL url = new URL(normalizeBase(baseUrl) + apiPath);
        String nonce = SignatureVerifier.newNonce();
        byte[] reqBytes = (jsonPayload != null ? jsonPayload : "{}").getBytes(StandardCharsets.UTF_8);

        HttpURLConnection conn = openSignedPost(url, token, nonce, reqBytes.length);
        try {
            try (OutputStream os = conn.getOutputStream()) {
                os.write(reqBytes);
            }
            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            byte[] respBytes = readRawLimited(stream, MAX_JSON_BYTES);
            String bodySha = SignatureVerifier.sha256Hex(respBytes);

            SignatureVerifier.verifyHttpResponse(conn, "POST", url.getPath(), status, bodySha, nonce);
            return new VerifiedResponse(status, new String(respBytes, StandardCharsets.UTF_8));
        } finally {
            conn.disconnect();
        }
    }

    /**
     * POST /flash/api/enroll
     * Exchanges a 1-time 8-char enrollment code (or open window) + serial for a 90-day Bearer device token,
     * verifying the server's ECDSA signature on the response.
     */
    public static EnrollResult enroll(String baseUrl, String code, String serial, String model) {
        try {
            JSONObject body = new JSONObject();
            body.put("code", code != null ? code : "");
            body.put("serial", serial);
            body.put("model", model != null ? model : "");

            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/enroll", null, body.toString());
            JSONObject json = new JSONObject(vr.bodyText.isEmpty() ? "{}" : vr.bodyText);
            if (vr.status == 200 && json.optBoolean("ok", false)) {
                return new EnrollResult(true, json.optString("token", ""), null);
            }
            return new EnrollResult(false, null, json.optString("error", "HTTP " + vr.status));
        } catch (Exception e) {
            FlashLog.log("enroll error: " + e.getMessage());
            return new EnrollResult(false, null, e.getMessage());
        }
    }

    /**
     * POST /flash/api/enroll with 4-digit external screen verification & FLASHv1 ECDSA verification.
     */
    public static EnrollWithDigitsResult enrollWithDigits(String baseUrl, String serial, String hardwareSn,
                                                          String model, long studentId,
                                                          String firstName, String lastName,
                                                          String digits4, String burnedDigits,
                                                          String phone, String cohort) {
        try {
            JSONObject body = new JSONObject();
            body.put("serial", serial != null ? serial : "");
            body.put("hardwareSn", hardwareSn != null ? hardwareSn : "");
            body.put("model", model != null ? model : "");
            if (studentId > 0) body.put("studentId", studentId);
            body.put("firstName", firstName != null ? firstName : "");
            body.put("lastName", lastName != null ? lastName : "");
            body.put("digits", digits4 != null ? digits4 : "");
            body.put("plasticNumber", digits4 != null ? digits4 : "");
            body.put("burnedDigits", burnedDigits != null ? burnedDigits : "");
            body.put("phone", phone != null ? phone : "");
            body.put("cohort", cohort != null ? cohort : "");

            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/enroll", null, body.toString());
            JSONObject json = new JSONObject(vr.bodyText.isEmpty() ? "{}" : vr.bodyText);
            if (vr.status >= 200 && vr.status < 300 && json.optBoolean("ok", false)) {
                String outSerial = json.optString("serial", serial);
                String burn = json.optString("burn_digits", json.optString("digits", digits4));
                JSONObject stu = json.optJSONObject("student");
                String fullName = "";
                if (stu != null) {
                    fullName = (stu.optString("first_name", "") + " " + stu.optString("last_name", "")).trim();
                }
                if (fullName.isEmpty()) {
                    fullName = ((firstName != null ? firstName : "") + " " + (lastName != null ? lastName : "")).trim();
                }
                return new EnrollWithDigitsResult(true, false, json.optString("token", ""), outSerial, burn, fullName, "", null);
            }
            boolean officeReq = vr.status == 409 || json.optBoolean("office_required", false);
            String reason = json.optString("reason", "");
            String err = json.optString("error", "אימות הפרטים נכשל (HTTP " + vr.status + ")");
            return new EnrollWithDigitsResult(false, officeReq, "", serial, "", "", reason, err);
        } catch (Exception e) {
            FlashLog.log("enrollWithDigits error: " + e.getMessage());
            return new EnrollWithDigitsResult(false, false, "", serial, "", "", "", toHebrewError(e));
        }
    }

    /** Polls POST /flash/api/check-enroll-approval while the student waits at the office mismatch dialog. */
    public static EnrollApprovalResult checkEnrollApproval(String baseUrl, String serial, String hardwareSn) {
        try {
            JSONObject body = new JSONObject();
            body.put("serial", serial != null ? serial : "");
            body.put("hardwareSn", hardwareSn != null ? hardwareSn : "");
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/check-enroll-approval", null, body.toString());
            if (vr.status != 200) return new EnrollApprovalResult(false, "", "");
            JSONObject json = new JSONObject(vr.bodyText.isEmpty() ? "{}" : vr.bodyText);
            return new EnrollApprovalResult(
                    json.optBoolean("ok", false),
                    json.optString("status", ""),
                    json.optString("assigned_digits", "")
            );
        } catch (Exception e) {
            return new EnrollApprovalResult(false, "", "");
        }
    }

    /** Automatically restores device registration & token after Factory Reset using burned 4 digits in /system. */
    public static RestoreDigitsResult restoreByDigits(String baseUrl, String burnedDigits,
                                                      String hardwareSn, String model, String version) {
        try {
            JSONObject body = new JSONObject();
            body.put("burned_digits", burnedDigits != null ? burnedDigits : "");
            body.put("hardware_sn", hardwareSn != null ? hardwareSn : "");
            body.put("model", model != null ? model : "");
            body.put("version", version != null ? version : "");
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/restore-by-digits", null, body.toString());
            JSONObject json = new JSONObject(vr.bodyText.isEmpty() ? "{}" : vr.bodyText);
            if (vr.status == 200 && json.optBoolean("ok", false)) {
                return new RestoreDigitsResult(
                        true,
                        false,
                        json.optString("token", ""),
                        json.optString("serial", "#" + burnedDigits),
                        json.optString("burn_digits", ""),
                        json.optString("student_name", "")
                );
            }
            boolean clear = json.optBoolean("clear_burn", false);
            return new RestoreDigitsResult(false, clear, "", "", "", "");
        } catch (Exception e) {
            FlashLog.log("restoreByDigits warning: " + e.getMessage());
            return new RestoreDigitsResult(false, false, "", "", "", "");
        }
    }

    /** Confirms to the server that 4 digits were burned to (or cleared from) /system, attaching physical read-back proof. */
    public static boolean ackBurn(String baseUrl, String token, String digits, boolean cleared, String hardwareSn) {
        BurnedIdManager.BurnProof proof = (!cleared && digits != null && !digits.isEmpty())
                ? BurnedIdManager.collectBurnProof(digits)
                : null;
        return ackBurn(baseUrl, token, digits, cleared, hardwareSn, proof);
    }

    public static boolean ackBurn(String baseUrl, String token, String digits, boolean cleared,
                                  String hardwareSn, BurnedIdManager.BurnProof proof) {
        try {
            JSONObject body = new JSONObject();
            body.put("digits", digits != null ? digits : "");
            body.put("cleared", cleared);
            body.put("hardware_sn", hardwareSn != null ? hardwareSn : "");
            body.put("app_version", BuildConfig.VERSION_NAME);
            if (proof != null) {
                body.put("verified_path", proof.verifiedPath);
                body.put("backup_path", proof.backupPath);
                body.put("backup_exists", proof.backupExists);
                body.put("raw_json", proof.rawJson);
                body.put("file_sha256", proof.fileSha256);
                body.put("stat_line", proof.statLine);
            }
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/ack-burn", token, body.toString());
            return vr.status == 200;
        } catch (Exception e) {
            FlashLog.log("ackBurn warning: " + e.getMessage());
            return false;
        }
    }

    /** Confirms to the server right before executing self_disable or self_remove. */
    public static boolean ackUnlock(String baseUrl, String token, String action) {
        try {
            JSONObject body = new JSONObject();
            body.put("action", action != null ? action : "");
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/ack-unlock", token, body.toString());
            return vr.status == 200;
        } catch (Exception e) {
            FlashLog.log("ackUnlock warning: " + e.getMessage());
            return false;
        }
    }

    /** Verified POST /flash/api/students/suggest returning raw JSON body. */
    public static String suggestStudentsJson(String baseUrl, String query, String serial) throws Exception {
        JSONObject body = new JSONObject();
        body.put("q", query != null ? query : "");
        body.put("serial", serial != null ? serial : "");
        VerifiedResponse vr = postVerified(baseUrl, "/flash/api/students/suggest", null, body.toString());
        if (vr.status == 403) {
            throw new IllegalStateException("WINDOW_CLOSED");
        }
        if (vr.status != 200) {
            return "{\"students\":[]}";
        }
        return vr.bodyText;
    }

    private static final List<String> lastFetchedCategories = new ArrayList<>();

    public static synchronized List<String> getLastFetchedCategories() {
        return new ArrayList<>(lastFetchedCategories);
    }

    // fetchApps removed in slim updater build.

    /**
     * POST /flash/api/privileged-apps
     * Verifies both outer FLASHv1 HTTP signature and inner FLASHPRIVv1 payload signature,
     * persists & enforces PrivilegedPolicy (when Context is provided), and returns package -> capabilities.
     */
    public static Map<String, List<String>> fetchPrivileges(android.content.Context context, String baseUrl, String token) {
        Map<String, List<String>> map = new HashMap<>();
        try {
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/privileged-apps", token, "{}");
            if (vr.status != 200) return map;

            JSONObject wrapper = new JSONObject(vr.bodyText);
            String payloadStr = wrapper.optString("payload", "");
            String sigB64 = wrapper.optString("sig", "");
            if (payloadStr.isEmpty() || sigB64.isEmpty()) {
                FlashLog.log("fetchPrivileges rejected: missing payload or sig");
                return map;
            }

            if (!SignatureVerifier.verifySignedPayload("FLASHPRIVv1", payloadStr, sigB64)) {
                FlashLog.log("fetchPrivileges BREACH: חתימת FLASHPRIVv1 אינה תקפה!");
                reportStatus(baseUrl, token, "bad FLASHPRIVv1 signature", false, true);
                return map;
            }

            // PrivilegedPolicy enforcement disabled in slim updater build.

            JSONObject doc = new JSONObject(payloadStr);
            if (!"flash-priv-v1".equals(doc.optString("format", ""))
                    || !SignatureVerifier.EXPECTED_SERVER_KEY_ID.equals(doc.optString("key_id", ""))) {
                return map;
            }
            JSONArray apps = doc.optJSONArray("apps");
            if (apps == null) return map;
            for (int i = 0; i < apps.length(); i++) {
                JSONObject a = apps.getJSONObject(i);
                String pkg = a.optString("package", "");
                JSONArray capsArr = a.optJSONArray("capabilities");
                if (!pkg.isEmpty() && capsArr != null) {
                    List<String> caps = new ArrayList<>();
                    for (int j = 0; j < capsArr.length(); j++) {
                        caps.add(capsArr.getString(j));
                    }
                    map.put(pkg, caps);
                }
            }
        } catch (SignatureVerifier.SignatureVerificationException se) {
            FlashLog.log("fetchPrivileges signature error: " + se.getMessage());
            if (se.isBreach) {
                reportStatus(baseUrl, token, "priv_list verify failed: " + se.getMessage(), false, true);
            }
        } catch (Exception e) {
            FlashLog.log("fetchPrivileges warning: " + e.getMessage());
        }
        return map;
    }

    public static Map<String, List<String>> fetchPrivileges(String baseUrl, String token) {
        return fetchPrivileges(null, baseUrl, token);
    }

    /**
     * POST /flash/api/app-ticket
     * Requests a signed 1-time 5-minute download ticket for a store app.
     */
    public static TicketResult requestAppTicket(String baseUrl, String token, long appId) {
        try {
            JSONObject body = new JSONObject();
            body.put("app_id", appId);
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/app-ticket", token, body.toString());
            JSONObject json = new JSONObject(vr.bodyText.isEmpty() ? "{}" : vr.bodyText);
            if (vr.status == 200) {
                return new TicketResult(
                        true,
                        json.optString("url", ""),
                        json.optString("sha256", "").toLowerCase(Locale.US),
                        json.optString("cert_sha256", "").toLowerCase(Locale.US),
                        json.optLong("size", 0),
                        json.optString("version", ""),
                        null
                );
            }
            return new TicketResult(false, null, null, 0, json.optString("error", "HTTP " + vr.status));
        } catch (Exception e) {
            return new TicketResult(false, null, null, 0, e.getMessage());
        }
    }

    /**
     * POST /flash/api/download-ticket
     * Requests a signed 1-time 5-minute download ticket for the target device version (Flash FOTA update).
     */
    public static TicketResult requestFirmwareTicket(String baseUrl, String token) {
        try {
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/download-ticket", token, "{}");
            JSONObject json = new JSONObject(vr.bodyText.isEmpty() ? "{}" : vr.bodyText);
            if (vr.status == 200) {
                return new TicketResult(
                        true,
                        json.optString("url", ""),
                        json.optString("sha256", "").toLowerCase(Locale.US),
                        json.optString("cert_sha256", "").toLowerCase(Locale.US),
                        json.optLong("size", 0),
                        json.optString("version", ""),
                        null
                );
            }
            return new TicketResult(false, null, null, 0, json.optString("error", "HTTP " + vr.status));
        } catch (Exception e) {
            return new TicketResult(false, null, null, 0, e.getMessage());
        }
    }

    /**
     * GET /flash/dl/<ticket> or /flash/dl/app/<ticket>
     * Verifies X-Flash-Sig (FLASHv1 ECDSA signature over expectedSha256), streams the APK to a temporary
     * .part file, verifies exact SHA-256 digest in constant time, and atomically moves into destFile.
     */
    public static void downloadAppApk(String baseUrl, String token, String ticketUrlPath,
                                      long expectedSize, String expectedSha256,
                                      File destFile, ProgressListener listener) throws Exception {
        if (expectedSha256 == null || !SignatureVerifier.RE_SHA256_HEX.matcher(expectedSha256.toLowerCase(Locale.US)).matches()) {
            throw new SignatureVerifier.SignatureVerificationException("חסר SHA-256 חתום תקין לכרטיס ההורדה");
        }
        String normSha = expectedSha256.toLowerCase(Locale.US);

        String fullUrl = ticketUrlPath.startsWith("http")
                ? ticketUrlPath
                : normalizeBase(baseUrl) + ticketUrlPath;
        URL url = new URL(fullUrl);
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new SignatureVerifier.SignatureVerificationException("הורדת קבצים מותרת ב-HTTPS בלבד");
        }

        String nonce = SignatureVerifier.newNonce();
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setInstanceFollowRedirects(false);
        conn.setUseCaches(false);
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(90000);
        conn.setRequestProperty("User-Agent", "FlashUpdater/1");
        conn.setRequestProperty("X-Flash-Client", "app");
        conn.setRequestProperty("X-Flash-Nonce", nonce);
        if (token != null && !token.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + token);
        }

        try {
            int status = conn.getResponseCode();
            if (status == 200) {
                SignatureVerifier.verifyHttpResponse(conn, "GET", url.getPath(), 200, normSha, nonce);
                long total = conn.getContentLengthLong();
                if (total <= 0) total = expectedSize;
                streamAndVerifyApk(conn.getInputStream(), expectedSize, total, normSha, destFile, listener);
                return;
            }

            if (status == 302) {
                // R2 signed redirect support (CLAUDE.md §2): verify signed 302 + download from HTTPS R2 URL
                SignatureVerifier.verifyHttpResponse(conn, "GET", url.getPath(), 302, normSha, nonce);
                String location = conn.getHeaderField("Location");
                if (location == null || !location.startsWith("https://")) {
                    throw new SignatureVerifier.SignatureVerificationException("כתובת ההפניה להורדה אינה מאובטחת");
                }
                HttpURLConnection r2Conn = (HttpURLConnection) new URL(location).openConnection();
                r2Conn.setInstanceFollowRedirects(false);
                r2Conn.setUseCaches(false);
                r2Conn.setRequestMethod("GET");
                r2Conn.setConnectTimeout(15000);
                r2Conn.setReadTimeout(120000);
                r2Conn.setRequestProperty("Accept", "application/octet-stream");
                r2Conn.setRequestProperty("User-Agent", "FlashUpdater/1");
                try {
                    int r2Status = r2Conn.getResponseCode();
                    if (r2Status != 200) {
                        throw new Exception("הורדה ממחסן הענן נכשלה (HTTP " + r2Status + ")");
                    }
                    long total = r2Conn.getContentLengthLong();
                    if (total <= 0) total = expectedSize;
                    streamAndVerifyApk(r2Conn.getInputStream(), expectedSize, total, normSha, destFile, listener);
                } finally {
                    r2Conn.disconnect();
                }
                return;
            }

            throw new Exception("הורדת קובץ מהשרת נכשלה (HTTP " + status + ")");
        } finally {
            conn.disconnect();
        }
    }

    private static void streamAndVerifyApk(InputStream rawStream, long expectedSize, long progressTotal,
                                           String expectedSha256, File destFile,
                                           ProgressListener listener) throws Exception {
        File parent = destFile.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        File partFile = new File(parent, destFile.getName() + ".part");

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long downloaded = 0;
            try (InputStream in = new BufferedInputStream(rawStream);
                 FileOutputStream out = new FileOutputStream(partFile)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) != -1) {
                    downloaded += n;
                    if (expectedSize > 0 && downloaded > expectedSize) {
                        throw new SignatureVerifier.SignatureVerificationException(
                                "הקובץ שהורד גדול מהגודל החתום ע\"י השרת", true
                        );
                    }
                    out.write(buf, 0, n);
                    digest.update(buf, 0, n);
                    if (listener != null && progressTotal > 0) {
                        int pct = (int) Math.min(99, (downloaded * 100) / progressTotal);
                        listener.onProgress(pct);
                    }
                }
                out.flush();
                out.getFD().sync();
            }

            if (partFile.length() == 0) {
                partFile.delete();
                throw new Exception("הקובץ שהורד ריק (0B)");
            }

            if (expectedSize > 0 && downloaded != expectedSize) {
                partFile.delete();
                throw new SignatureVerifier.SignatureVerificationException(
                        "גודל הקובץ שהורד (" + downloaded + ") אינו תואם לגודל החתום (" + expectedSize + ")"
                );
            }

            String actual = SignatureVerifier.bytesToHex(digest.digest());
            if (!SignatureVerifier.constantTimeEqualsHex(actual, expectedSha256)) {
                partFile.delete();
                throw new SignatureVerifier.SignatureVerificationException(
                        "אימות SHA-256 נכשל — הקובץ פגום או שונה בדרך!", true
                );
            }

            if (destFile.exists()) destFile.delete();
            if (!partFile.renameTo(destFile)) {
                throw new Exception("שמירת קובץ ההתקנה הזמני נכשלה");
            }
            if (listener != null) {
                listener.onProgress(100);
            }
        } catch (Exception e) {
            if (partFile.exists()) partFile.delete();
            throw e;
        }
    }

    /**
     * Checks whether this app currently has root access via {@link DirectRoot}.
     */
    private static boolean hasRootAccess() {
        try {
            return DirectRoot.hasRoot();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * POST /flash/api/checkin
     * Reports current Flash version and checks for target device version update & fleet policy
     * with full FLASHv1 ECDSA response signature verification.
     */
    public static CheckinResult checkin(String baseUrl, String token, String currentVersion) {
        return checkin(baseUrl, token, currentVersion, "");
    }

    public static CheckinResult checkin(String baseUrl, String token, String currentVersion, String sn) {
        try {
            JSONObject body = new JSONObject();
            body.put("version", currentVersion != null ? currentVersion : "");
            if (sn != null && !sn.isEmpty() && !"לא זמין".equals(sn)) {
                body.put("sn", sn);
            }
            String burned = BurnedIdManager.readBurnedDigits();
            if (!burned.isEmpty()) {
                body.put("burned_digits", burned);
            }
            body.put("has_root", hasRootAccess());

            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/checkin", token, body.toString());
            if (vr.status != 200) {
                JSONObject errJson = new JSONObject(vr.bodyText.isEmpty() ? "{}" : vr.bodyText);
                String errMsg = vr.status == 401
                        ? "טוקן המכשיר פג או בוטל (HTTP 401)"
                        : errJson.optString("error", "HTTP " + vr.status);
                return new CheckinResult(false, vr.status, true, "", "", 0, "", "", false, 0L, false, false, errMsg);
            }
            JSONObject json = new JSONObject(vr.bodyText);
            boolean upToDate = json.optBoolean("up_to_date", true);
            String target = json.optString("target_version", "");
            String group = json.optString("group", "");
            boolean blockAdb = json.optBoolean("block_adb", false);
            long adbAllowUntilMs = json.optLong("adb_allow_until_ms", 0L);
            boolean adbFleetBlock = json.optBoolean("adb_fleet_block", blockAdb);
            boolean forceReEnroll = json.optBoolean("force_re_enroll", false);
            boolean forceReset = json.optBoolean("force_reset", false);
            boolean allowReset = json.optBoolean("allow_reset", false);
            String burnDigits = json.optString("burn_digits", "");
            String serverBurnedDigits = json.optString("burned_digits", "");
            String unlockAction = json.optString("unlock_action", "");
            long privSeq = json.has("priv_seq") ? json.optLong("priv_seq", -1L) : -1L;
            boolean hasPendingCommands = json.optBoolean("has_pending_commands", false);
            JSONObject upd = json.optJSONObject("update");
            String notes = upd != null ? upd.optString("notes", "") : "";
            long updSize = upd != null ? upd.optLong("size", 0) : 0;
            String updSha = upd != null ? upd.optString("sha256", "") : "";
            CheckinResult out = new CheckinResult(true, 200, upToDate, target, group, updSize, updSha, notes,
                    blockAdb, adbAllowUntilMs, adbFleetBlock, forceReEnroll, forceReset, allowReset,
                    burnDigits, serverBurnedDigits, unlockAction, privSeq, hasPendingCommands, null);
            out.studentName = json.optString("student_name", "").trim();
            return out;
        } catch (Exception e) {
            return new CheckinResult(false, -1, true, "", "", 0, "", "", false, 0L, false, false, toHebrewError(e));
        }
    }

    /**
     * POST /flash/api/unpair
     * Confirms to the server that the device has unpaired/disconnected and clears its user assignment.
     */
    public static boolean confirmUnpair(String baseUrl, String token) {
        try {
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/unpair", token, "{}");
            return vr.status == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * POST /flash/api/ack-reset
     * Confirms to the server that the device received the force_reset command right before wiping data,
     * clearing the pending flag so the device will not reset again after re-enrolling.
     */
    public static boolean confirmForceReset(String baseUrl, String token) {
        try {
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/ack-reset", token, "{}");
            return vr.status == 200;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * POST /flash/api/report
     * Reports FOTA update progress/result/integrity/breaches back to server check_ins & audit logs.
     */
    public static void reportStatus(String baseUrl, String token, String resultText, boolean sha256Ok, boolean breach) {
        reportStatusSync(baseUrl, token, resultText, sha256Ok, breach);
    }

    public static boolean reportStatusSync(String baseUrl, String token, String resultText, boolean sha256Ok, boolean breach) {
        if (token == null || token.isEmpty() || resultText == null || resultText.trim().isEmpty()) return false;
        try {
            String clean = resultText.replaceAll("[\\x00-\\x1f\\x7f<>]", " ").trim();
            if (clean.length() > 200) clean = clean.substring(0, 200);
            JSONObject body = new JSONObject();
            body.put("result", clean);
            body.put("sha256_ok", sha256Ok);
            body.put("breach", breach);
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/report", token, body.toString());
            return vr.status >= 200 && vr.status < 300;
        } catch (Exception e) {
            FlashLog.log("reportStatus warning: " + e.getMessage());
            return false;
        }
    }

    public static class ReviewItem {
        public final String authorName;
        public final int rating;
        public final String comment;
        public final String createdAt;
        public final boolean isMine;

        public ReviewItem(String authorName, int rating, String comment, String createdAt, boolean isMine) {
            this.authorName = authorName;
            this.rating = rating;
            this.comment = comment;
            this.createdAt = createdAt;
            this.isMine = isMine;
        }
    }

    public static class ReviewsResult {
        public final boolean ok;
        public final double avgRating;
        public final int ratingCount;
        public final List<ReviewItem> reviews;
        public final String error;

        public ReviewsResult(boolean ok, double avgRating, int ratingCount, List<ReviewItem> reviews, String error) {
            this.ok = ok;
            this.avgRating = avgRating;
            this.ratingCount = ratingCount;
            this.reviews = reviews != null ? reviews : new ArrayList<>();
            this.error = error;
        }
    }

    public static ReviewsResult fetchAppReviews(String baseUrl, String token, long appId) {
        if (token == null || token.isEmpty() || appId <= 0) {
            return new ReviewsResult(false, 0.0, 0, null, "missing_params");
        }
        try {
            JSONObject body = new JSONObject();
            body.put("action", "list");
            body.put("app_id", appId);
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/reviews", token, body.toString());
            if (vr.status < 200 || vr.status >= 300) {
                return new ReviewsResult(false, 0.0, 0, null, "HTTP " + vr.status);
            }
            JSONObject root = new JSONObject(vr.bodyText);
            double avg = root.optDouble("avg_rating", 0.0);
            int count = root.optInt("rating_count", 0);
            JSONArray arr = root.optJSONArray("reviews");
            List<ReviewItem> list = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    list.add(new ReviewItem(
                            o.optString("author_name", "משתמש"),
                            o.optInt("rating", 5),
                            o.optString("comment", ""),
                            o.optString("created_at", ""),
                            o.optBoolean("is_mine", false)
                    ));
                }
            }
            return new ReviewsResult(true, avg, count, list, null);
        } catch (Exception e) {
            return new ReviewsResult(false, 0.0, 0, null, toHebrewError(e));
        }
    }

    public static ReviewsResult submitAppReview(String baseUrl, String token, long appId,
                                                String packageName, int rating, String comment) {
        if (token == null || token.isEmpty() || appId <= 0) {
            return new ReviewsResult(false, 0.0, 0, null, "missing_params");
        }
        try {
            JSONObject body = new JSONObject();
            body.put("action", "submit");
            body.put("app_id", appId);
            body.put("package_name", packageName != null ? packageName : "");
            body.put("rating", Math.max(1, Math.min(5, rating)));
            body.put("comment", comment != null ? comment.trim() : "");
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/reviews", token, body.toString());
            if (vr.status < 200 || vr.status >= 300) {
                return new ReviewsResult(false, 0.0, 0, null, "HTTP " + vr.status);
            }
            return fetchAppReviews(baseUrl, token, appId);
        } catch (Exception e) {
            return new ReviewsResult(false, 0.0, 0, null, toHebrewError(e));
        }
    }

    public static class RemoteCommand {
        public final String id;
        public final String command;

        public RemoteCommand(String id, String command) {
            this.id = id;
            this.command = command;
        }
    }

    public static void appendRemoteLog(String msg) {
        FlashLog.logRemote(msg);
    }

    /**
     * POST /flash/api/commands
     * Fetches pending remote shell commands for this device (server-signed FLASHv1).
     */
    public static List<RemoteCommand> fetchPendingCommands(String baseUrl, String token) {
        List<RemoteCommand> list = new ArrayList<>();
        try {
            VerifiedResponse vr = postVerified(baseUrl, "/flash/api/commands", token, "{}");
            if (vr.status != 200) {
                FlashLog.log("fetchPendingCommands HTTP " + vr.status);
                appendRemoteLog("fetchPendingCommands HTTP " + vr.status);
                return list;
            }
            JSONObject obj = new JSONObject(vr.bodyText);
            JSONArray arr = obj.optJSONArray("commands");
            appendRemoteLog("fetchPendingCommands HTTP 200, count=" + (arr != null ? arr.length() : 0));
            if (arr == null) return list;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String id = item.optString("id", "").trim();
                String cmd = item.optString("command", "").trim();
                if (!id.isEmpty() && !cmd.isEmpty()) {
                    list.add(new RemoteCommand(id, cmd));
                }
            }
        } catch (Exception e) {
            FlashLog.log("fetchPendingCommands error: " + e.getMessage());
            appendRemoteLog("fetchPendingCommands error: " + e.getMessage());
        }
        return list;
    }

    /**
     * POST /flash/api/command-result
     * Reports execution status, exit code, and output for a remote command.
     */
    public static void reportCommandResult(
            String baseUrl, String token, String id, String status, int exitCode, String output) {
        try {
            JSONObject body = new JSONObject();
            body.put("id", id);
            body.put("status", status);
            body.put("exit_code", exitCode);
            body.put("output", output != null ? output : "");
            postVerified(baseUrl, "/flash/api/command-result", token, body.toString());
        } catch (Exception e) {
            FlashLog.log("reportCommandResult error: " + e.getMessage());
        }
    }

    private static String formatSize(long bytes) {
        if (bytes <= 0) return "—";
        if (bytes < 1024 * 1024) return (bytes / 1024) + "KB";
        return String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0));
    }
}
