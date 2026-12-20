package app.soon.concerts;

import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    private int lastSmallestWidthDp = -1;
    private int lastDensityDpi = -1;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(SoonPlugin.class);
        takeEvent(getIntent());
        super.onCreate(savedInstanceState);
        Configuration c = getResources().getConfiguration();
        lastSmallestWidthDp = c.smallestScreenWidthDp;
        lastDensityDpi = c.densityDpi;
        SyncWorker.schedule(this, false);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        takeEvent(intent);
        SoonPlugin.notifyOpenEvent();
    }

    /** Нажали на уведомление о концерте — запоминаем id, приложение откроет его шторку. */
    private void takeEvent(Intent intent) {
        if (intent == null) return;
        String id = intent.getStringExtra("soon_event");
        if (id != null) {
            SoonPlugin.pendingEvent = id;
            intent.removeExtra("soon_event");
        }
    }

    /** Galaxy Z Flip: при смене экрана пересоздаём активность, как в «Потрачено.». */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        boolean displayChanged = newConfig.densityDpi != lastDensityDpi
                || newConfig.smallestScreenWidthDp != lastSmallestWidthDp;
        lastSmallestWidthDp = newConfig.smallestScreenWidthDp;
        lastDensityDpi = newConfig.densityDpi;
        if (displayChanged && !isFinishing()) {
            recreate();
        }
    }
}
