package app.autplay.probe;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/** Visible, time-limited microphone indicator while the opt-in test inspects System UI. */
public final class MomentMicrophone extends Service {
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!"app.autplay.qa.moments119".equals(getPackageName())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String id = "f01_probe";
        getSystemService(NotificationManager.class).createNotificationChannel(
            new NotificationChannel(id, "Проверка динамика", NotificationManager.IMPORTANCE_LOW));
        Notification notice = new Notification.Builder(this, id)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentTitle("Проверка динамика AutPlay")
            .setContentText("Микрофон распознаёт тестовые тоны. Аудио не сохраняется.")
            .setOngoing(true)
            .build();
        startForeground(11901, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        new Handler(Looper.getMainLooper()).postDelayed(() -> stopSelf(startId), 40000);
        return START_NOT_STICKY;
    }
}
