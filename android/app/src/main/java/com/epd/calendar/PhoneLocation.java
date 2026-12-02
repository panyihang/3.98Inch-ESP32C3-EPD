package com.epd.calendar;

import android.annotation.SuppressLint;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.function.Consumer;

final class PhoneLocation {
    private static final long TIMEOUT_MS = 35_000;
    private static final long MAX_FIX_AGE_NS = 120_000_000_000L;

    private final LocationManager manager;
    private final Handler main;
    private LocationListener listener;
    private final Runnable timeout = () -> finish(null);
    private Consumer<Location> callback;

    PhoneLocation(LocationManager manager, Handler main) {
        this.manager = manager;
        this.main = main;
    }

    @SuppressLint("MissingPermission")
    boolean start(boolean precise, Consumer<Location> onResult) {
        stop();
        if (manager == null || !manager.isLocationEnabled()) return false;
        callback = onResult;
        listener = new LocationListener() {
            @Override public void onLocationChanged(Location location) {
                if (listener != this) return;
                long age = SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos();
                if (age >= 0 && age <= MAX_FIX_AGE_NS) finish(location);
            }
            @Override public void onProviderEnabled(String provider) {}
            @Override public void onProviderDisabled(String provider) {}
            @Override public void onStatusChanged(String provider, int status, android.os.Bundle extras) {}
        };

        boolean started = listen(LocationManager.NETWORK_PROVIDER);
        if (Build.VERSION.SDK_INT >= 31) started |= listen(LocationManager.FUSED_PROVIDER);
        if (precise) started |= listen(LocationManager.GPS_PROVIDER);
        if (!started) {
            stop();
            return false;
        }
        main.postDelayed(timeout, TIMEOUT_MS);
        return true;
    }

    @SuppressLint("MissingPermission")
    private boolean listen(String provider) {
        try {
            if (!manager.isProviderEnabled(provider)) return false;
            manager.requestLocationUpdates(provider, 0, 0, listener, Looper.getMainLooper());
            return true;
        } catch (IllegalArgumentException | SecurityException ignored) {
            return false;
        }
    }

    private void finish(Location value) {
        Consumer<Location> result = callback;
        stop();
        if (result != null) result.accept(value);
    }

    void stop() {
        main.removeCallbacks(timeout);
        if (listener != null && manager != null) manager.removeUpdates(listener);
        listener = null;
        callback = null;
    }
}
