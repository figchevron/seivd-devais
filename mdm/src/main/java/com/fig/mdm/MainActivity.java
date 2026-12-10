package com.fig.mdm;

import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.textfield.TextInputEditText;

import java.util.Locale;

public class MainActivity extends AppCompatActivity {

    private TextView ownerBadge;
    private TextView lockStatus;
    private View unlockContainer;
    private View lockBtn;
    private View clearMdmBtn;
    private TextInputEditText passwordInput;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (PolicyManager.isUnlocked(MainActivity.this)) {
                updateUi();
                handler.postDelayed(this, 1000L);
            } else {
                PolicyManager.lock(MainActivity.this);
                updateUi();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        ownerBadge = findViewById(R.id.owner_badge);
        lockStatus = findViewById(R.id.lock_status);
        unlockContainer = findViewById(R.id.unlock_container);
        lockBtn = findViewById(R.id.lock_btn);
        clearMdmBtn = findViewById(R.id.clear_mdm_btn);
        passwordInput = findViewById(R.id.password_input);

        findViewById(R.id.unlock_btn).setOnClickListener(v -> onUnlockClicked());
        lockBtn.setOnClickListener(v -> {
            PolicyManager.lock(this);
            toast("המכשיר ננעל: התקנות ו-ADB חסומים.");
            updateUi();
        });
        clearMdmBtn.setOnClickListener(v -> confirmClearMdm());
    }

    @Override
    protected void onResume() {
        super.onResume();
        PolicyManager.syncState(this);
        updateUi();
        handler.removeCallbacks(ticker);
        if (PolicyManager.isUnlocked(this)) {
            handler.postDelayed(ticker, 1000L);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(ticker);
    }

    private void onUnlockClicked() {
        String pwd = passwordInput.getText() == null ? "" : passwordInput.getText().toString();
        if (PolicyManager.unlockWithPassword(this, pwd)) {
            passwordInput.setText("");
            toast("התקנות ו-ADB נפתחו ל-10 דקות.");
            updateUi();
            handler.removeCallbacks(ticker);
            handler.postDelayed(ticker, 1000L);
        } else {
            toast("סיסמה שגויה");
            passwordInput.setError("סיסמה שגויה");
        }
    }

    private void updateUi() {
        boolean isOwner = PolicyManager.isDeviceOwner(this);
        boolean accEnabled = isAccessibilityEnabled();
        if (isOwner) {
            ownerBadge.setText("סטטוס ניהול: Device Owner פעיל ומוגן");
            ownerBadge.setTextColor(Color.parseColor("#1B5E20"));
            ownerBadge.setOnClickListener(null);
        } else if (accEnabled) {
            ownerBadge.setText("סטטוס ניהול: חסימה פעילה (מצב נגישות)");
            ownerBadge.setTextColor(Color.parseColor("#1B5E20"));
            ownerBadge.setOnClickListener(null);
        } else {
            ownerBadge.setText("לחץ כאן להפעלת שירות הנגישות של 'בקרת התקנות'");
            ownerBadge.setTextColor(Color.parseColor("#E65100"));
            ownerBadge.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        }

        boolean unlocked = PolicyManager.isUnlocked(this);
        if (unlocked) {
            long sec = PolicyManager.getRemainingUnlockSeconds(this);
            long min = sec / 60;
            long rem = sec % 60;
            lockStatus.setText(String.format(Locale.US, "מצב: פתוח זמנית (יינעל אוטומטית בעוד %02d:%02d)", min, rem));
            lockStatus.setTextColor(Color.parseColor("#1B5E20"));
            unlockContainer.setVisibility(View.GONE);
            lockBtn.setVisibility(View.VISIBLE);
            clearMdmBtn.setVisibility(isOwner ? View.VISIBLE : View.GONE);
        } else {
            lockStatus.setText("מצב: נעול — התקנת אפליקציות ו-ADB חסומים");
            lockStatus.setTextColor(Color.parseColor("#B71C1C"));
            unlockContainer.setVisibility(View.VISIBLE);
            lockBtn.setVisibility(View.GONE);
            clearMdmBtn.setVisibility(View.GONE);
        }
    }

    private void confirmClearMdm() {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("הסרת הרשאות MDM")
                .setMessage("פעולה זו תבטל את הרשאות ה-Device Owner, תסיר את כל החסימות ותאפשר להסיר את האפליקציה. להמשיך?")
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton("הסר הרשאות", (d, w) -> {
                    PolicyManager.clearDeviceOwner(this);
                    toast("הרשאות ה-MDM הוסרו. ניתן להסיר את האפליקציה.");
                    updateUi();
                })
                .show();
    }

    private boolean isAccessibilityEnabled() {
        String enabled = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (enabled == null) return false;
        String target = getPackageName() + "/" + InstallBlockerService.class.getName();
        String shortTarget = getPackageName() + "/.InstallBlockerService";
        return enabled.contains(target) || enabled.contains(shortTarget);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
