/* (C)2023 */
package viritualisres.phonevr;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.opengl.GLSurfaceView;
import android.os.BatteryManager;
import android.os.Build.VERSION;
import android.os.Build.VERSION_CODES;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.PopupWindow;
import android.widget.TextView;
import android.widget.Toast;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import java.util.Locale;
import java.util.Objects;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

public class ALVRActivity extends AppCompatActivity
        implements PopupMenu.OnMenuItemClickListener, BatteryLevelListener {

    static {
        System.loadLibrary("native-lib-alvr");
    }

    private static final String TAG = ALVRActivity.class.getSimpleName() + "-Java";

    // Permission request codes
    private static final int PERMISSIONS_REQUEST_CODE = 2;

    private GLSurfaceView glView;
    private View resetButton;

    private final BatteryMonitor bMonitor = new BatteryMonitor(this);

    public static class BatteryMonitor extends BroadcastReceiver {
        private final BatteryLevelListener listener;

        public BatteryMonitor(BatteryLevelListener listener) {
            this.listener = listener;
        }

        public void startMonitoring(Context context) {
            // Register BroadcastReceiver to monitor battery level changes
            IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            context.registerReceiver(this, filter);
        }

        public void stopMonitoring(Context context) {
            // Unregister the BroadcastReceiver
            context.unregisterReceiver(this);
        }

        @Override
        public void onReceive(Context context, Intent intent) {
            if (Objects.equals(intent.getAction(), Intent.ACTION_BATTERY_CHANGED)) {
                // Get the current battery level and scale
                int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, 0);
                int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);

                // Calculate the battery percentage as a float value between 0 and 1
                float batteryPercentage = (float) level / scale;

                // Get the charging state
                int chargingState = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1);
                boolean isCharging =
                        chargingState == BatteryManager.BATTERY_PLUGGED_AC
                                || chargingState == BatteryManager.BATTERY_PLUGGED_USB
                                || chargingState == BatteryManager.BATTERY_PLUGGED_WIRELESS;

                // Notify the listener with the current battery percentage and charging state
                if (listener != null) {
                    listener.onBatteryLevelChanged(batteryPercentage, isCharging);
                }
            }
        }
    }

    @Override
    public void onCreate(Bundle savedInstance) {
        super.onCreate(savedInstance);
        Log.d(TAG, "onCreate ALVRActivity");

        DisplayMetrics displayMetrics = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getMetrics(displayMetrics);
        int width = displayMetrics.widthPixels;
        int height = displayMetrics.heightPixels;

        // get refresh rate of the device
        Display display = getWindowManager().getDefaultDisplay();
        float refreshRate = display.getRefreshRate();
        Log.i(TAG, "Refresh rate: " + refreshRate);

        initializeNative(width, height, refreshRate);

        setContentView(R.layout.activity_vr);
        glView = findViewById(R.id.surface_view);
        glView.setEGLContextClientVersion(3);
        Renderer renderer = new Renderer();
        glView.setRenderer(renderer);
        glView.setRenderMode(GLSurfaceView.RENDERMODE_CONTINUOUSLY);

        addResetButton();

        setImmersiveSticky();
        View decorView = getWindow().getDecorView();
        decorView.setOnSystemUiVisibilityChangeListener(
                (visibility) -> {
                    if ((visibility & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
                        setImmersiveSticky();
                    }
                });

        // Forces screen to max brightness.
        // get setting max_brightness boolean and set brightness to max if required
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        if (prefs.getBoolean("max_brightness", true)) {
            WindowManager.LayoutParams layout = getWindow().getAttributes();
            layout.screenBrightness = 1.f;
            getWindow().setAttributes(layout);
        }

        // Prevents screen from dimming/locking.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override
    public void onBatteryLevelChanged(float batteryPercentage, boolean isPlugged) {
        sendBatteryLevel(batteryPercentage, isPlugged);
        Log.d(TAG, "Battery level changed: " + batteryPercentage + ", isPlugged in? :" + isPlugged);
    }

    @Override
    protected void onPause() {
        super.onPause();
        Log.d(TAG, "Pausing ALVR Activity");
        pauseNative();
        glView.onPause();
        bMonitor.stopMonitoring(this);
        Tracking.stop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Log.d(TAG, "Resuming ALVR Activity");

        if (VERSION.SDK_INT < VERSION_CODES.Q && !isReadExternalStorageEnabled()) {
            final String[] permissions = new String[] {Manifest.permission.READ_EXTERNAL_STORAGE};
            ActivityCompat.requestPermissions(this, permissions, PERMISSIONS_REQUEST_CODE);

            return;
        }

        glView.onResume();
        Tracking.start(this);
        // the reset button is only for origin mode
        resetButton.setVisibility(
                Tracking.INSTANCE.getMode() == Tracking.MODE_ORIGIN ? View.VISIBLE : View.GONE);
        resumeNative();
        bMonitor.startMonitoring(this);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        Log.d(TAG, "Destroying ALVR Activity");
        destroyNative();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            setImmersiveSticky();
        }
    }

    private class Renderer implements GLSurfaceView.Renderer {
        @Override
        public void onSurfaceCreated(GL10 gl10, EGLConfig eglConfig) {
            surfaceCreatedNative();
        }

        @Override
        public void onSurfaceChanged(GL10 gl10, int width, int height) {
            setScreenResolutionNative(width, height);
        }

        @Override
        public void onDrawFrame(GL10 gl10) {
            renderNative();
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density);
    }

    // Reset button in the bottom left corner, makes a new origin (origin mode only)
    private void addResetButton() {
        resetButton = new ResetArrowView(this);
        resetButton.setOnClickListener(v -> Tracking.reset());

        FrameLayout.LayoutParams params =
                new FrameLayout.LayoutParams(dp(29), dp(29), Gravity.BOTTOM | Gravity.START);
        int margin = dp(10);
        params.setMargins(margin, margin, margin, margin);
        addContentView(resetButton, params);
    }

    // Round black button with a white circular arrow, drawn in code so no image file is needed
    private static class ResetArrowView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();
        private final Path head = new Path();

        ResetArrowView(Context context) {
            super(context);
            setClickable(true);
            setContentDescription("Reset origin");
            fill.setStyle(Paint.Style.FILL);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setColor(Color.WHITE);
        }

        @Override
        public void setPressed(boolean pressed) {
            super.setPressed(pressed);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = Math.min(getWidth(), getHeight()) / 2f;

            // black round background (a bit lighter while pressed)
            fill.setColor(isPressed() ? 0xFF444444 : Color.BLACK);
            canvas.drawCircle(cx, cy, r, fill);

            // arc with a gap at the top
            float arcR = r * 0.5f;
            float start = -45f;
            float sweep = 270f;
            stroke.setStrokeWidth(r * 0.14f);
            oval.set(cx - arcR, cy - arcR, cx + arcR, cy + arcR);
            canvas.drawArc(oval, start, sweep, false, stroke);

            // arrow head at the end of the arc, pointing along the clockwise direction
            double end = Math.toRadians(start + sweep);
            float px = cx + arcR * (float) Math.cos(end);
            float py = cy + arcR * (float) Math.sin(end);
            float tx = (float) -Math.sin(end); // tangent
            float ty = (float) Math.cos(end);
            float nx = (float) Math.cos(end); // radial
            float ny = (float) Math.sin(end);
            float len = r * 0.3f;
            float half = r * 0.2f;
            head.reset();
            head.moveTo(px + tx * len, py + ty * len);
            head.lineTo(px + nx * half, py + ny * half);
            head.lineTo(px - nx * half, py - ny * half);
            head.close();
            fill.setColor(Color.WHITE);
            canvas.drawPath(head, fill);
        }
    }

    // Called from activity_vr.xml
    public void closeSample(View view) {
        Log.d(TAG, "Leaving VR sample");
        finish();
    }

    // Called from activity_vr.xml
    public void showSettings(View view) {
        // The old menu xml is only inflated to read its items (title, checkable, ...). The popup
        // itself is built by hand so it can also hold the position offset boxes.
        PopupMenu helper = new PopupMenu(this, view);
        helper.getMenuInflater().inflate(R.menu.settings_menu, helper.getMenu());
        Menu menu = helper.getMenu();

        MenuItem toggleBrightness = menu.findItem(R.id.max_brightness_toggle);
        // get setting max_brightness boolean from settings
        SharedPreferences prefs = getSharedPreferences("settings", MODE_PRIVATE);
        if (toggleBrightness != null) {
            toggleBrightness.setChecked(prefs.getBoolean("max_brightness", true));
        }

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(12), dp(12), dp(12), dp(12));

        PopupWindow popup =
                new PopupWindow(
                        content,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        true);
        popup.setBackgroundDrawable(new ColorDrawable(0xF0202020));
        popup.setOutsideTouchable(true);
        popup.setInputMethodMode(PopupWindow.INPUT_METHOD_NEEDED);
        popup.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);

        // the normal menu entries
        for (int i = 0; i < menu.size(); i++) {
            MenuItem item = menu.getItem(i);
            if (!item.isVisible()) continue;

            if (item.isCheckable()) {
                CheckBox box = new CheckBox(this);
                box.setText(item.getTitle());
                box.setTextColor(Color.WHITE);
                box.setChecked(item.isChecked());
                box.setOnClickListener(
                        v -> {
                            onMenuItemClick(item);
                            box.setChecked(item.isChecked());
                        });
                content.addView(box);
            } else {
                TextView text = new TextView(this);
                text.setText(item.getTitle());
                text.setTextColor(Color.WHITE);
                text.setTextSize(16);
                text.setPadding(dp(4), dp(10), dp(4), dp(10));
                text.setOnClickListener(
                        v -> {
                            popup.dismiss();
                            onMenuItemClick(item);
                        });
                content.addView(text);
            }
        }

        // position offset boxes (same values as the ones in InitActivity)
        TextView header = new TextView(this);
        header.setText("Position offset (m)");
        header.setTextColor(Color.WHITE);
        header.setPadding(dp(4), dp(12), dp(4), dp(4));
        content.addView(header);
        addOffsetBox(content, 0, "X");
        addOffsetBox(content, 1, "Y");
        addOffsetBox(content, 2, "Z");

        popup.showAsDropDown(view);
    }

    // One row: axis name, (up) [ value box ] (down)
    private void addOffsetBox(LinearLayout parent, int axis, String name) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        TextView label = new TextView(this);
        label.setText(name + "  ");
        label.setTextColor(Color.WHITE);
        row.addView(label);

        EditText edit = new EditText(this);
        edit.setInputType(
                InputType.TYPE_CLASS_NUMBER
                        | InputType.TYPE_NUMBER_FLAG_SIGNED
                        | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        edit.setSingleLine();
        edit.setMinEms(5);
        edit.setTextColor(Color.WHITE);
        edit.setSelectAllOnFocus(true);
        // keyboard without the fullscreen editor in landscape, "done" closes it
        edit.setImeOptions(
                EditorInfo.IME_ACTION_DONE
                        | EditorInfo.IME_FLAG_NO_EXTRACT_UI
                        | EditorInfo.IME_FLAG_NO_FULLSCREEN);
        edit.setText(String.format(Locale.US, "%.3f", Tracking.getOffset(axis)));
        edit.addTextChangedListener(
                new TextWatcher() {
                    @Override
                    public void beforeTextChanged(
                            CharSequence s, int start, int count, int after) {}

                    @Override
                    public void onTextChanged(CharSequence s, int start, int before, int count) {}

                    @Override
                    public void afterTextChanged(Editable s) {
                        try {
                            Tracking.setOffset(axis, Double.parseDouble(s.toString()));
                        } catch (NumberFormatException e) {
                            // empty or just "-" while typing, keep the old value
                        }
                    }
                });

        Button up = new Button(this);
        up.setText("\u25B2");
        up.setMinWidth(0);
        up.setMinimumWidth(0);
        up.setOnClickListener(v -> stepOffset(edit, axis, 0.05));

        Button down = new Button(this);
        down.setText("\u25BC");
        down.setMinWidth(0);
        down.setMinimumWidth(0);
        down.setOnClickListener(v -> stepOffset(edit, axis, -0.05));

        row.addView(up);
        row.addView(edit);
        row.addView(down);
        parent.addView(row);
    }

    // goes through the text box so its value and the saved offset always match
    private void stepOffset(EditText edit, int axis, double delta) {
        edit.setText(String.format(Locale.US, "%.3f", Tracking.getOffset(axis) + delta));
    }

    @Override
    public boolean onMenuItemClick(MenuItem item) {
        if (item.getItemId() == R.id.switch_viewer) {
            switchViewerNative();
            return true;
        } else if (item.getItemId() == R.id.switch_server) {
            // remove alvr_server prefs
            SharedPreferences.Editor editor = getSharedPreferences("prefs", MODE_PRIVATE).edit();
            editor.remove("alvr_server");
            editor.apply();

            // start InitActivity and clear back history
            Intent intent = new Intent(this, InitActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
        } else if (item.getItemId() == R.id.max_brightness_toggle) {
            // Save app setting boolean max_brightness == true
            item.setChecked(!item.isChecked());
            SharedPreferences.Editor editor = getSharedPreferences("settings", MODE_PRIVATE).edit();
            editor.putBoolean("max_brightness", item.isChecked());
            editor.apply();
            return true;
        }
        return false;
    }

    private boolean isReadExternalStorageEnabled() {
        return ActivityCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (!isReadExternalStorageEnabled()) {
            Toast.makeText(this, R.string.read_storage_permission, Toast.LENGTH_LONG).show();
            if (!ActivityCompat.shouldShowRequestPermissionRationale(
                    this, Manifest.permission.READ_EXTERNAL_STORAGE)) {
                // Permission denied with checking "Do not ask again". Note that in Android R
                // "Do not ask again" is not available anymore.
                Intent intent = new Intent();
                intent.setAction(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                intent.setData(Uri.fromParts("package", getPackageName(), null));
                startActivity(intent);
            }
            finish();
        }
    }

    private void setImmersiveSticky() {
        getWindow()
                .getDecorView()
                .setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    private native void initializeNative(
            int screenWidth, int screenHeight, float screenRefreshRate);

    private native void destroyNative();

    private native void resumeNative();

    private native void pauseNative();

    private native void surfaceCreatedNative();

    private native void setScreenResolutionNative(int width, int height);

    private native void renderNative();

    private native void switchViewerNative();

    private native void sendBatteryLevel(float level, boolean plugged);
}
